package skiwi.db

import sbirds.db.*
import cats.data.NonEmptyList
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import skiwi.core.*
import skiwi.db.Codecs.given
import skiwi.db.SqlParts.*
import sbirds.shared.AppError

import java.time.Instant
import java.util.UUID

/** expires: 期限付きのエントリの期限 */
final case class PageAcl(inherit: Boolean, entries: List[AclEntry], expires: Map[Principal, Instant] = Map.empty)

/** 管理画面のワークスペースの一覧（中身は含めない）. people・groups は共有している相手の数、pages は個別の共有設定があるページの数. */
final case class AdminWorkspace(workspace: Workspace,
                                createdBy: Option[String],
                                people: Int,
                                groups: Int,
                                editors: Int,
                                pages: Int)

/** 管理画面の、個別の共有設定があるページ（中身は含めない）. */
final case class AdminPage(id: UUID, title: String, icon: Option[String], inherit: Boolean, entries: Int)

/** このページを閲覧・編集できるユーザー。 */
final case class AudienceEntry(userId: UUID,
                               name: String,
                               email: Option[String],
                               role: Role,
                               source: Acl.Source)
final case class Audience(entries: List[AudienceEntry], chainTitles: List[String])

/** ワークスペース・ページの権限（ACL の読み書き・実効権限の計算・閲覧できる人）。ほかのストアが使う部品もここに置く。 */
trait AccessStore extends TxStore {

  // ---------------------------------------------------------------- 部品

  protected def aclEntries(rows: List[(PrincipalType, UUID, Role)]): List[AclEntry] =
    rows.map((t, id, r) => AclEntry(Principal(t, id), r))

  protected def getWorkspaceC(id: UUID): ConnectionIO[Option[Workspace]] =
    sql"select id, name, default_role from workspace where id = $id and deleted_at is null".query[Workspace].option

  /** ゴミ箱用: 削除済みも含む。 */
  protected def getWorkspaceAnyC(id: UUID): ConnectionIO[Option[Workspace]] =
    sql"select id, name, default_role from workspace where id = $id".query[Workspace].option

  protected def workspaceAclC(id: UUID): ConnectionIO[List[AclEntry]] =
    (fr"select principal_type, principal_id, role from workspace_acl where workspace_id = $id and" ++ notExpired())
      .query[(PrincipalType, UUID, Role)].to[List].map(aclEntries)

  def workspaceAcl(id: UUID): IO[List[AclEntry]] = tx(workspaceAclC(id))

  /** 期限付きのエントリの期限 */
  def workspaceAclExpiry(id: UUID): IO[Map[Principal, Instant]] = tx(
    sql"""select principal_type, principal_id, expires_at from workspace_acl where workspace_id = $id and expires_at > now()"""
      .query[(PrincipalType, UUID, Instant)].to[List].map(_.map((t, i, at) => Principal(t, i) -> at).toMap)
  )

  /** 期限を過ぎた権限を消す（消した件数） */
  def purgeExpiredAcl: IO[Int] = tx((
    sql"delete from page_acl where expires_at <= now()".update.run,
    sql"delete from workspace_acl where expires_at <= now()".update.run
  ).mapN(_ + _))

  def setWorkspaceAcl(id: UUID,
                      defaultRole: Option[Role],
                      entries: List[AclEntry],
                      expires: Map[Principal, Instant] = Map.empty): IO[Either[AppError, Unit]] = tx {
    getWorkspaceC(id).flatMap {
      case None => Left(AppError(ErrorCode.WorkspaceNotFound)).pure[ConnectionIO].widen
      case Some(_) =>
        for {
          _ <- sql"update workspace set default_role = $defaultRole where id = $id".update.run
          _ <- replaceAclC("workspace_acl", "workspace_id", id, entries, expires)
        } yield Right(())
    }
  }

