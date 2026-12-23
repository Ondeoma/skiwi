package skiwi.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import skiwi.core.*
import skiwi.db.Codecs.given
import skiwi.db.SqlParts.*
import sbirds.shared.AppError

import java.util.UUID

/** ページの作成・一覧・変更・並べ替え・削除（ゴミ箱へ）。 */
trait PageStore extends AccessStore {

  // ---------------------------------------------------------------- pages

  /** ページのタイトル（権限の確認なし。自動化ルールなどサーバー内部用） */
  def pageTitle(id: UUID): IO[Option[String]] =
    tx(sql"select title from page where id = $id and deleted_at is null".query[String].option)

  /** ワークスペース内の閲覧可能な全ページ（権限付き）。 */
  def listPages(wsId: UUID, s: AuthSession): IO[List[(Page, Role)]] = tx {
    for {
      ws <- getWorkspaceC(wsId)
      wsAcl <- workspaceAclC(wsId)
      pages <-
      (fr"select" ++ pageCols ++
        fr"""from page where workspace_id = $wsId and deleted_at is null
             order by position collate "C", id""").query[Page].to[List]
      rows <-
      (fr"""select p.id, p.inherit_acl, a.principal_type, a.principal_id, a.role
                    from page p left join page_acl a on a.page_id = p.id and""" ++ notExpired("a.expires_at") ++
        fr"where p.workspace_id = $wsId and p.deleted_at is null")
        .query[(UUID, Boolean, Option[PrincipalType], Option[UUID], Option[Role])].to[List]
      lockedOut <-
      (fr"select id from page where workspace_id = $wsId and deleted_at is null and" ++ lockedOutFor(s.user.id))
        .query[UUID].to[List].map(_.toSet)
    } yield {
      val raw =
        if s.seesAll then pages.map(_ -> Role.Edit)
        else {
          val nodes = rows.groupBy(_._1).map {
            (id, rs) =>
              id -> AclNode(
                rs.head._2,
                rs.collect { case (_, _, Some(t), Some(i), Some(r)) => AclEntry(Principal(t, i), r) }
              )
          }
          val roles = Acl.resolveAll(pages, nodes, wsAcl, ws.flatMap(_.defaultRole), s.principals)
          pages.flatMap(p => roles.get(p.id).map(p -> _))
        }
      // 保護中のページは、編集できる人以外は閲覧のみ
      raw.map((p, r) => if r == Role.Edit && lockedOut(p.id) then p -> Role.View else p -> r)
    }
  }

  def createPage(
    wsId: UUID,
    parentId: Option[UUID],
    placement: Placement,
    title: String,
    icon: Option[String],
    creator: UUID,
    /** データベースの項目の値（JSON） */
    props: String = "{}"): IO[Either[AppError, Page]] = tx {
    val parentOk: ConnectionIO[Either[AppError, Unit]] = parentId match {
      case None => Right(()).pure[ConnectionIO]
      case Some(pid) =>
        getPageC(pid).map {
          case Some(p) if p.workspaceId == wsId => Right(())
          case _ => Left(AppError(ErrorCode.ParentPageNotFound))
        }
    }
    parentOk.flatMap {
      case Left(e) => Left(e).pure[ConnectionIO].widen
      case Right(_) =>
        siblingsC(wsId, parentId, None).flatMap { sib =>
          FractionalIndex.place(sib, placement) match {
            case Left(msg) => Left(AppError(ErrorCode.InvalidInput, msg)).pure[ConnectionIO].widen
            case Right(pos) =>
              (fr"""insert into page (workspace_id, parent_id, position, title, icon, created_by, props)
                    values ($wsId, $parentId, $pos, $title, $icon, $creator, jsonb_strip_nulls('{}'::jsonb || $props::jsonb)) returning""" ++
                pageCols)
                .query[Page].unique.map(Right(_))
          }
        }
    }
  }

  /**
   * 親の下の末尾に、ページをまとめて作る（データベースの項目の取り込み用）。items: (タイトル, 項目の値の JSON)。
   * 1件ずつ createPage してから値を入れるのと同じ結果になる（作成日時も並べた順に少しずつずらす）。
   */
  def createPages(wsId: UUID, parentId: UUID, items: List[(String, String)], creator: UUID): IO[Either[AppError, Int]] =
    if items.isEmpty then IO.pure(Right(0))
    else
      tx {
        getPageC(parentId).flatMap {
          case Some(p) if p.workspaceId == wsId =>
            siblingsC(wsId, Some(parentId), None).flatMap { sib =>
              val positions = items.scanLeft(sib.lastOption.map(_._2))((last, _) =>
                Some(FractionalIndex.between(last, None))
              ).tail.flatten.toArray
              val titles = items.map(_._1).toArray
              val props = items.map(_._2).toArray
              sql"""insert into page (workspace_id, parent_id, position, title, created_by, created_at, updated_at, props)
                  select $wsId, $parentId, m.pos, m.title, $creator, now() + (m.ord - 1) * interval '1 microsecond',
                         now() + (m.ord - 1) * interval '1 microsecond', jsonb_strip_nulls('{}'::jsonb || m.props::jsonb)
                  from unnest($positions::text[], $titles::text[], $props::text[]) with ordinality as m(pos, title, props, ord)"""
                .update.run.map(Right(_))
            }
          case _ => Left(AppError(ErrorCode.ParentPageNotFound)).pure[ConnectionIO].widen
        }
      }

