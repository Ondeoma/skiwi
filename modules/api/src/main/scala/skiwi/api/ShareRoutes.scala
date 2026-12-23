package skiwi.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import sbirds.auth.Crypto
import com.comcast.ip4s.{Cidr, IpAddress}
import sbirds.db.SharedCounter
import skiwi.core.*
import skiwi.db.{AttachmentStore, DocStore, PageShare, ShareStore, ShareUpdate, Store}

import java.time.Instant
import java.util.UUID

/**
 * ゲスト（未ログイン）向けの読み取り専用の公開の設定（/api/pages/{id}/share. 要Edit）と、管理者向けの一覧。
 * ゲスト向けの入口（/api/public/…・/s/… の HTML・robots.txt・sitemap.xml）は GuestRoutes（routes にまとめて入れる）。
 */
final class ShareRoutes(protected val store: Store,
                        shares: ShareStore,
                        docs: DocStore,
                        attachments: AttachmentStore,
                        files: AttachmentRoutes,
                        protected val sessions: SessionAuth,
                        audit: Audit,
                        attempts: SharedCounter,
                        enabled: Boolean = true,
                        publicUrl: String = "",
                        webhooks: Option[WebhookService] = None,
                        trustedProxies: List[Cidr[IpAddress]] = Nil) extends PageRouteSupport {

  /** ゲスト向けの入口 */
  val guests: GuestRoutes =
    new GuestRoutes(
      store,
      shares,
      docs,
      attachments,
      files,
      sessions,
      new ShareUnlockLimit(attempts, trustedProxies),
      enabled,
      publicUrl
    )

  val routes: HttpRoutes[IO] = settingsRoutes <+> guests.routes

  private def settingsRoutes: HttpRoutes[IO] = HttpRoutes.of[IO] {

    // ------------------------------------------------------------ 設定（ログインユーザー）
    case req @ GET -> Root / "api" / "pages" / UUIDVar(id) / "share" => getPageShare(req, id)
    case req @ PUT -> Root / "api" / "pages" / UUIDVar(id) / "share" => putPageShare(req, id)
    case req @ POST -> Root / "api" / "pages" / UUIDVar(id) / "share" / "publish" => postPageSharePublish(req, id)
    case req @ GET -> Root / "api" / "pages" / UUIDVar(id) / "share" / "releases" => getPageShareReleases(req, id)
    case req @ GET -> Root / "api" / "pages" / UUIDVar(id) / "share" / "releases" / UUIDVar(rid) =>
      getPageShareRelease(req, id, rid)
    case req @ PATCH -> Root / "api" / "pages" / UUIDVar(id) / "share" / "releases" / UUIDVar(rid) =>
      patchPageShareRelease(req, id, rid)
    case req @ DELETE -> Root / "api" / "pages" / UUIDVar(id) / "share" => deletePageShare(req, id)
    case req @ PUT -> Root / "api" / "pages" / UUIDVar(id) / "guest-slug" => putPageGuestSlug(req, id)
    case req @ GET -> Root / "api" / "admin" / "shares" => getAdminShares(req)
    case req @ DELETE -> Root / "api" / "admin" / "shares" / UUIDVar(id) => deleteAdminShare(req, id)
  }

  private def getPageShare(req: Request[IO], id: UUID): IO[Response[IO]] =
    withEditor(req, id) {
      (user, _) =>
        (shares.get(id), shares.coveringAncestor(id), shares.pageSlug(id)).flatMapN {
          (own, anc, slug) =>
            // 親ページを見られない人には、親のタイトルと公開リンク（親の内容も見られる）を伏せる
            anc.traverse((s, t) =>
              store.pageAccess(s.pageId, user).map {
                case Some(_) => InheritedShareDto(s.pageId, t, s.token, s.slug, s.mode)
                case None => InheritedShareDto(s.pageId, "", "", None, s.mode)
              }
            ).flatMap { inherited =>
              own.traverse(fullDto).flatMap(d => Ok(ShareInfoDto(enabled, d, inherited, slug)))
            }
        }
    }

  private def putPageShare(req: Request[IO], id: UUID): IO[Response[IO]] =
    withEditor(req, id) {
      (s, p) =>
        if !enabled then err(ErrorCode.GuestShareDisabled)
        else
          body[SetShareReq](req) { b =>
            shares.get(id).flatMap { before =>
              validate(b, before) match {
                case Some(msg) => err(ErrorCode.InvalidInput, msg)
                case None =>
                  b.password.traverse(_.traverse(SharePassword.hash)).flatMap { hash =>
                    val u = ShareUpdate(
                      b.includeChildren,
                      b.expiresAt,
                      hash,
                      b.hideHeader,
                      b.sidebar,
                      b.mode,
                      b.startsAt,
                      b.slug,
                      b.indexable,
                      b.description,
                      b.showReleases
                    )
                    shares.upsert(id, Crypto.randomToken(24), s.user.id, u).flatMap {
                      case Left(e) => fail(e)
                      case Right(sh0) =>
                        // 公開版を固定するようにしたときは、その時点の内容を公開する
                        val pin = sh0.pinned && !before.exists(_.pinned)
                        for {
                          sh <- if pin then shares.publish(id, s.user.id).map(_.getOrElse(sh0)) else IO.pure(sh0)
                          _ <- if before.isEmpty then emitPublished(s, id, sh, None) else IO.unit
                          _ <- audit.log(
                            s,
                            if before.isEmpty then "page.public.enable" else "page.public.update",
                            "page",
                            id,
                            Json.obj(
                              "title" -> p.title.asJson,
                              "includeChildren" -> sh.includeChildren.asJson,
                              "expiresAt" -> sh.expiresAt.asJson,
                              "startsAt" -> sh.startsAt.asJson,
                              "password" -> sh.passwordHash.isDefined.asJson,
                              "mode" -> sh.mode.asJson,
                              "slug" -> sh.slug.asJson,
                              "indexable" -> sh.indexable.asJson
                            )
                          )
                          d <- fullDto(sh)
                          r <- Ok(d)
                        } yield r
                    }
                  }
              }
            }
          }
    }

  private def postPageSharePublish(req: Request[IO], id: UUID): IO[Response[IO]] =
    withEditor(req, id) {
      (s, p) =>
        decodeBody[Json](req).map(
          _.toOption.flatMap(_.hcursor.get[String]("note").toOption).map(_.trim).filter(_.nonEmpty).map(_.take(2000))
        ).flatMap { note =>
          shares.publish(id, s.user.id, note).flatMap {
            case None => err(ErrorCode.NotPublished)
            case Some(sh) =>
              audit.log(
                s,
                "page.public.publish",
                "page",
                id,
                Json.obj("title" -> p.title.asJson, "note" -> note.asJson)
              ) *>
                emitPublished(s, id, sh, note) *> fullDto(sh).flatMap(Ok(_))
          }
        }
    }

  private def getPageShareReleases(req: Request[IO], id: UUID): IO[Response[IO]] =
    withEditor(req, id)((_, _) => shares.releases(id).flatMap(rs => Ok(rs.map(releaseDto))))

  private def getPageShareRelease(req: Request[IO], id: UUID, rid: UUID): IO[Response[IO]] =
    withEditor(req, id) {
      (s, _) =>
        shares.releasePages(id, rid).flatMap {
          case None => err(ErrorCode.PublishedVersionNotFound)
          case Some((r, all)) =>
            // 公開した後で権限を絞った（いまは見られない）ページの内容は出さない
            store.pagesAccessAny(all.map(_.pageId), s).flatMap { acc =>
              val ps = all.filter(x => acc.contains(x.pageId))
              Ok(ReleaseContentDto(
                releaseDto(r),
                ps.map(x =>
                  ReleasePageDto(
                    x.pageId,
                    x.parentId,
                    x.title,
                    x.icon,
                    x.content.fold(Json.Null)(parseOrNull),
                    x.plainText
                  )
                )
              ))
            }
        }
    }

  private def patchPageShareRelease(req: Request[IO], id: UUID, rid: UUID): IO[Response[IO]] =
    withEditor(req, id) {
      (s, _) =>
        body[ReleaseNoteReq](req) { b =>
          val note = b.note.map(_.trim).filter(_.nonEmpty).map(_.take(2000))
          shares.setReleaseNote(id, rid, note).flatMap {
            case false => err(ErrorCode.PublishedVersionNotFound)
            case true => audit.log(
                s,
                "page.public.release_note",
                "page",
                id,
                Json.obj("releaseId" -> rid.asJson, "note" -> note.asJson)
              ) *> NoContent()
          }
        }
    }

  private def deletePageShare(req: Request[IO], id: UUID): IO[Response[IO]] =
    withEditor(req, id) {
      (s, p) => stopShare(s, id, p.title)
    }

  // 管理者は、共有されていないページの公開も止められる（公開中のページの一覧から）
  private def deleteAdminShare(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(s => store.pageTitle(id).flatMap(_.fold(err(ErrorCode.PageNotFound))(stopShare(s, id, _))))

  private def stopShare(s: AuthSession, id: UUID, title: String): IO[Response[IO]] =
    shares.delete(id).flatMap(removed =>
      audit.log(s, "page.public.disable", "page", id, Json.obj("title" -> title.asJson)).whenA(removed) *> NoContent()
    )

  private def putPageGuestSlug(req: Request[IO], id: UUID): IO[Response[IO]] =
    withEditor(req, id) {
      (s, p) =>
        body[PageSlugDto](req) { b =>
          val slug = b.slug.map(_.trim.toLowerCase).filter(_.nonEmpty)
          if slug.exists(x => !validSlug(PageSlug, x)) then
            err(ErrorCode.ShareSlugInvalid)
          else
            shares.setPageSlug(id, slug).flatMap {
              case Left(e) => fail(e)
              case Right(_) =>
                audit.log(
                  s,
                  "page.guest_slug",
                  "page",
                  id,
                  Json.obj("title" -> p.title.asJson, "slug" -> slug.asJson)
                ) *> Ok(PageSlugDto(slug))
            }
        }
    }

  private def getAdminShares(req: Request[IO]): IO[Response[IO]] =
    admin(req) { _ =>
      IO.realTimeInstant.flatMap { now =>
        shares.listAll.flatMap(xs =>
          Ok(xs.map(x =>
            AdminShareDto(x.share.pageId, x.title, x.icon, x.workspaceId, x.workspaceName, dto(x.share, now))
          ))
        )
      }
    }

  private val base = publicUrl.stripSuffix("/")

  private def dto(s: PageShare, now: Instant, pending: Option[Boolean] = None) =
    PublicShareDto(
      s.token,
      s.includeChildren,
      s.createdAt,
      s.createdBy,
      s.expiresAt,
      s.passwordHash.isDefined,
      s.expired(now),
      s.hideHeader,
      s.sidebar,
      s.mode,
      s.publishedAt,
      s.publishedBy,
      pending,
      s.startsAt,
      s.notStarted(now),
      s.slug,
      s.indexable,
      s.description,
      s.showReleases
    )

  private def fullDto(s: PageShare): IO[PublicShareDto] =
    (if s.pinned then shares.hasUnpublished(s).map(Some(_)) else IO.pure(None)).map(p => dto(s, Instant.now(), p))

  private def emitPublished(s: AuthSession, id: UUID, sh: PageShare, note: Option[String]): IO[Unit] =
    webhooks.traverse_(_.emit(
      "page.published",
      id,
      s.user.name,
      Json.obj("note" -> note.asJson, "publicUrl" -> s"$base/s/${sh.slug.getOrElse(sh.token)}".asJson)
    ))
  private def releaseDto(r: skiwi.db.ShareRelease) = ReleaseDto(r.id, r.publishedAt, r.publishedBy, r.note, r.pageCount)

  // --- 入力の確認 ------------------------------------------------------------------------
  private val ShareSlug = "^[a-z0-9][a-z0-9-]{1,62}[a-z0-9]$".r
  private val PageSlug = "^[a-z0-9]([a-z0-9-]{0,62}[a-z0-9])?$".r
  private val UuidLike = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$".r
  private def validSlug(r: scala.util.matching.Regex, s: String) = r.matches(s) && !UuidLike.matches(s)

  private def validate(b: SetShareReq, before: Option[PageShare]): Option[String] = {
    val starts = b.startsAt.getOrElse(before.flatMap(_.startsAt))
    val expires = b.expiresAt.getOrElse(before.flatMap(_.expiresAt))
    if b.password.flatten.exists(pw => pw.length < SharePassword.MinLength || pw.length > SharePassword.MaxLength) then
      Some(s"パスワードは${SharePassword.MinLength}〜${SharePassword.MaxLength}文字にしてください")
    else if b.sidebar.exists(v => !Set("auto", "show", "hide")(v)) then Some("sidebar は auto・show・hide のどれかにしてください")
    else if b.mode.exists(v => !Set("live", "pinned")(v)) then Some("mode は live か pinned にしてください")
    else if b.slug.flatten.exists(s => !validSlug(ShareSlug, s)) then
      Some("URL名は半角の英小文字・数字・ハイフン（-）で入力してください（公開リンクは3〜64文字）")
    else if b.description.flatten.exists(_.length > 300) then Some("説明文は300文字までです")
    else if (starts, expires).tupled.exists((a, e) => !a.isBefore(e))
    then Some("公開の開始日時は、終了日時より前にしてください")
    else None
  }
}
