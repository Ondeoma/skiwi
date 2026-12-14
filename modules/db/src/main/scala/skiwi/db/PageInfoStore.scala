package skiwi.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*

import java.time.Instant
import java.util.UUID

/** ページの所有者・状態（ページ一覧・詳細に付ける） */
final case class PageMeta(ownerId: Option[UUID], ownerName: Option[String], status: Option[String])

/** ページの詳細に付ける情報 */
final case class PageDetail(meta: PageMeta, database: Boolean, locked: Boolean, fullWidth: Boolean)

/** ページの保護。editors: 保護中も編集できる人（保護した人・所有者は常に編集できる） */
final case class PageLock(lockedAt: Instant,
                          lockedById: Option[UUID],
                          lockedBy: Option[String],
                          reason: Option[String],
                          editors: List[UUID])
final case class PageHealthRow(pageId: UUID,
                               incoming: Long,
                               lastEditedAt: Instant,
                               lastEditor: Option[String],
                               children: Long)
final case class LinkTargetRow(sourceId: UUID,
                               sourceTitle: String,
                               targetId: UUID,
                               targetExists: Boolean,
                               targetDeleted: Boolean)

/** ページに付ける情報（所有者・状態・保護・全幅・ラベル・リンク切れの点検）。 */
trait PageInfoStore extends TxStore {

  // ---------------------------------------------------------------- 全幅

  /** 全幅で表示するページ */
  def fullWidthIn(wsId: UUID): IO[Set[UUID]] =
    tx(sql"select id from page where workspace_id = $wsId and full_width and deleted_at is null".query[
      UUID
    ].to[List].map(_.toSet))
  def isFullWidth(id: UUID): IO[Boolean] =
    tx(sql"select full_width from page where id = $id".query[Boolean].option.map(_.getOrElse(false)))
  def setFullWidth(id: UUID, on: Boolean): IO[Unit] =
    tx(sql"update page set full_width = $on where id = $id".update.run.void)

  // ---------------------------------------------------------------- ページの保護

  def pageLock(id: UUID): IO[Option[PageLock]] = tx(
    sql"""select p.locked_at, u.name, p.lock_reason, p.lock_editors, p.locked_by from page p left join app_user u on u.id = p.locked_by
          where p.id = $id and p.locked_at is not null and p.deleted_at is null"""
      .query[(Instant, Option[String], Option[String], List[UUID], Option[UUID])].option
      .map(_.map((at, by, reason, eds, byId) => PageLock(at, byId, by, reason, eds)))
  )

  def setPageLock(id: UUID, by: Option[UUID], reason: Option[String], editors: List[UUID]): IO[Boolean] = tx(
    by match {
      case Some(u) =>
        val eds = editors.distinct.toArray
        sql"""update page set locked_at = coalesce(locked_at, now()), locked_by = coalesce(locked_by, $u), lock_reason = $reason, lock_editors = $eds
              where id = $id and deleted_at is null""".update.run.map(_ > 0)
      case None =>
        sql"update page set locked_at = null, locked_by = null, lock_reason = null, lock_editors = '{}' where id = $id".update.run.map(
          _ > 0
        )
    }
  )

  /** ワークスペース内の保護中のページ */
  def lockedIn(wsId: UUID): IO[Set[UUID]] =
    tx(sql"select id from page where workspace_id = $wsId and locked_at is not null and deleted_at is null".query[
      UUID
    ].to[List].map(_.toSet))

  // ---------------------------------------------------------------- 所有者・状態

  /** ページの詳細に付ける情報（所有者・状態・データベースか・保護中か・全幅）を1回で読む */
  def pageDetail(id: UUID): IO[PageDetail] = tx(
    sql"""select p.owner_id, u.name, p.status,
                 exists(select 1 from page_database d where d.page_id = p.id),
                 p.locked_at is not null and p.deleted_at is null, p.full_width
          from page p left join app_user u on u.id = p.owner_id where p.id = $id"""
      .query[(Option[UUID], Option[String], Option[String], Boolean, Boolean, Boolean)].option
      .map(_.fold(PageDetail(PageMeta(None, None, None), false, false, false))((o, n, st, db, locked, fw) =>
        PageDetail(PageMeta(o, n, st), db, locked, fw)
      ))
  )

