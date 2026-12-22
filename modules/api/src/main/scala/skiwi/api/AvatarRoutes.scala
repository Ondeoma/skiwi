package skiwi.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Encoder
import org.http4s.*
import org.http4s.circe.CirceEntityEncoder.*
import org.http4s.headers.`Content-Type`
import org.typelevel.ci.CIString
import sbirds.db.IdpAvatar
import sbirds.http.AvatarSync
import sbirds.shared.LibErrorCode
import skiwi.core.AgentAccounts
import skiwi.db.{ImportPeople, OpsStore}

import java.time.Instant
import java.util.UUID
import skiwi.core.ErrorCode

final case class AvatarDto(avatarUrl: Option[String]) derives Encoder.AsObject

/**
 * ユーザーのアイコン。画像はブラウザで正方形に縮めてから送る（PNG・JPEG・WebP、200KB まで）。
 *  - `GET /api/users/{id}/avatar`: ログイン中のユーザーなら誰のものでも見られる（`?v=` 付きは長くキャッシュする）
 *  - `PUT /api/me/avatar`（本文が画像そのもの）・`DELETE /api/me/avatar`: 自分のアイコンを変える・消す
 *
 * アイコンを sruru と連携しているあいだ（avatarSync.enabled）は、上げる・外すを skiwi に保存せず sruru に送り、
 * 表示も IdP のアイコンにする. 保存してあるアイコンには触らない（連携をやめれば、また出る）.
 */
final class AvatarRoutes(ops: OpsStore,
                         protected val sessions: SessionAuth,
                         avatarSync: AvatarSync = AvatarSync.none,
                         maxBytes: Int = AvatarRoutes.MaxBytes)
  extends RouteSupport {

  import AvatarRoutes.*

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {

    case req @ GET -> Root / "api" / "users" / UUIDVar(id) / "avatar" => getUserAvatar(req, id)
    case req @ PUT -> Root / "api" / "me" / "avatar" => putMeAvatar(req)
    case req @ DELETE -> Root / "api" / "me" / "avatar" => deleteMeAvatar(req)
  }

  private def getUserAvatar(req: Request[IO], id: UUID): IO[Response[IO]] =
    authed(req) { _ =>
      val versioned = req.uri.query.params.contains("v")
      // 連携中は、保存したアイコンを使わない
      (if avatarSync.enabled then IO.pure(None) else ops.avatar(id)).flatMap {
        // 自分で登録したアイコンがなければ（連携中は常に）IdP のアイコンへ（http(s) の URL だけ. 制御文字・ほかのスキームは使わない）
        case None => ops.pictures(List(id)).flatMap(_.get(id).filter(AvatarRoutes.httpUrl) match {
            case Some(pic) => Response[IO](Status.Found).putHeaders(
                Header.Raw(CIString("Location"), pic),
                Header.Raw(CIString("Cache-Control"), "private, max-age=300")
              ).pure[IO]
            case None => err(ErrorCode.AvatarNotSet).map(_.putHeaders(Header.Raw(
                CIString("Cache-Control"),
                "private, max-age=300"
              )))
          })
        case Some((ct, data, _)) =>
          Response[IO](Status.Ok).withBodyStream(fs2.Stream.chunk(fs2.Chunk.array(data))).putHeaders(
            Header.Raw(CIString("Content-Length"), data.length.toString),
            Header.Raw(CIString("Content-Type"), ct),
            Header.Raw(CIString("X-Content-Type-Options"), "nosniff"),
            Header.Raw(CIString("Content-Security-Policy"), "sandbox; default-src 'none'"),
            Header.Raw(
              CIString("Cache-Control"),
              if versioned then "private, max-age=31536000, immutable" else "private, max-age=300"
            )
          ).pure[IO]
      }
    }

  private def putMeAvatar(req: Request[IO]): IO[Response[IO]] =
    authed(req) { s =>
      val ct = req.headers.get[`Content-Type`].map(c => s"${c.mediaType.mainType}/${c.mediaType.subType}")
      ct.filter(Types.contains) match {
        case None => err(ErrorCode.AvatarUnsupportedType)
        case Some(t) =>
          if req.contentLength.exists(_ > maxBytes) then err(ErrorCode.AvatarTooLarge)
          else
            req.body.take(maxBytes.toLong + 1).compile.to(Array).flatMap { data =>
              if data.length > maxBytes then err(ErrorCode.AvatarTooLarge)
              else if !looksLike(t, data) then err(ErrorCode.AvatarUnreadable)
              else if avatarSync.enabled then synced(s.user)(avatarSync.upload(_, data, t))
              else ops.saveAvatar(s.user.id, t, data).flatMap(v => Ok(AvatarDto(Some(url(s.user.id, v)))))
            }
      }
    }

  private def deleteMeAvatar(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s =>
      if avatarSync.enabled then synced(s.user)(avatarSync.remove)
      else ops.deleteAvatar(s.user.id) *> Ok(AvatarDto(None))
    )

  /**
   * 連携中に、sruru の利用者（sub）として f（sruru への送信）を行い、版を付け直した IdP のアイコンの URL を返す.
   * sruru にいない人（エージェント専用アカウント・取り込みで作った人）は断る
   * （skiwi に保存しても、連携中は表示に使わないので、変わらないまま成功したように見えてしまうため）.
   */
  private def synced(u: skiwi.core.User)(f: String => IO[Either[String, Unit]]): IO[Response[IO]] =
    if u.sub.startsWith(AgentAccounts.Prefix) || u.sub.startsWith(ImportPeople.Prefix) then
      err(ErrorCode.AvatarSyncNoAccount)
    else
      f(u.sub).flatMap {
        case Left(e) => err(LibErrorCode.AvatarSyncUploadFailed, e)
        case Right(_) => IO.realTimeInstant.flatMap(ops.bustPicture(u.id, _)).flatMap(p => Ok(AvatarDto(p)))
      }

}

object AvatarRoutes {
  val MaxBytes = 200 * 1024
  private val Types = Set("image/png", "image/jpeg", "image/webp")

  def url(userId: UUID, version: Instant): String = s"/api/users/$userId/avatar?v=${version.toEpochMilli}"

  /**
   * 表示するアイコンの URL（自分で登録したもの → IdP のもの）. どちらもない人は含まない.
   * アイコンを sruru と連携しているあいだ（IdpAvatar）は、自分で登録したものを使わず IdP のものだけ.
   */
  def urls(ops: OpsStore, userIds: List[UUID]): IO[Map[UUID, String]] =
    if IdpAvatar.synced then ops.pictures(userIds)
    else
      (ops.avatarVersions(userIds), ops.pictures(userIds)).mapN((vs, pics) =>
        pics ++ vs.map((id, v) => id -> url(id, v))
      )

  /** 先頭のバイトが、名乗った種類の画像のものか */
  private[api] def looksLike(contentType: String, d: Array[Byte]): Boolean =
    Types.contains(contentType) && sbirds.shared.ImageType.detect(d).contains(contentType)

  private def httpUrl(u: String): Boolean =
    (u.startsWith("https://") || u.startsWith("http://")) && u.length <= 2000 && !u.exists(c => c < ' ' || c == 0x7f)
}
