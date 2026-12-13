package skiwi.db

import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import sbirds.auth.SecretBox
import sbirds.db.JobLock
import sbirds.http.SecretRewrap
import sbirds.observe.Log
import sbirds.shared.LibErrorCode

import java.util.UUID
import scala.concurrent.duration.*

/**
 * DB に暗号化して持つ秘密の値の文脈（AAD）と、起動のときの移し替え・書き直し（lib の SecretRewrap）.
 * 文脈は書くときと読むときで同じにする（行の鍵は主キー）.
 */
object Secrets {

  /** salt（変えると保存済みの値を開けなくなる）. */
  val Salt: String = "skiwi-secret-box:"

  def box(secret: String, previous: List[String]): SecretBox = new SecretBox(secret, Salt, previous)

  // 外部連携: 前の skiwi の SecretBox の文脈（AAD）をそのまま使う（前の形〔接頭辞なし・文脈を AAD〕を lib が読める）

  /** 連携先の client_secret（integration_setting の `<サービス>.client_secret`）. */
  def clientSecret(service: String): String = s"$service.client_secret"

  /** 利用者ごとの連携のトークン（integration_connection.token_enc）. */
  def integrationToken(service: String, userId: Any): String = s"$service.token:$userId"

  def webhookSecret(id: UUID): String = SecretBox.context("webhook", "secret_enc", id)
  def webhookUrl(id: UUID): String = SecretBox.context("webhook", "url_enc", id)
  def shareToken(pageId: UUID): String = SecretBox.context("page_share", "token_enc", pageId)
  def formToken(id: UUID): String = SecretBox.context("db_form", "token_enc", id)

  /** URL そのものが鍵の Webhook の形式（Slack・Teams の受信 Webhook）. 暗号化して持ち、一覧・詳細では伏せる. */
  def secretUrl(format: String): Boolean = format == "slack" || format == "teams"

  /** 前の版の平文の列（暗号文の列に移して null にする. 公開リンク・フォームの値は引くためのハッシュも入れる）. */
  val plains: List[SecretRewrap.Plain] = List(
    SecretRewrap.Plain("webhook", "secret", "secret_enc"),
    SecretRewrap.Plain("webhook", "url", "url_enc", where = Some("format in ('slack', 'teams')")),
    SecretRewrap.Plain("page_share", "token", "token_enc", List("page_id"), hash = Some("token_hash")),
    SecretRewrap.Plain("db_form", "token", "token_enc", hash = Some("token_hash"))
  )

  /** 列の中身がそのまま暗号文の列（plains の暗号文の列のほか. 連携のトークンは前の skiwi の文脈）. */
  val columns: List[SecretRewrap.Column] = List(
    SecretRewrap.Column(
      "integration_connection",
      "token_enc",
      List("service", "user_id"),
      Some(k =>
        k.split(":", 2) match {
          case Array(svc, uid) => integrationToken(svc, uid)
          case _ => k
        }
      )
    )
  )

  /**
   * 起動のときに裏で 1 回動かす（JobLock で 1 台だけ）: 平文の列を暗号化・ハッシュに移し、
   * 前の形式・前の鍵の暗号文（連携の client_secret を含む）を今の鍵の v2 に書き直す. 何度動かしても同じ結果になる.
   * 連携の client_secret（integration_setting の一部の行だけが暗号文）は、lib の書き直しと同じロックの名前で書き直す.
   */
  def migrate(xa: Transactor[IO], lock: JobLock, box: SecretBox): IO[Unit] =
    SecretRewrap.run(xa, lock, box)(columns, plains) *>
      lock.exclusive("secret-rewrap", 30.minutes)(rewrapClientSecrets(xa, box))
        .handleErrorWith(e => Log.report(LibErrorCode.SecretRewrapFailed, e.toString, e))

  /** 連携の client_secret（integration_setting の値の一部だけが暗号文なので、SecretRewrap は使えない）を書き直す. */
  private def rewrapClientSecrets(xa: Transactor[IO], box: SecretBox): IO[Unit] = {
    val suffix = ".client_secret"
    sql"""select key, value from integration_setting where key like ${"%" + suffix} and value <> ''
          and value not like ${box.currentPrefix + "%"}"""
      .query[(String, String)].to[List].transact(xa)
      .flatMap(_.traverse_ { (k, v) =>
        box.rewrite(v, clientSecret(k.stripSuffix(suffix))) match {
          case Some(nv) =>
            sql"update integration_setting set value = $nv where key = $k and value = $v".update.run.transact(xa).void
          case None => Log.report(LibErrorCode.SecretUnreadable, s"integration_setting:$k")
        }
      })
  }
}