  def pageMeta(ids: List[UUID]): IO[Map[UUID, PageMeta]] =
    if ids.isEmpty then IO.pure(Map.empty)
    else
      tx(
        sql"""select p.id, p.owner_id, u.name, p.status from page p left join app_user u on u.id = p.owner_id
            where p.id = any(${ids.toArray}) and (p.owner_id is not null or p.status is not null)"""
          .query[(UUID, Option[UUID], Option[String], Option[String])].to[List]
          .map(_.map((id, o, n, st) => id -> PageMeta(o, n, st)).toMap)
      )

  /** owner / status: None=変更しない、Some(None)=外す。所有者は存在する有効なユーザーのみ. IdP で停止中の人も不可（いなければ false） */
  def setPageMeta(id: UUID, owner: Option[Option[UUID]], status: Option[Option[String]]): IO[Boolean] = tx {
    val ownerOk = owner.flatten.fold(true.pure[ConnectionIO])(o =>
      sql"select exists(select 1 from app_user where id = $o and not disabled and idp_revoked_at is null)".query[
        Boolean
      ].unique
    )
    ownerOk.flatMap {
      case false => false.pure[ConnectionIO]
      case true =>
        val sets = owner.map(o => fr"owner_id = $o").toList ++ status.map(st => fr"status = $st").toList
        if sets.isEmpty then true.pure[ConnectionIO]
        else
          (fr"update page set" ++ sets.reduce(_ ++ fr"," ++ _) ++
            fr", updated_at = now() where id = $id and deleted_at is null").update.run.map(_ > 0)
    }
  }

  // ---------------------------------------------------------------- ラベル

  /** ワークスペース内の全ラベル（ページID → ラベル）。 */
  def labelsIn(wsId: UUID): IO[Map[UUID, List[String]]] = tx(
    sql"""select l.page_id, l.label from page_label l join page p on p.id = l.page_id
          where p.workspace_id = $wsId and p.deleted_at is null order by l.label"""
      .query[(UUID, String)].to[List].map(_.groupMap(_._1)(_._2))
  )

  def labels(pageId: UUID): IO[List[String]] =
    tx(sql"select label from page_label where page_id = $pageId order by label".query[String].to[List])

  def setLabels(pageId: UUID, labels: List[String]): IO[Unit] = tx {
    val ls = labels.toArray
    sql"delete from page_label where page_id = $pageId".update.run *>
      sql"insert into page_label (page_id, label) select $pageId, l from unnest($ls::text[]) l on conflict do nothing".update.run.void
  }

  // ---------------------------------------------------------------- リンク切れ

  /** ワークスペース内のページから出ているリンクのうち、先が存在しない・削除済みのもの、および先が別にあるもの（権限確認用）。 */
  def linkTargets(wsId: UUID): IO[List[LinkTargetRow]] = tx(
    sql"""select l.source_id, s.title, l.target_id, t.id is not null, t.deleted_at is not null
          from page_link l join page s on s.id = l.source_id left join page t on t.id = l.target_id
          where s.workspace_id = $wsId and s.deleted_at is null
          order by s.title, l.target_id""".query[LinkTargetRow].to[List]
  )

  /** ワークスペースの点検用: visible のページごとの被リンク数（visible からのもの. 削除済み・自分自身からを除く）、本文の最終更新、最後に編集した人、子ページ数（visible の中）。 */
  def pageHealth(wsId: UUID, visible: List[UUID]): IO[List[PageHealthRow]] = {
    val vs = visible.toArray
    tx(
      sql"""select p.id,
                   (select count(distinct l.source_id) from page_link l join page s on s.id = l.source_id
                     where l.target_id = p.id and l.source_id <> p.id and s.deleted_at is null and s.id = any($vs)),
                   greatest(p.updated_at, coalesce((select c.created_at from page_snapshot c where c.page_id = p.id and c.kind = 'compact'), p.updated_at)),
                   (select u.name from page_edit e join app_user u on u.id = e.user_id where e.page_id = p.id order by e.edited_at desc limit 1),
                   (select count(*) from page c where c.parent_id = p.id and c.deleted_at is null and c.id = any($vs))
            from page p where p.workspace_id = $wsId and p.deleted_at is null and p.id = any($vs)""".query[
        PageHealthRow
      ].to[List]
    )
  }
}
