package skiwi.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import skiwi.core.*
import skiwi.db.{OpsStore, PageAcl}

import java.util.UUID

/** 共有の設定（ワークスペース・ページ）の表示と保存. 通常の画面（ApiRoutes）と管理画面（AdminSpaceRoutes）で共通. 権限は呼ぶ側で確かめる. */
trait AclRouteSupport extends PageRouteSupport {
  protected def ops: OpsStore
  protected def audit: Audit
  protected def accessChanged: AccessChanged

  protected def workspaceAclView(ws: Workspace): IO[Response[IO]] =
    (store.workspaceAcl(ws.id), store.workspaceAclExpiry(ws.id)).flatMapN(aclView).flatMap(v =>
      Ok(WorkspaceAclViewDto(ws.defaultRole, v))
    )

  /** adjust: 保存する前に一覧を直す（設定者が締め出されないようにするなど）. */
  protected def saveWorkspaceAcl(s: AuthSession,
                                 ws: Workspace,
                                 b: WorkspaceAclDto,
                                 action: String = "workspace.acl")(
    adjust: List[AclEntry] => List[AclEntry]): IO[Response[IO]] = {
    val entries = adjust(entriesOf(b.entries))
    for {
      before <- store.workspaceAcl(ws.id)
      res <- store.setWorkspaceAcl(ws.id, b.defaultRole, entries, expiries(b.entries))
      resp <- res match {
        case Left(e) => fail(e)
        case Right(_) =>
          audit.log(
            s,
            action,
            "workspace",
            ws.id,
            Json.obj("defaultRole" -> b.defaultRole.map(_.asString).asJson, "entries" -> aclJson(entries))
          ) *>
            notifyShared(
              s,
              None,
              Some(ws.name),
              granted(before, entries),
              Some(ws.id),
              b.notifyByMail.getOrElse(true)
            ) *>
            accessChanged *> NoContent()
      }
    } yield resp
  }

  protected def pageAclView(id: UUID): IO[Response[IO]] =
    store.getPageAcl(id).flatMap {
      case None => err(ErrorCode.PageNotFound)
      case Some(a) => aclView(a.entries, a.expires).flatMap(v => Ok(AclViewDto(a.inherit, v)))
    }

  protected def savePageAcl(s: AuthSession, id: UUID, b: AclDto, action: String = "page.acl")(
    adjust: List[AclEntry] => List[AclEntry]): IO[Response[IO]] = {
    val entries = adjust(entriesOf(b.entries))
    for {
      before <- store.getPageAcl(id).map(_.fold(List.empty[AclEntry])(_.entries))
      ok <- store.setPageAcl(id, PageAcl(b.inherit, entries, expiries(b.entries)))
      resp <-
        if !ok then err(ErrorCode.PageNotFound)
        else
          audit.log(
            s,
            action,
            "page",
            id,
            Json.obj("inherit" -> b.inherit.asJson, "entries" -> aclJson(entries))
          ) *>
            notifyShared(s, Some(id), None, granted(before, entries), mail = b.notifyByMail.getOrElse(true)) *>
            accessChanged *> NoContent()
    } yield resp
  }

  private def entriesOf(es: List[AclEntryDto]): List[AclEntry] =
    es.map(e => AclEntry(Principal(e.principalType, e.principalId), e.role)).distinctBy(_.principal)

  private def aclView(entries: List[AclEntry], expires: Map[Principal, java.time.Instant]): IO[List[AclEntryViewDto]] =
    ops.principalNames(entries.map(_.principal.id)).map { names =>
      entries.map { e =>
        val n = names.get(e.principal.id)
        AclEntryViewDto(
          e.principal.tpe,
          e.principal.id,
          e.role,
          n.fold("(不明)")(_.name),
          n.flatMap(_.detail),
          expires.get(e.principal)
        )
      }
    }

  /** 期限付きのエントリ（過去の日時は無視する） */
  private def expiries(es: List[AclEntryDto]): Map[Principal, java.time.Instant] = {
    val now = java.time.Instant.now()
    es.collect {
      case e if e.expiresAt.exists(_.isAfter(now)) => Principal(e.principalType, e.principalId) -> e.expiresAt.get
    }.toMap
  }

  private def aclJson(entries: List[AclEntry]): Json =
    entries.map(e =>
      Json.obj(
        "type" -> e.principal.tpe.asString.asJson,
        "id" -> e.principal.id.toString.asJson,
        "role" -> e.role.asString.asJson
      )
    ).asJson

  /** 新たに付与された（または権限が上がった）プリンシパル。共有通知の対象。 */
  private def granted(before: List[AclEntry], after: List[AclEntry]): List[(Principal, Role)] = {
    val old = before.map(e => e.principal -> e.role).toMap
    after.collect { case e if old.get(e.principal).forall(_ < e.role) => e.principal -> e.role }
  }

  /** 共有通知を画面の中の通知と（mail なら）メールアウトボックスに積む（本人は除く）。 */
  private def notifyShared(s: AuthSession,
                           pageId: Option[UUID],
                           wsName: Option[String],
                           grants: List[(Principal, Role)],
                           wsId: Option[UUID] = None,
                           mail: Boolean = true): IO[Unit] =
    grants.groupMap(_._2)(_._1).toList.traverse_ {
      (role, ps) =>
        ops.expandToUsers(ps).flatMap { users =>
          val to = users - s.user.id
          pageId match {
            case Some(pid) => ops.enqueueShared(pid, to, s.user.name, role.asString, mail).void
            case None =>
              ops.enqueueSharedWorkspace(to, s.user.name, role.asString, wsName.getOrElse(""), wsId, mail).void
          }
        }
    }.handleErrorWith(e => sbirds.observe.Log.report(ErrorCode.NotifyEnqueueFailed, s"share: $e", e))
}
