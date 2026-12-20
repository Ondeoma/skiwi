package skiwi.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*

import java.time.Instant
import java.util.UUID

/** 取り込んだページの対応（ref → ページ）と、本文の解決し直しに使う元の本文. */
final case class ImportedPage(ref: String, pageId: UUID, markdown: Option[String], unresolved: List[String])

/** ページの添付（取り込みの再実行で、同じファイルを上げ直さないために見る）. */
final case class ImportAttachmentRow(id: UUID, filename: String, contentType: String, size: Long, sha256: String)

/** 取り込みで作る人（ログインできない利用者）の sub の頭. IdP と照らし合わせない. */
object ImportPeople {
  val Prefix = "import:"
}

/**
 * 外からの取り込み（Confluence など）の対応表（import_ref）と、取り込みのときだけ使う書き込み
 * （作成者・日時を元のままにする、通知を出さずにコメントを足す、など）.
 */
final class ImportStore(xa: Transactor[IO]) extends TxStore(xa) {

  /** ref に対応する、消していないページ（ゴミ箱のページ・完全に消したページは対応なしとする）. */
  def page(wsId: UUID, ref: String): IO[Option[ImportedPage]] = tx(
    sql"""select r.ref, r.target_id, r.markdown, r.unresolved from import_ref r
          join page p on p.id = r.target_id and p.deleted_at is null and p.workspace_id = r.workspace_id
          where r.workspace_id = $wsId and r.kind = 'page' and r.ref = $ref"""
      .query[(String, UUID, Option[String], List[String])].option.map(_.map(ImportedPage.apply))
  )

  /** ref → ページ（消していないものだけ）. */
  def pages(wsId: UUID, refs: List[String]): IO[Map[String, UUID]] =
    if refs.isEmpty then IO.pure(Map.empty)
    else {
      val arr = refs.distinct.toArray
      tx(
        sql"""select r.ref, r.target_id from import_ref r
              join page p on p.id = r.target_id and p.deleted_at is null and p.workspace_id = r.workspace_id
              where r.workspace_id = $wsId and r.kind = 'page' and r.ref = any($arr)"""
          .query[(String, UUID)].to[List].map(_.toMap)
      )
    }

  /** 本文に解決できなかった参照が残っているページ. */
  def pagesWithUnresolved(wsId: UUID): IO[List[ImportedPage]] = tx(
    sql"""select r.ref, r.target_id, r.markdown, r.unresolved from import_ref r
          join page p on p.id = r.target_id and p.deleted_at is null and p.workspace_id = r.workspace_id
          where r.workspace_id = $wsId and r.kind = 'page' and cardinality(r.unresolved) > 0
          order by r.ref"""
      .query[(String, UUID, Option[String], List[String])].to[List].map(_.map(ImportedPage.apply))
  )

  /** 対応を記録する（同じ ref なら置き換える）. markdown を省けば、前の本文を残す. */
  def putPage(wsId: UUID, ref: String, pageId: UUID, markdown: Option[String], unresolved: List[String]): IO[Unit] = {
    val un = unresolved.distinct.toArray
    tx(
      sql"""insert into import_ref (workspace_id, kind, ref, target_id, markdown, unresolved)
            values ($wsId, 'page', $ref, $pageId, $markdown, $un)
            on conflict (workspace_id, kind, ref) do update set target_id = excluded.target_id,
              markdown = coalesce(excluded.markdown, import_ref.markdown),
              unresolved = case when excluded.markdown is null and import_ref.target_id = excluded.target_id
                                then import_ref.unresolved else excluded.unresolved end,
              updated_at = now()""".update.run.void
    )
  }

  /** ページの作成者・作成日時・更新日時を、元のものにする（省いたものは変えない）. */
  def setPageMeta(pageId: UUID,
                  createdBy: Option[UUID],
                  createdAt: Option[Instant],
                  updatedAt: Option[Instant]): IO[Unit] =
    IO.whenA(createdBy.nonEmpty || createdAt.nonEmpty || updatedAt.nonEmpty)(tx(
      sql"""update page set created_by = coalesce($createdBy, created_by), created_at = coalesce($createdAt, created_at),
                            updated_at = coalesce($updatedAt, updated_at)
            where id = $pageId""".update.run.void
    ))

