package skiwi.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import skiwi.core.*
import sbirds.shared.AppError

import java.util.UUID

/** ページのワークスペースをまたぐ移動と複製。 */
trait PageMoveStore extends AccessStore {

  // ---------------------------------------------------------------- ワークスペースをまたぐ移動

  /** ページを子孫ごと別のワークスペースへ移す（親は移動先のページ、なければ直下）。 */
  def moveToWorkspace(id: UUID,
                      targetWs: UUID,
                      newParent: Option[UUID],
                      placement: Placement): IO[Either[AppError, Page]] = tx {
    (getPageC(id), getWorkspaceC(targetWs), newParent.flatTraverse(getPageC)).tupled.flatMap {
      case (None, _, _) => Left(AppError(ErrorCode.PageNotFound)).pure[ConnectionIO].widen
      case (_, None, _) => Left(AppError(ErrorCode.WorkspaceNotFound)).pure[ConnectionIO].widen
      case (_, _, None) if newParent.isDefined => Left(AppError(ErrorCode.ParentPageNotFound)).pure[ConnectionIO].widen
      case (_, _, Some(pp)) if pp.workspaceId != targetWs =>
        Left(AppError(ErrorCode.ParentInOtherWorkspace)).pure[ConnectionIO].widen
      case (Some(_), Some(_), _) =>
        siblingsC(targetWs, newParent, Some(id)).flatMap { sib =>
          FractionalIndex.place(sib, placement) match {
            case Left(msg) => Left(AppError(ErrorCode.InvalidInput, msg)).pure[ConnectionIO].widen
            case Right(pos) =>
              for {
                _ <- sql"""with recursive sub as (
                             select id from page where id = $id
                             union all select p.id from page p join sub s on p.parent_id = s.id where p.deleted_at is null
                           ) update page set workspace_id = $targetWs where id in (select id from sub)""".update.run
                np <-
                (fr"update page set parent_id = $newParent, position = $pos, updated_at = now() where id = $id returning" ++
                  pageCols)
                  .query[Page].unique
              } yield Right(np)
          }
        }
    }
  }

  // ---------------------------------------------------------------- ページの複製