  /** ACL を入れ替える（table / key は固定の名前だけを渡す） */
  protected def replaceAclC(table: String,
                            key: String,
                            id: UUID,
                            entries: List[AclEntry],
                            expires: Map[Principal, Instant]): ConnectionIO[Unit] = {
    val rows = entries.map(e => (id, e.principal.tpe, e.principal.id, e.role, expires.get(e.principal)))
    (Fragment.const(s"delete from $table where $key =") ++ fr"$id").update.run *>
      Update[(UUID, PrincipalType, UUID, Role, Option[Instant])](
        s"insert into $table ($key, principal_type, principal_id, role, expires_at) values (?, ?, ?, ?, ?)"
      ).updateMany(rows).void
  }

  /** ワークスペース直下の権限 */
  protected def wsRole(ws: Workspace, acl: List[AclEntry], s: AuthSession): Option[Role] =
    if s.seesAll then Some(Role.Edit) else Acl.resolve(Nil, acl, ws.defaultRole, s.principals)

  /** 本人（または所属グループ）に個別に共有されたページ（from 句以降） */
  protected def sharedPagesFr(s: AuthSession): Fragment =
    fr"from page_acl a join page p on p.id = a.page_id where p.deleted_at is null and" ++ notExpired("a.expires_at") ++
      fr"and" ++
      Fragments.in(fr"a.principal_id", NonEmptyList.fromListUnsafe(s.principals.toList.map(_.id)))

  protected def workspaceRoleC(id: UUID,
                               s: AuthSession,
                               includeDeleted: Boolean): ConnectionIO[Option[(Workspace, Role)]] =
    (if includeDeleted then getWorkspaceAnyC(id) else getWorkspaceC(id)).flatMap {
      case None => none[(Workspace, Role)].pure[ConnectionIO]
      case Some(ws) =>
        (if s.seesAll then Nil.pure[ConnectionIO] else workspaceAclC(id)).map(acl => wsRole(ws, acl, s).map(ws -> _))
    }

  protected val pageCols = fr"id, workspace_id, parent_id, position, title, icon, created_at, updated_at"

  protected def getPageC(id: UUID)
    : ConnectionIO[Option[Page]] =
    (fr"select" ++ pageCols ++ fr"from page where id = $id and deleted_at is null").query[Page].option

  protected def getPageAnyC(id: UUID): ConnectionIO[Option[Page]] =
    (fr"select" ++ pageCols ++ fr"from page where id = $id").query[Page].option

  protected def siblingsC(ws: UUID,
                          parent: Option[UUID],
                          excluding: Option[UUID]): ConnectionIO[List[(UUID, String)]] = {
    val parentCond = parent match {
      case Some(p) => fr"parent_id = $p"
      case None => fr"parent_id is null"
    }
    val exclCond = excluding.fold(fr"true")(x => fr"id <> $x")
    (fr"select id, position from page where workspace_id = $ws and deleted_at is null and" ++ parentCond ++
      fr"and" ++ exclCond ++ fr"""order by position collate "C", id""").query[(UUID, String)].to[List]
  }

  /** 各ページから根までのACLノード列（先頭=対象ページ）。ページIDごとにまとめて1回で読む。 */
  protected def aclChainsC(pageIds: List[UUID]): ConnectionIO[Map[UUID, List[AclNode]]] =
    if pageIds.isEmpty then Map.empty[UUID, List[AclNode]].pure[ConnectionIO]
    else {
      val ids = pageIds.distinct.toArray
      (sql"""with recursive chain as (
              select id as root, id, parent_id, inherit_acl, 0 as depth from page where id = any($ids)
              union all
              select c.root, p.id, p.parent_id, p.inherit_acl, c.depth + 1
              from page p join chain c on p.id = c.parent_id
            )
            select c.root, c.depth, c.inherit_acl, a.principal_type, a.principal_id, a.role
            from chain c left join page_acl a on a.page_id = c.id and """ ++ notExpired("a.expires_at") ++ fr"""
            order by c.root, c.depth""")
        .query[(UUID, Int, Boolean, Option[PrincipalType], Option[UUID], Option[Role])].to[List].map { rows =>
          rows.groupBy(_._1).map {
            (root, rs) =>
              root -> rs.groupBy(_._2).toList.sortBy(_._1).map {
                (_, ns) =>
                  AclNode(
                    ns.head._3,
                    ns.collect { case (_, _, _, Some(t), Some(id), Some(r)) => AclEntry(Principal(t, id), r) }
                  )
              }
          }
        }
    }

