package skiwi.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*

import java.time.Instant
import java.util.UUID

/** 閲覧権限の申請。 */
final case class AccessRequest(id: UUID,
                               pageId: UUID,
                               userId: UUID,
                               userName: String,
                               userEmail: Option[String],
                               role: String,
                               message: Option[String],
                               status: String,
                               createdAt: Instant)

final class AccessRequestStore(xa: Transactor[IO]) extends TxStore(xa) {

  private val cols =
    fr"r.id, r.page_id, r.user_id, u.name, u.email, r.role, r.message, r.status, r.created_at from access_request r join app_user u on u.id = r.user_id"

  /**
   * 申請する。未処理の申請があれば内容を更新する。戻り値: (申請, 新しく作ったか)。
   * ページが無い・削除済みのとき、同じ人の申請を却下してから RetryAfterDenied 経たないうちは作らない（None）
   */
  def create(pageId: UUID, userId: UUID, role: String, message: Option[String]): IO[Option[(AccessRequest, Boolean)]] =
    tx {
      sql"""insert into access_request (page_id, user_id, role, message)
            select $pageId, $userId, $role, $message
            where exists(select 1 from page where id = $pageId and deleted_at is null)
              and not exists(select 1 from access_request where page_id = $pageId and user_id = $userId and status = 'denied'
                               and decided_at > now() - make_interval(hours => ${AccessRequestStore.RetryAfterDeniedHours}))
            on conflict (page_id, user_id) where status = 'pending' do update set role = excluded.role, message = excluded.message
            returning id, (xmax = 0)""".query[(UUID, Boolean)].option.flatMap {
        case None => none[(AccessRequest, Boolean)].pure[ConnectionIO]
        case Some((id, inserted)) =>
          (fr"select" ++ cols ++ fr"where r.id = $id").query[AccessRequest].unique.map(r => Some(r -> inserted))
      }
    }

  def get(id: UUID): IO[Option[AccessRequest]] =
    tx((fr"select" ++ cols ++ fr"where r.id = $id").query[AccessRequest].option)

  def pending(pageId: UUID): IO[List[AccessRequest]] =
    tx((fr"select" ++ cols ++ fr"where r.page_id = $pageId and r.status = 'pending' order by r.created_at").query[
      AccessRequest
    ].to[List])

  def pendingOf(pageId: UUID, userId: UUID): IO[Option[AccessRequest]] =
    tx((fr"select" ++ cols ++ fr"where r.page_id = $pageId and r.user_id = $userId and r.status = 'pending'").query[
      AccessRequest
    ].option)

  /** 未処理の申請を承認・却下する。既に処理済みなら false。 */
  def decide(id: UUID, status: String, by: Option[UUID]): IO[Boolean] = tx(
    sql"""update access_request set status = $status, decided_by = $by, decided_at = now()
          where id = $id and status = 'pending'""".update.run.map(_ > 0)
  )

  /** 申請を受け取る人の候補: 所有者・作成者（ページが存在しなければ空）。 */
  def ownerAndCreator(pageId: UUID): IO[List[UUID]] =
    tx(sql"select owner_id, created_by from page where id = $pageId and deleted_at is null".query[(
      Option[UUID],
      Option[UUID]
    )].option.map(_.toList.flatMap((a, b) => List(a, b).flatten).distinct))
}

object AccessRequestStore {

  /** 却下された人が、同じページにまた申請できるまでの時間 */
  val RetryAfterDeniedHours = 24
}