  /**
   * ページ（と子孫）の複製を作る。本文と添付ファイルは呼び出し側で入れる。
   *  - visible: 複製する人が閲覧できるページ（閲覧できない子ページとその下は複製しない）
   *  - タイトル・アイコン・ラベル・カスタムCSS・ゲスト向けHTML・個別の共有設定を引き継ぐ（公開リンク・所有者・状態は引き継がない）
   *  - 個別に権限を絞ったページ（継承しない）は、複製した人が編集できるようにする（本文を入れるため）
   * 戻り値: (元のページID, 複製のID) の一覧（先頭が複製の起点）。
   */
  def duplicatePages(src: UUID,
                     includeChildren: Boolean,
                     visible: Set[UUID],
                     targetWs: UUID,
                     targetParent: Option[UUID],
                     placement: Placement,
                     rootTitle: String,
                     by: UUID,
                     maxPages: Int = 500): IO[Either[AppError, List[(UUID, UUID)]]] = tx {
    type Row = (UUID, Option[UUID], String, String)
    val rowsC =
      sql"""with recursive sub as (
              select id, 0 as depth from page where id = $src and deleted_at is null
              union all
              select p.id, sub.depth + 1 from page p join sub on p.parent_id = sub.id where p.deleted_at is null and $includeChildren
            )
            select p.id, p.parent_id, p.position, p.title
            from page p join sub on sub.id = p.id order by sub.depth, p.position collate "C", p.id""".query[
        Row
      ].to[List]
    val parentOk: ConnectionIO[Boolean] = targetParent match {
      case None => true.pure[ConnectionIO]
      case Some(pid) => getPageC(pid).map(_.exists(_.workspaceId == targetWs))
    }
    (rowsC, parentOk).tupled.flatMap {
      case (Nil, _) => Left(AppError(ErrorCode.PageNotFound)).pure[ConnectionIO].widen
      case (_, false) => Left(AppError(ErrorCode.ParentPageNotFound)).pure[ConnectionIO].widen
      case (rows, _) =>
        // 起点は必ず含める。子は、閲覧でき、かつ親が複製されるものだけ（rows は浅い順なので親が先に決まる）
        val kept = rows.tail.foldLeft((Vector(rows.head), Set(rows.head._1))) { case ((acc, seen), r) =>
          if visible(r._1) && r._2.exists(seen) then (acc :+ r, seen + r._1) else (acc, seen)
        }._1.toList
        if kept.size > maxPages then
          Left(AppError(ErrorCode.TooManyPages, s"ページが多すぎます（${maxPages}ページまで）")).pure[ConnectionIO].widen
        else {
          val ids = kept.map(r => r._1 -> UUID.randomUUID()).toMap
          siblingsC(targetWs, targetParent, None).flatMap { sib =>
            FractionalIndex.place(sib, placement) match {
              case Left(msg) => Left(AppError(ErrorCode.InvalidInput, msg)).pure[ConnectionIO].widen
              case Right(rootPos) =>
                // ページ数によらず、まとめて入れる（m: 元のID → 複製のID・親・位置・タイトル）
                val olds = kept.map(_._1).toArray
                val nids = kept.map(r => ids(r._1)).toArray
                // 親なし（起点をワークスペース直下へ）は空文字で渡す（配列に null を入れられないため）
                val parents = kept.map(r =>
                  (if r._1 == src then targetParent else r._2.flatMap(ids.get)).fold("")(_.toString)
                ).toArray
                val poss = kept.map(r => if r._1 == src then rootPos else r._3).toArray
                val titles = kept.map(r => if r._1 == src then rootTitle else r._4).toArray
                val m = fr"unnest($olds::uuid[], $nids::uuid[]) as m(old, nid)"
                for {
                  _ <-
                    sql"""insert into page (id, workspace_id, parent_id, position, title, icon, inherit_acl, created_by,
                                               custom_css, css_inherit, guest_top_html, guest_bottom_html, guest_html_inherit, props)
                             select m.nid, $targetWs, nullif(m.parent, '')::uuid, m.pos, m.title, p.icon, p.inherit_acl, $by,
                                    p.custom_css, p.css_inherit, p.guest_top_html, p.guest_bottom_html, p.guest_html_inherit, p.props
                             from unnest($olds::uuid[], $nids::uuid[], $parents::text[], $poss::text[], $titles::text[]) as m(old, nid, parent, pos, title)
                             join page p on p.id = m.old""".update.run
                  _ <-
                  (fr"""insert into page_acl (page_id, principal_type, principal_id, role, expires_at)
                             select m.nid, a.principal_type, a.principal_id, a.role, a.expires_at from""" ++ m ++
                    fr"join page_acl a on a.page_id = m.old").update.run
                  // 個別に権限を絞ったページは、複製した人が編集できるようにする
                  _ <-
                  (fr"insert into page_acl (page_id, principal_type, principal_id, role) select m.nid, 'user', $by, 'edit' from" ++
                    m ++
                    fr"""join page p on p.id = m.old where not p.inherit_acl
                              on conflict (page_id, principal_type, principal_id) do update set role = 'edit'""").update.run
                  _ <-
                  (fr"insert into page_label (page_id, label) select m.nid, l.label from" ++ m ++
                    fr"join page_label l on l.page_id = m.old").update.run
                  // データベースの定義と、項目の値（項目の値は page.props で入れた）
                  _ <-
                  (fr"insert into page_database (page_id, props, views, next_seq) select m.nid, d.props, d.views, d.next_seq from" ++
                    m ++
                    fr"join page_database d on d.page_id = m.old").update.run
                } yield Right(kept.map(r => r._1 -> ids(r._1)))
            }
          }
        }
    }
  }
}