  protected def aclChainC(pageId: UUID): ConnectionIO[List[AclNode]] =
    aclChainsC(List(pageId)).map(_.getOrElse(pageId, Nil))

  /** 複数ページの、保護を考えない権限をまとめて求める（ページ数によらずクエリ数は一定）。権限のないページは含めない。 */
  protected def rawAccessManyC(ids: List[UUID],
                               s: AuthSession,
                               includeDeleted: Boolean): ConnectionIO[Map[UUID, (Page, Role)]] =
    if ids.isEmpty then Map.empty[UUID, (Page, Role)].pure[ConnectionIO]
    else {
      val arr = ids.distinct.toArray
      val alive = if includeDeleted then fr"" else fr"and deleted_at is null"
      (fr"select" ++ pageCols ++ fr"from page where id = any($arr)" ++ alive).query[Page].to[List].flatMap { pages =>
        if s.seesAll || pages.isEmpty then pages.map(p => p.id -> (p, Role.Edit)).toMap.pure[ConnectionIO]
        else {
          val wsIds = pages.map(_.workspaceId).distinct.toArray
          for {
            wss <- (fr"select id, name, default_role from workspace where id = any($wsIds)" ++ alive).query[
              Workspace
            ].to[List]
            acl <-
            (fr"select workspace_id, principal_type, principal_id, role from workspace_acl where workspace_id = any($wsIds) and" ++
              notExpired())
              .query[(UUID, PrincipalType, UUID, Role)].to[List]
            chains <- aclChainsC(pages.map(_.id))
          } yield {
            val defaults = wss.map(w => w.id -> w.defaultRole).toMap
            val byWs = acl.groupMap(_._1)(r => AclEntry(Principal(r._2, r._3), r._4))
            pages.flatMap { p =>
              Acl.resolve(
                chains.getOrElse(p.id, Nil),
                byWs.getOrElse(p.workspaceId, Nil),
                defaults.get(p.workspaceId).flatten,
                s.principals
              )
                .map(r => p.id -> (p, r))
            }.toMap
          }
        }
      }
    }

  /** 保護中のページは、保護した人・所有者・指定した人だけが編集できる（それ以外の人の編集権限を閲覧にする） */
  protected def withLockC(raw: Map[UUID, (Page, Role)], s: AuthSession): ConnectionIO[Map[UUID, (Page, Role)]] = {
    val editable = raw.collect { case (id, (_, Role.Edit)) => id }.toArray
    if editable.isEmpty then raw.pure[ConnectionIO]
    else
      (fr"select id from page where id = any($editable) and" ++ lockedOutFor(s.user.id)).query[UUID].to[List].map {
        ids =>
          val lockedOut = ids.toSet
          raw.map { case (id, (p, r)) => id -> (p, if lockedOut(id) then Role.View else r) }
      }
  }

  protected def accessManyC(ids: List[UUID],
                            s: AuthSession,
                            includeDeleted: Boolean): ConnectionIO[Map[UUID, (Page, Role)]] =
    rawAccessManyC(ids, s, includeDeleted).flatMap(withLockC(_, s))

  protected def pageAccessC(id: UUID,
                            s: AuthSession,
                            includeDeleted: Boolean = false): ConnectionIO[Option[(Page, Role)]] =
    accessManyC(List(id), s, includeDeleted).map(_.get(id))

  /** 保護を考えない権限と、実効の権限（保護の判定用）を1回で求める */
  def rawAndPageAccess(id: UUID, s: AuthSession): IO[(Option[(Page, Role)], Option[(Page, Role)])] =
    tx(rawAccessManyC(List(id), s, includeDeleted = false).flatMap(raw =>
      withLockC(raw, s).map(eff => (raw.get(id), eff.get(id)))
    ))