  /** ページの添付の一覧（新しい順）. */
  def attachments(pageId: UUID): IO[List[ImportAttachmentRow]] = tx(
    sql"""select id, filename, content_type, size, sha256 from attachment where page_id = $pageId
          order by created_at desc"""
      .query[ImportAttachmentRow].to[List]
  )

  // ---------------------------------------------------------------- コメント

  /** 取り込み済みのコメント（ref → コメントの ID・スレッドの先頭の ID）. ページの外のものは含めない. */
  def comments(wsId: UUID, pageId: UUID): IO[Map[String, (UUID, UUID)]] = tx(
    sql"""select r.ref, c.id, coalesce(c.thread_id, c.id) from import_ref r
          join comment c on c.id = r.target_id and c.page_id = $pageId
          where r.workspace_id = $wsId and r.kind = 'comment'"""
      .query[(String, UUID, UUID)].to[List].map(_.map(r => r._1 -> (r._2, r._3)).toMap)
  )

  /** コメントを足す（通知・メンションの知らせは出さない）. 戻り値: コメントの ID. */
  def addComment(wsId: UUID,
                 ref: String,
                 pageId: UUID,
                 threadId: Option[UUID],
                 body: String,
                 author: UUID,
                 at: Option[Instant],
                 resolved: Boolean,
                 quote: Option[String] = None): IO[UUID] = tx(for {
    id <-
      sql"""insert into comment (page_id, thread_id, quote, body, author_id, created_at, updated_at, resolved_at, resolved_by)
                values ($pageId, $threadId, $quote, $body, $author, coalesce($at, now()), coalesce($at, now()),
                        case when $resolved then coalesce($at, now()) end, case when $resolved then $author end)
                returning id""".query[UUID].unique
    _ <- sql"""insert into import_ref (workspace_id, kind, ref, target_id) values ($wsId, 'comment', $ref, $id)
               on conflict (workspace_id, kind, ref) do update set target_id = excluded.target_id, updated_at = now()"""
      .update.run
  } yield id)

  // ---------------------------------------------------------------- 人

  /** メール・ユーザー名・名前で利用者を探す（止めていない人を先に. 同じ名前が複数いれば見つからないとする）. */
  def findUser(key: String): IO[Option[UUID]] = tx(
    sql"""select id from app_user where lower(email) = lower($key) or lower(username) = lower($key)
          order by disabled, idp_revoked_at nulls first, created_at limit 1""".query[UUID].option.flatMap {
      case some @ Some(_) => some.pure[ConnectionIO]
      case None =>
        sql"select id from app_user where name = $key and not disabled and idp_revoked_at is null"
          .query[UUID].to[List].flatMap {
            case List(one) => Option(one).pure[ConnectionIO]
            case _ =>
              // ログインできない取り込み用の人（前の取り込みで作ったもの）
              sql"select id from app_user where sub = ${ImportPeople.Prefix + key.toLowerCase}".query[UUID].option
          }
    }
  )

  /** 取り込み用の人（ログインできない利用者）を作る. すでにあればそれ. */
  def importPerson(key: String, name: String, email: Option[String]): IO[UUID] = {
    val sub = ImportPeople.Prefix + key.toLowerCase
    tx(
      sql"""insert into app_user (sub, email, name, disabled) values ($sub, $email, $name, true)
            on conflict (sub) do update set updated_at = app_user.updated_at returning id""".query[UUID].unique
    )
  }

  /** グループを名前・IdP のグループ名で探す. */
  def findGroup(key: String): IO[Option[UUID]] = tx(
    sql"""select id from user_group where lower(name) = lower($key) or lower(external_id) = lower($key)
          order by created_at limit 1""".query[UUID].option
  )
}
