package skiwi.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import sbirds.auth.IdpUser
import skiwi.core.*
import skiwi.db.SqlParts.*

import java.util.UUID

/** 利用者・グループ・IdP（sruru）で止める・戻す。 */
trait UserStore extends TxStore {

  // ---------------------------------------------------------------- users / groups

  /**
   * ログインのたびに作成・更新する（メール・名前・アイコンの URL は IdP の値に合わせる）.
   * IdP で止めた印は外す（IdP がログインを許した＝使ってよいと判断したため. SCIM・管理者の disabled は変えない）.
   */
  def upsertUser(sub: String, email: Option[String], name: String, picture: Option[String] = None): IO[User] =
    // エージェント専用アカウント（AgentAccounts）にはログインさせない
    if AgentAccounts.isAgent(sub) then IO.raiseError(new IllegalArgumentException("agent accounts cannot log in"))
    else
      tx(
        sql"""insert into app_user (sub, email, name, avatar_url) values ($sub, $email, $name, $picture)
          on conflict (sub) do update set email = excluded.email, name = excluded.name, avatar_url = excluded.avatar_url,
            idp_revoked_at = null, idp_revoked_reason = null
          returning id, sub, email, name""".query[User].unique
      )

  /**
   * まだログインしたことのない IdP の利用者を、ページ・ワークスペースの共有の相手として選べるよう先に登録する（すでにあれば何もしない）.
   * ログイン（upsertUser）・SCIM（ScimStore.upsertUser）は同じ sub の行を更新する.
   */
  def preRegister(u: IdpUser): IO[Unit] = tx(
    sql"""insert into app_user (sub, email, name) values (${u.sub}, ${u.email}, ${u.name})
          on conflict (sub) do nothing""".update.run
  ).void

  /**
   * まだメンバーのだれもログインしていない IdP のグループを、共有の相手として選べるよう先に登録する（すでにあれば何もしない）.
   * external_id はログイン時の groups クレームの名前と同じなので、メンバーがログインすると同じ行に所属が付く.
   */
  def preRegisterGroups(names: List[String]): IO[Unit] = {
    val ns = names.map(_.trim).filter(_.nonEmpty).distinct.toArray
    if ns.isEmpty then IO.unit
    else tx(sql"""insert into user_group (external_id, name) select g, g from unnest($ns::text[]) g
                  on conflict (external_id) do nothing""".update.run).void
  }

  /**
   * ログイン時・IdP からの利用者の変更の知らせで、IdPのgroupsクレームでメンバーシップを置き換える（SCIM導入後はSCIMを正とする）。
   * 所属が変わったかを返す（変わったときは、呼び出し側で同時編集の権限を確かめ直す）。
   */
  def syncGroups(userId: UUID, groupNames: List[String]): IO[Boolean] = tx {
    val names = groupNames.distinct.toArray
    for {
      before <- sql"select group_id from group_member where user_id = $userId".query[UUID].to[List]
      ids <- sql"""insert into user_group (external_id, name) select g, g from unnest($names::text[]) g
                   on conflict (external_id) do update set name = excluded.name
                   returning id""".query[UUID].to[List]
      _ <- sql"delete from group_member where user_id = $userId".update.run
      gids = ids.toArray
      _ <- sql"""insert into group_member (group_id, user_id) select g, $userId from unnest($gids::uuid[]) g
                 on conflict do nothing""".update.run
    } yield before.toSet != ids.toSet
  }

  /**
   * IdP からの利用者の変更の知らせ: すでにいる利用者の名前・メールアドレス・アイコンの URL を IdP の値に合わせる（新しくは作らない）。
   * email・picture が None なら今の値のまま。いれば利用者の ID を返す（知らない sub・エージェント専用アカウントは None）。
   */
  def updateFromIdp(sub: String,
                    email: Option[String],
                    name: Option[String],
                    picture: Option[String]): IO[Option[UUID]] =
    if AgentAccounts.isAgent(sub) then IO.pure(None)
    else
      tx(
        sql"""update app_user set email = coalesce($email, email), name = coalesce($name, name),
                avatar_url = coalesce($picture, avatar_url)
              where sub = $sub returning id""".query[UUID].option
      )

  /** IdP の sub の、使える利用者とそのグループ（無効・IdP で止めた・エージェント専用アカウントは除く）。MCP の OAuth のトークンの持ち主を引く。 */
  def usableBySub(sub: String): IO[Option[(User, List[Group])]] =
    if AgentAccounts.isAgent(sub) then IO.pure(None)
    else
      tx {
        sql"select id, sub, email, name from app_user where sub = $sub and not disabled and idp_revoked_at is null"
          .query[User].option.flatMap(_.traverse(u => groupsOfC(u.id).map(u -> _)))
      }

  /** 有効なユーザーとそのグループ（メール送信時の権限確認用）。 */
  def userWithGroups(userId: UUID): IO[Option[(User, List[Group])]] = tx {
    sql"select id, sub, email, name from app_user where id = $userId and not disabled and idp_revoked_at is null"
      .query[User].option.flatMap {
        case None => none[(User, List[Group])].pure[ConnectionIO]
        case Some(u) => groupsOfC(userId).map(gs => Some((u, gs)))
      }
  }

  def userNames(ids: List[UUID]): IO[Map[UUID, String]] =
    if ids.isEmpty then IO.pure(Map.empty)
    else
      tx(sql"select id, name from app_user where id = any(${ids.distinct.toArray})".query[(UUID, String)].to[List].map(
        _.toMap
      ))

  def isActive(userId: UUID): IO[Boolean] =
    tx(sql"select not disabled and idp_revoked_at is null from app_user where id = $userId".query[Boolean].option.map(
      _.getOrElse(false)
    ))

  // ---------------------------------------------------------------- IdP（sruru）で止める・戻す

  /** IdP で止める・戻す SQL（sbirds-lib の IdpRevokeSql）. */
  private val idp = IdpRevokeSql(touch = Some("updated_at"))

  /** IdP で止める: 印を付け（付いていれば時刻はそのまま）、画面のセッションを消す。API トークンは消さず、使うたびに印を見て断る。 */
  def idpRevoke(sub: String, reason: String): IO[Unit] = tx(idp.revoke(sub, reason)).void

  /** IdP で戻す: IdP で止めた印だけを外す（SCIM・管理者が付けた disabled は変えない）。 */
  def idpRestore(sub: String): IO[Unit] = tx(idp.restore(sub)).void

  /** IdP と照らし合わせる利用者の sub（開発用のログイン・エージェント専用アカウント・取り込みで作った人は除く. 止めた人も含める）。 */
  def oidcSubs: IO[List[String]] = tx(idp.subs(List(IdpRevokeSql.DevPrefix, AgentAccounts.Prefix, ImportPeople.Prefix)))
}