  /** ページと、そのユーザーの実効権限。権限がなければ None（存在しない場合と区別しない）。 */
  def pageAccess(id: UUID, s: AuthSession): IO[Option[(Page, Role)]] = tx(pageAccessC(id, s))

  /** 複数ページの pageAccess をまとめて行う（権限のないページは含めない）。 */
  def pagesAccess(ids: List[UUID], s: AuthSession): IO[Map[UUID, (Page, Role)]] =
    tx(accessManyC(ids, s, includeDeleted = false))

  /** ids のうち見えるものを、順序を保って返す。 */
  def visiblePages(ids: List[UUID], s: AuthSession): IO[List[(Page, Role)]] =
    pagesAccess(ids, s).map(m => ids.flatMap(m.get))

  /** 削除済みページも含めた権限（ゴミ箱の操作用）。 */
  def pageAccessAny(id: UUID, s: AuthSession): IO[Option[(Page, Role)]] = tx(pageAccessC(id, s, includeDeleted = true))
  def pagesAccessAny(ids: List[UUID], s: AuthSession): IO[Map[UUID, (Page, Role)]] =
    tx(accessManyC(ids, s, includeDeleted = true))

  // ---------------------------------------------------------------- 閲覧できる人

  /** 有効なユーザー（IdP で停止中の人は除く）全員について、このページへの実効権限と根拠を求める。chainTitles は対象ページから根までのタイトル。 */
  def audience(pageId: UUID): IO[Option[Audience]] = tx {
    getPageC(pageId).flatMap {
      case None => none[Audience].pure[ConnectionIO]
      case Some(p) =>
        for {
          ws <- getWorkspaceC(p.workspaceId)
          wsAcl <- workspaceAclC(p.workspaceId)
          chain <- aclChainC(pageId)
          titles <- sql"""with recursive c as (
                             select id, parent_id, title, 0 as d from page where id = $pageId
                             union all select p.id, p.parent_id, p.title, c.d + 1 from page p join c on p.id = c.parent_id
                           ) select title from c order by d""".query[String].to[List]
          users <-
            sql"""select u.id, u.name, u.email, coalesce(array_agg(g.id) filter (where g.id is not null), '{}')
                           from app_user u left join group_member m on m.user_id = u.id left join user_group g on g.id = m.group_id
                           where not u.disabled and u.idp_revoked_at is null
                           group by u.id, u.name, u.email order by u.name"""
              .query[(UUID, String, Option[String], List[UUID])].to[List]
        } yield {
          val entries = users.flatMap {
            (id, name, email, gids) =>
              val who = gids.map(Principal(PrincipalType.Group, _)).toSet + Principal(PrincipalType.User, id)
              Acl.explain(chain, wsAcl, ws.flatMap(_.defaultRole), who).map((r, src) =>
                AudienceEntry(id, name, email, r, src)
              )
          }
          Some(Audience(entries, titles))
        }
    }
  }

  /**
   * 指定したユーザーそれぞれの、このページへの実効権限（pageAccess と同じ規則で、保護も考える）。
   * 無効なユーザー・IdP で停止中のユーザー・権限のないユーザーは含めない。
   */
  def userRoles(pageId: UUID, users: Set[UUID]): IO[Map[UUID, Role]] =
    if users.isEmpty then IO.pure(Map.empty)
    else
      tx {
        val arr = users.toArray
        getPageC(pageId).flatMap {
          case None => Map.empty[UUID, Role].pure[ConnectionIO]
          case Some(p) =>
            for {
              ws <- getWorkspaceC(p.workspaceId)
              wsAcl <- workspaceAclC(p.workspaceId)
              chain <- aclChainC(pageId)
              us <-
                sql"""select u.id, coalesce(array_agg(g.id) filter (where g.id is not null), '{}')
                            from app_user u left join group_member m on m.user_id = u.id left join user_group g on g.id = m.group_id
                            where not u.disabled and u.idp_revoked_at is null and u.id = any($arr) group by u.id"""
                  .query[(UUID, List[UUID])].to[List]
              lockedOut <-
              (fr"select x from unnest($arr::uuid[]) x join page on page.id = $pageId where" ++ lockedOutForFr(fr"x"))
                .query[UUID].to[List].map(_.toSet)
            } yield us.flatMap {
              (id, gids) =>
                Acl.resolve(
                  chain,
                  wsAcl,
                  ws.flatMap(_.defaultRole),
                  gids.map(Principal(PrincipalType.Group, _)).toSet + Principal(PrincipalType.User, id)
                ).map(r => id -> (if r == Role.Edit && lockedOut(id) then Role.View else r))
            }.toMap
        }
      }

