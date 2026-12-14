package skiwi.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import skiwi.core.*
import sbirds.shared.AppError

import java.time.Instant
import java.util.UUID

final case class TrashedPage(page: Page, deletedAt: Instant, deletedBy: Option[String], count: Long)

/** ページのゴミ箱（一覧・戻す・完全に削除）。 */
trait TrashStore extends AccessStore {

  // ---------------------------------------------------------------- ゴミ箱

  /** ワークスペースのゴミ箱（削除操作の単位ごと。新しい順）。ワークスペースごと削除した分は含めない。 */
  def trashedPages(wsId: UUID): IO[List[TrashedPage]] = tx(
    sql"""select p.id, p.workspace_id, p.parent_id, p.position, p.title, p.icon, p.created_at, p.updated_at,
                 p.deleted_at, u.name,
                 (select count(*) from page c where c.deleted_root = p.id and c.deleted_at = p.deleted_at)
          from page p join workspace w on w.id = p.workspace_id
          left join app_user u on u.id = p.deleted_by
          where p.workspace_id = $wsId and w.deleted_at is null and p.deleted_at is not null and p.deleted_root = p.id
          order by p.deleted_at desc limit 500""".query[TrashedPage].to[List]
  )

  /** ゴミ箱から戻すと、元の親がもう無い（削除済み）ためにワークスペース直下へ移るか */
  def restoreMovesToRoot(id: UUID): IO[Boolean] = tx(
    getPageAnyC(id).flatMap {
      case Some(p) if p.parentId.isDefined => p.parentId.flatTraverse(getPageC).map(_.isEmpty)
      case _ => false.pure[ConnectionIO]
    }
  )

  /** ゴミ箱から戻す。親がもう無い（削除済み）場合はワークスペース直下の末尾に戻す。 */
  def restorePage(id: UUID): IO[Either[AppError, Page]] = tx {
    sql"select deleted_at from page where id = $id and deleted_root = $id and deleted_at is not null"
      .query[Instant].option.flatMap {
        case None => Left(AppError(ErrorCode.TrashedPageNotFound)).pure[ConnectionIO].widen
        case Some(at) =>
          for {
            page <- getPageAnyC(id).map(_.get)
            parent <- page.parentId.flatTraverse(getPageC).map(_.map(_.id))
            sib <- siblingsC(page.workspaceId, parent, Some(id))
            pos = if parent == page.parentId && !sib.exists(_._2 == page.position) then page.position
            else FractionalIndex.place(sib, Placement.Last).getOrElse(page.position)
            _ <- sql"""update page set deleted_at = null, deleted_by = null, deleted_root = null
                       where deleted_root = $id and deleted_at = $at""".update.run
            np <-
            (fr"update page set parent_id = $parent, position = $pos, updated_at = now() where id = $id returning" ++
              pageCols)
              .query[Page].unique
          } yield Right(np)
      }
  }

  /** ゴミ箱から完全に削除する（子孫の削除済みページも含む）。添付ファイルの保存先キーを返す（実体の削除用）。 */
  def purgePage(id: UUID): IO[Option[List[String]]] = tx {
    sql"select exists(select 1 from page where id = $id and deleted_at is not null)".query[Boolean].unique.flatMap {
      case false => none[List[String]].pure[ConnectionIO]
      case true =>
        val sub = fr"""with recursive sub as (
                         select id from page where id = $id and deleted_at is not null
                         union all select p.id from page p join sub s on p.parent_id = s.id where p.deleted_at is not null
                       )"""
        for {
          keys <- (sub ++ fr"select a.s3_key from attachment a where a.page_id in (select id from sub)").query[
            String
          ].to[List]
          _ <- (sub ++ fr"delete from page where id in (select id from sub)").update.run
        } yield Some(keys)
    }
  }

  /** 保存期間を過ぎたゴミ箱の中身（ページ・ワークスペース）を完全に削除する。添付ファイルの保存先キーを返す。 */
  def purgeExpired(cutoff: Instant): IO[List[String]] = tx {
    for {
      keys <- sql"""select a.s3_key from attachment a join page p on p.id = a.page_id
                    left join workspace w on w.id = p.workspace_id
                    where p.deleted_at < $cutoff or w.deleted_at < $cutoff""".query[String].to[List]
      _ <- sql"delete from workspace where deleted_at < $cutoff".update.run
      _ <- sql"delete from page where deleted_at < $cutoff".update.run
    } yield keys
  }
}
