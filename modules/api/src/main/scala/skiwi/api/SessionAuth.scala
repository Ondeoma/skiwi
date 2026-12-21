package skiwi.api

import cats.effect.*
import cats.syntax.all.*
import org.http4s.*
import sbirds.auth.{Crypto, McpAccessTokens, McpGrant}
import sbirds.http.{HttpParts, SessionCookie}
import skiwi.core.*
import skiwi.db.{OpsStore, Store}
import sbirds.shared.AppError

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID
import scala.concurrent.duration.*

final case class ApiConfig(
  adminGroups: Set[String],
  cookieSecure: Boolean,
  sessionTtl: FiniteDuration = 7.days,
  cookieName: String = "skiwi_session",
  /** SCIMを使う場合、ログイン時のgroupsクレームでグループ所属を上書きしない（SCIMを正とする）。 */
  scimManagesGroups: Boolean = false,
  /** ゲスト向けの公開リンクを使えるようにする（PUBLIC_SHARING=false で無効）。 */
  publicSharing: Boolean = true)

/** 読み取り専用(read)スコープのAPIトークンで、更新系のリクエストが来た。 */
val ReadOnlyTokenError: AppError = AppError(ErrorCode.ApiTokenReadOnly)

/**
 * 認証: Cookieセッション、`Authorization: Bearer <APIトークン>`、または sruru が MCP 用に出したアクセストークン（JWT）。
 * mcp を渡すと、Claude Code などが OAuth で受け取ったトークンで MCP（とツールが呼ぶ REST）を使える。
 */
final class SessionAuth(store: Store, ops: OpsStore, cfg: ApiConfig, mcp: Option[McpAccessTokens] = None) {

  private val cookie = new SessionCookie(cfg.cookieName, cfg.cookieSecure, cfg.sessionTtl)

  private val safeMethods = Set(Method.GET, Method.HEAD, Method.OPTIONS)

  /** POST だが読むだけのもの（読み取り専用のトークンでも使える） */
  private val readOnlyPosts = Set("/api/pages/lookup")
  private def isRead(req: Request[IO]) =
    safeMethods.contains(req.method) || (req.method == Method.POST && readOnlyPosts.contains(req.uri.path.renderString))

  private def isAdmin(u: User, gs: List[Group]) = AgentAccounts.isAdmin(u.sub, gs.map(_.externalId), cfg.adminGroups)

  def fromRequest(req: Request[IO]): IO[Option[AuthSession]] =
    HttpParts.bearer(req) match {
      case Some(jwt) if mcp.isDefined && McpAccessTokens.looksLike(jwt.trim) =>
        mcp.traverse(_.verify(jwt.trim, Instant.now())).map(_.flatten).flatMap(_.flatTraverse(fromOAuth(_, req)))
      case Some(token) =>
        ops.findToken(Crypto.sha256(token), Instant.now()).flatMap {
          case None => IO.pure(None)
          // 外部サービス連携のトークンは、ページの一括参照にだけ使える（それ以外は認証なしと同じ扱い）
          case Some((_, _, _, "lookup"))
              if !(req.method == Method.POST && readOnlyPosts.contains(req.uri.path.renderString)) =>
            IO.pure(None)
          case Some((u, gs, tid, scope)) =>
            val ro = scope != "write"
            if ro && !isRead(req) then IO.raiseError(ReadOnlyTokenError)
            // API トークンには管理者の権限を付けない（漏れたトークンで管理の操作・全ページの閲覧をさせない）
            else IO.pure(Some(AuthSession(u, gs, isAdmin = false, AuthVia.Token(tid, ro))))
        }
      case None =>
        cookie.hash(req) match {
          case None => IO.pure(None)
          case Some(hash) =>
            store.findSession(hash, Instant.now()).map(_.map((u, gs) => AuthSession(u, gs, isAdmin(u, gs))))
        }
    }

  /**
   * MCP のアクセストークンの持ち主: sub の利用者（一度 skiwi にログインした人. 無効・IdP で止めた・エージェント専用アカウントは除く）。
   * API トークンと同じ扱い（管理者の権限なし・:write が無ければ読み取り専用）。トークンの ID はクライアントごとに決まった値（クライアントの ID から作る）。
   */
  private def fromOAuth(g: McpGrant, req: Request[IO]): IO[Option[AuthSession]] =
    store.usableBySub(g.sub).flatMap(_.traverse { (u, gs) =>
      val ro = !g.canWrite
      val tid = UUID.nameUUIDFromBytes(("oauth:" + g.clientId).getBytes(StandardCharsets.UTF_8))
      if ro && !isRead(req) then IO.raiseError(ReadOnlyTokenError)
      else IO.pure(AuthSession(u, gs, isAdmin = false, AuthVia.Token(tid, ro)))
    })

  /** 別のユーザーとしての権限確認用（メンションの通知先が閲覧できるかなど）。無効なユーザーは None。 */
  def sessionFor(userId: java.util.UUID): IO[Option[AuthSession]] =
    store.userWithGroups(userId).map(_.map((u, gs) => AuthSession(u, gs, isAdmin(u, gs))))

  /**
   * トークンの持ち主が管理者（ADMIN_GROUPS のグループにいる人. エージェント専用アカウントは除く）か.
   * トークンのセッションは isAdmin を付けないので、トークンで使ってよい管理の口（取り込みなど）はこれで確かめる.
   */
  def holderIsAdmin(s: AuthSession): Boolean = isAdmin(s.user, s.groups)

  def adminGroups: Set[String] = cfg.adminGroups
  def cookieSecure: Boolean = cfg.cookieSecure

  /**
   * 新しいセッションを発行し、Set-Cookie用のクッキーを返す。
   * claims は OIDC でログインしたときの LoginResult.sessionClaims（アプリの一覧・アカウントの確かめに要る項目だけ）。
   */
  def issue(user: User, claims: Option[String] = None): IO[ResponseCookie] =
    cookie.issue((hash, expires) => store.createSession(hash, user.id, expires, claims))

  /** sbirds のアプリの表示名（ログインしたときにセッションに持った項目にある. API キーや開発用のログインでは空）. */
  def appNames(req: Request[IO]): IO[Map[String, String]] = cookie.appNames(req)(store.sessionClaims)

  /** セッションを消し、Cookie を消す指示を返す. */
  def revoke(req: Request[IO]): IO[ResponseCookie] = cookie.revoke(req)(store.deleteSession)
}