  // ---------------------------------------------------------------- 管理画面（共有の有無によらない. 管理者だけに返す）

  /** すべてのワークスペース（ゴミ箱のものは除く. 名前順）. */
  def adminWorkspaces: IO[List[AdminWorkspace]] = tx(
    (fr"""select w.id, w.name, w.default_role, u.name,
                 count(a.*) filter (where a.principal_type = ${PrincipalType.User}),
                 count(a.*) filter (where a.principal_type = ${PrincipalType.Group}),
                 count(a.*) filter (where a.role = ${Role.Edit}),
                 (select count(*) from page p where p.workspace_id = w.id and p.deleted_at is null
                    and (not p.inherit_acl or exists(select 1 from page_acl x where x.page_id = p.id and""" ++
      notExpired("x.expires_at") ++ fr""")))
          from workspace w left join app_user u on u.id = w.created_by
          left join workspace_acl a on a.workspace_id = w.id and""" ++ notExpired("a.expires_at") ++
      fr"where w.deleted_at is null group by w.id, w.name, w.default_role, u.name order by w.name, w.id")
      .query[AdminWorkspace].to[List]
  )

  def adminWorkspace(id: UUID): IO[Option[Workspace]] = tx(getWorkspaceC(id))

  /** ワークスペースの中で、個別の共有設定があるページ（権限を引き継がないものを先に）. */
  def adminRestrictedPages(wsId: UUID): IO[List[AdminPage]] = tx(
    (fr"""select p.id, p.title, p.icon, p.inherit_acl, count(a.*) from page p
          left join page_acl a on a.page_id = p.id and""" ++ notExpired("a.expires_at") ++
      fr"""where p.workspace_id = $wsId and p.deleted_at is null
           group by p.id, p.title, p.icon, p.inherit_acl having not p.inherit_acl or count(a.*) > 0
           order by p.inherit_acl, p.title, p.id limit 500""").query[AdminPage].to[List]
  )

  // ---------------------------------------------------------------- page acl

  def getPageAcl(id: UUID): IO[Option[PageAcl]] = tx {
    sql"select inherit_acl from page where id = $id and deleted_at is null".query[Boolean].option.flatMap {
      case None => none[PageAcl].pure[ConnectionIO]
      case Some(inh) =>
        (fr"select principal_type, principal_id, role, expires_at from page_acl where page_id = $id and" ++
          notExpired())
          .query[(PrincipalType, UUID, Role, Option[Instant])].to[List]
          .map(rs =>
            Some(PageAcl(
              inh,
              aclEntries(rs.map(r => (r._1, r._2, r._3))),
              rs.collect { case (t, i, _, Some(at)) => Principal(t, i) -> at }.toMap
            ))
          )
    }
  }

  def setPageAcl(id: UUID, acl: PageAcl): IO[Boolean] = tx {
    sql"update page set inherit_acl = ${acl.inherit}, updated_at = now() where id = $id and deleted_at is null".update.run.flatMap {
      case 0 => false.pure[ConnectionIO]
      case _ =>
        replaceAclC("page_acl", "page_id", id, acl.entries.distinctBy(_.principal), acl.expires).as(true)
    }
  }
}
