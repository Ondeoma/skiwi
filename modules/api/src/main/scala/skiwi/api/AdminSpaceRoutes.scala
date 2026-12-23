package skiwi.api

import cats.effect.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import skiwi.core.*
import skiwi.db.{AdminPage, AdminWorkspace, OpsStore, Store}

import java.util.UUID

/**
 * 管理画面の「ワークスペース」. 管理者に共有されていないものも含めて、名前と共有の設定だけを扱う（ページの中身は返さない）.
 * 中身を見るには、ここで自分を共有に加える. 変更は監査ログに admin.workspace.acl・admin.page.acl として残る.
 */
final class AdminSpaceRoutes(protected val store: Store,
                             protected val ops: OpsStore,
                             protected val sessions: SessionAuth,
                             protected val audit: Audit,
                             protected val accessChanged: AccessChanged = IO.unit) extends AclRouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "admin" / "workspaces" => getWorkspaces(req)
    case req @ GET -> Root / "api" / "admin" / "workspaces" / UUIDVar(id) / "acl" => getWorkspaceAcl(req, id)
    case req @ PUT -> Root / "api" / "admin" / "workspaces" / UUIDVar(id) / "acl" => putWorkspaceAcl(req, id)
    case req @ GET -> Root / "api" / "admin" / "workspaces" / UUIDVar(id) / "pages" => getWorkspacePages(req, id)
    case req @ GET -> Root / "api" / "admin" / "pages" / UUIDVar(id) / "acl" => getPageAcl(req, id)
    case req @ PUT -> Root / "api" / "admin" / "pages" / UUIDVar(id) / "acl" => putPageAcl(req, id)
  }

  private def getWorkspaces(req: Request[IO]): IO[Response[IO]] =
    admin(req)(s =>
      for {
        all <- store.adminWorkspaces
        mine <- store.listWorkspaces(s)
        res <- Ok(all.map(dto(_, mine.map(_._1.id).toSet)))
      } yield res
    )

  private def getWorkspaceAcl(req: Request[IO], id: UUID): IO[Response[IO]] =
    withAnyWs(req, id)((_, ws) => workspaceAclView(ws))

  // 管理者が自分を外せるよう、一覧はそのまま保存する（締め出されても、この画面から戻せる）
  private def putWorkspaceAcl(req: Request[IO], id: UUID): IO[Response[IO]] =
    withAnyWs(req, id)((s, ws) =>
      body[WorkspaceAclDto](req)(saveWorkspaceAcl(s, ws, _, "admin.workspace.acl")(identity))
    )

  private def getWorkspacePages(req: Request[IO], id: UUID): IO[Response[IO]] =
    withAnyWs(req, id)((_, _) => store.adminRestrictedPages(id).flatMap(ps => Ok(ps.map(dto))))

  private def getPageAcl(req: Request[IO], id: UUID): IO[Response[IO]] = admin(req)(_ => pageAclView(id))

  private def putPageAcl(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(s => body[AclDto](req)(savePageAcl(s, id, _, "admin.page.acl")(identity)))

  private def withAnyWs(req: Request[IO], id: UUID)(
    f: (AuthSession, Workspace) => IO[Response[IO]]): IO[Response[IO]] =
    admin(req)(s => store.adminWorkspace(id).flatMap(_.fold(err(ErrorCode.WorkspaceNotFound))(f(s, _))))

  private def dto(w: AdminWorkspace, mine: Set[UUID]): AdminWorkspaceDto =
    AdminWorkspaceDto(
      w.workspace.id,
      w.workspace.name,
      w.workspace.defaultRole,
      w.createdBy,
      w.people,
      w.groups,
      w.editors,
      w.pages,
      mine(w.workspace.id)
    )

  private def dto(p: AdminPage): AdminPageDto = AdminPageDto(p.id, p.title, p.icon, p.inherit, p.entries)
}