  /** 消していないページ（権限は見ない. 呼び出し側で確かめる）. */
  def getPage(id: UUID): IO[Option[Page]] = tx(getPageC(id))

  def updatePage(id: UUID, title: Option[String], icon: Option[Option[String]]): IO[Option[Page]] = tx {
    val t = title.fold(fr"title = title")(x => fr"title = $x")
    val i = icon.fold(fr"icon = icon")(x => fr"icon = $x")
    (fr"update page set" ++ t ++ fr"," ++ i ++
      fr", updated_at = now() where id = $id and deleted_at is null returning" ++ pageCols)
      .query[Page].option
  }

  /** 親・位置を変更する。自分自身や子孫の下への移動は拒否。 */
  def movePage(id: UUID, newParent: Option[UUID], placement: Placement): IO[Either[AppError, Page]] = tx {
    getPageC(id).flatMap {
      case None => Left(AppError(ErrorCode.PageNotFound)).pure[ConnectionIO].widen
      case Some(page) =>
        val cycle: ConnectionIO[Boolean] = newParent match {
          case None => false.pure[ConnectionIO]
          case Some(np) =>
            sql"""with recursive anc as (
                    select id, parent_id from page where id = $np
                    union all select p.id, p.parent_id from page p join anc a on p.id = a.parent_id
                  ) select exists(select 1 from anc where id = $id)""".query[Boolean].unique
        }
        val parentOk: ConnectionIO[Boolean] = newParent match {
          case None => true.pure[ConnectionIO]
          case Some(np) => getPageC(np).map(_.exists(_.workspaceId == page.workspaceId))
        }
        (parentOk, cycle).tupled.flatMap {
          case (false, _) => Left(AppError(ErrorCode.ParentPageNotFound)).pure[ConnectionIO].widen
          case (_, true) => Left(AppError(ErrorCode.PageMoveIntoSelf)).pure[ConnectionIO].widen
          case _ =>
            siblingsC(page.workspaceId, newParent, Some(id)).flatMap { sib =>
              FractionalIndex.place(sib, placement) match {
                case Left(msg) => Left(AppError(ErrorCode.InvalidInput, msg)).pure[ConnectionIO].widen
                case Right(pos) =>
                  (fr"update page set parent_id = $newParent, position = $pos, updated_at = now() where id = $id returning" ++
                    pageCols)
                    .query[Page].unique.map(Right(_))
              }
            }
        }
    }
  }

  /** 削除（inTrash=false）・完全削除（inTrash=true）でいっしょに消える子孫（自身は除く） */
  def subtreeIds(id: UUID, inTrash: Boolean): IO[List[UUID]] = tx(
    (if inTrash then
       sql"""with recursive sub as (
               select id from page where id = $id
               union all select p.id from page p join sub s on p.parent_id = s.id where p.deleted_at is not null)
             select id from sub where id <> $id"""
     else
       sql"""with recursive sub as (
               select id, deleted_at from page where id = $id
               union all select p.id, p.deleted_at from page p join sub s on p.parent_id = s.id)
             select id from sub where id <> $id and deleted_at is null"""
    ).query[UUID].to[List]
  )

  /** ワークスペースの削除されていないページの親（権限の確認なし. ツリーをたどる計算用） */
  def parentsIn(wsId: UUID): IO[Map[UUID, Option[UUID]]] = tx(
    sql"select id, parent_id from page where workspace_id = $wsId and deleted_at is null".query[(UUID, Option[UUID])]
      .to[List].map(_.toMap)
  )

  /** ワークスペースのページ（inTrash=false は削除されていないものだけ、true は削除済みも含めてすべて） */
  def workspacePageIds(wsId: UUID, inTrash: Boolean): IO[List[UUID]] = tx(
    (fr"select id from page where workspace_id = $wsId" ++ (if inTrash then fr"" else fr"and deleted_at is null"))
      .query[UUID].to[List]
  )

  /** ページと子孫をゴミ箱へ移す（ソフトデリート）。削除件数を返す。まとめて消したページは deleted_root で復元する。 */
  def deletePage(id: UUID, by: Option[UUID] = None): IO[Int] = tx(
    sql"""with recursive sub as (
            select id from page where id = $id
            union all select p.id from page p join sub s on p.parent_id = s.id
          )
          update page set deleted_at = now(), deleted_by = $by, deleted_root = $id
          where id in (select id from sub) and deleted_at is null""".update.run
  )
}
