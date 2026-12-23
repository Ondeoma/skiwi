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

import java.time.Instant
import java.util.UUID

final case class TrashedWorkspace(id: UUID, name: String, deletedAt: Instant, deletedBy: Option[String])

/** ワークスペースの作成・一覧・名前変更・削除（ゴミ箱）。 */
trait WorkspaceStore extends AccessStore {

  // ---------------------------------------------------------------- workspaces

  def createWorkspace(name: String, creator: UUID): IO[Workspace] = tx {
    for {
      ws <- sql"insert into workspace (name, created_by) values ($name, $creator) returning id, name, default_role"
        .query[Workspace].unique
      _ <- sql"""insert into workspace_acl (workspace_id, principal_type, principal_id, role)
                 values (${ws.id}, ${PrincipalType.User}, $creator, ${Role.Edit})""".update.run
    } yield ws
  }

  /** 見えるワークスペース（権限付き）。ワークスペース権限があるもの＋ページ単位で共有されているもの。 */
  def listWorkspaces(s: AuthSession): IO[List[(Workspace, Role)]] = tx {
    for {
      all <- sql"select id, name, default_role from workspace where deleted_at is null order by name".query[
        Workspace
      ].to[List]
      acls <- (fr"select workspace_id, principal_type, principal_id, role from workspace_acl where" ++ notExpired())
        .query[(UUID, PrincipalType, UUID, Role)].to[List]
      shared <- (fr"select distinct p.workspace_id" ++ sharedPagesFr(s)).query[UUID].to[List].map(_.toSet)
    } yield {
      val byWs = acls.groupMap(_._1)(r => AclEntry(Principal(r._2, r._3), r._4))
      all.flatMap { ws =>
        wsRole(ws, byWs.getOrElse(ws.id, Nil), s) match {
          case Some(r) => Some(ws -> r)
          case None if shared(ws.id) => Some(ws -> Role.View) // 一部ページのみ共有: ツリー側で絞り込む
          case None => None
        }
      }
    }
  }

  /** ワークスペースの名前（削除されていないもの. 権限の確認なし. 見えるページのワークスペースの名前を出すときに使う） */
  def workspaceNames(ids: List[UUID]): IO[Map[UUID, String]] =
    if ids.isEmpty then IO.pure(Map.empty)
    else {
      val arr = ids.distinct.toArray
      tx(sql"select id, name from workspace where id = any($arr) and deleted_at is null".query[(UUID, String)].to[List]
        .map(_.toMap))
    }

  /** ワークスペースが見えるか（listWorkspaces に含まれるか）。直下の権限、またはページ単位の共有がある。 */
  def workspaceVisible(id: UUID, s: AuthSession): IO[Boolean] = tx {
    workspaceRoleC(id, s, includeDeleted = false).flatMap {
      case Some(_) => true.pure[ConnectionIO]
      case None =>
        (fr"select exists(select 1" ++ sharedPagesFr(s) ++ fr"and p.workspace_id = $id" ++
          fr"and exists(select 1 from workspace w where w.id = $id and w.deleted_at is null))").query[Boolean].unique
    }
  }

  /** ワークスペース直下（ルート）に対する権限。ページ作成可否の判定に使う。 */
  def workspaceRole(id: UUID, s: AuthSession): IO[Option[(Workspace, Role)]] =
    tx(workspaceRoleC(id, s, includeDeleted = false))

  // ---------------------------------------------------------------- ワークスペースの名前変更・削除

  def renameWorkspace(id: UUID, name: String): IO[Option[Workspace]] = tx(
    sql"update workspace set name = $name where id = $id and deleted_at is null returning id, name, default_role".query[
      Workspace
    ].option
  )

  /** ワークスペースをゴミ箱へ（中のページも同じ時刻で削除扱い）。 */
  def deleteWorkspace(id: UUID, by: UUID): IO[Boolean] = tx {
    sql"update workspace set deleted_at = now(), deleted_by = $by where id = $id and deleted_at is null".update.run.flatMap {
      case 0 => false.pure[ConnectionIO]
      case _ =>
        sql"""update page set deleted_at = now(), deleted_by = $by, deleted_root = id
              where workspace_id = $id and deleted_at is null""".update.run.as(true)
    }
  }

  def restoreWorkspace(id: UUID): IO[Option[Workspace]] = tx {
    sql"select deleted_at from workspace where id = $id and deleted_at is not null".query[Instant].option.flatMap {
      case None => none[Workspace].pure[ConnectionIO]
      case Some(at) =>
        sql"""update page set deleted_at = null, deleted_by = null, deleted_root = null
              where workspace_id = $id and deleted_at = $at""".update.run *>
          sql"update workspace set deleted_at = null, deleted_by = null where id = $id returning id, name, default_role"
            .query[Workspace].option
    }
  }

  def purgeWorkspace(id: UUID): IO[Option[List[String]]] = tx {
    sql"select exists(select 1 from workspace where id = $id and deleted_at is not null)".query[
      Boolean
    ].unique.flatMap {
      case false => none[List[String]].pure[ConnectionIO]
      case true =>
        for {
          keys <-
            sql"select a.s3_key from attachment a join page p on p.id = a.page_id where p.workspace_id = $id".query[
              String
            ].to[List]
          _ <- sql"delete from workspace where id = $id".update.run
        } yield Some(keys)
    }
  }

  /** 削除済みワークスペースの権限（ゴミ箱の操作用）。 */
  def workspaceRoleAny(id: UUID, s: AuthSession): IO[Option[(Workspace, Role)]] =
    tx(workspaceRoleC(id, s, includeDeleted = true))

  /** 削除済みワークスペースのうち、編集権限があったもの（新しい順）。 */
  def trashedWorkspaces(s: AuthSession): IO[List[TrashedWorkspace]] = tx {
    sql"""select w.id, w.name, w.default_role, w.deleted_at, u.name from workspace w
          left join app_user u on u.id = w.deleted_by where w.deleted_at is not null order by w.deleted_at desc"""
      .query[(Workspace, Instant, Option[String])].to[List].flatMap { ws =>
        // ワークスペースの権限はまとめて読む
        val ids = ws.map(_._1.id).toArray
        val acls =
          if s.seesAll || ids.isEmpty then Map.empty[UUID, List[AclEntry]].pure[ConnectionIO]
          else
            (fr"select workspace_id, principal_type, principal_id, role from workspace_acl where workspace_id = any($ids) and" ++
              notExpired())
              .query[(UUID, PrincipalType, UUID, Role)].to[List].map(_.groupMap(_._1)(r =>
                AclEntry(Principal(r._2, r._3), r._4)
              ))
        acls.map { byWs =>
          ws.flatMap((w, at, by) =>
            Option.when(wsRole(
              w,
              byWs.getOrElse(w.id, Nil),
              s
            ).contains(Role.Edit))(TrashedWorkspace(w.id, w.name, at, by))
          )
        }
      }
  }
}
