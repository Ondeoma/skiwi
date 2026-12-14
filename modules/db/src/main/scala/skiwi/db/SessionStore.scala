package skiwi.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import skiwi.core.*
import skiwi.db.SqlParts.*

import java.time.Instant
import java.util.UUID

/** セッションとログインの途中の状態（OIDC の state）。 */
trait SessionStore extends TxStore {

  /** セッションの表の SQL（sbirds-lib. ログインの途中の状態は期限の決め方が違うので、ここで書く）. */
  private val sessions = SessionSql()

  // ---------------------------------------------------------------- sessions / oidc state

  def createSession(tokenHash: Array[Byte],
                    userId: UUID,
                    expiresAt: Instant,
                    claims: Option[String] = None): IO[Unit] = tx(
    sessions.create(tokenHash, userId, expiresAt, claims)
  )

  /** セッションに持った、アプリの一覧・アカウントの確かめに要る項目（OIDC でログインしたとき. AppNames.fromStored で読む）. */
  def sessionClaims(tokenHash: Array[Byte]): IO[Option[String]] =
    tx(sessions.claimsOf(tokenHash))

  def deleteSession(tokenHash: Array[Byte]): IO[Unit] =
    tx(sessions.delete(tokenHash)).void

  def findSession(tokenHash: Array[Byte], now: Instant): IO[Option[(User, List[Group])]] = tx {
    sessions.owner[User](
      tokenHash,
      now,
      fr"u.id, u.sub, u.email, u.name",
      Some(fr"not u.disabled and u.idp_revoked_at is null")
    ).flatMap {
      case None => none[(User, List[Group])].pure[ConnectionIO]
      case Some(u) => groupsOfC(u.id).map(gs => Some((u, gs)))
    }
  }

  def purgeExpiredSessions(now: Instant): IO[Int] = tx(sql"delete from session where expires_at <= $now".update.run)

  /** returnTo: ログイン後の戻り先（同じサイトの相対パス。確認済みのものだけ渡す） */
  def saveLoginState(state: String,
                     verifier: String,
                     nonce: String,
                     now: Instant,
                     returnTo: Option[String] = None): IO[Unit] = tx {
    val cutoff = now.minusSeconds(600)
    sql"delete from login_state where created_at < $cutoff".update.run *>
      sql"insert into login_state (state, verifier, nonce, return_to) values ($state, $verifier, $nonce, $returnTo)".update.run.void
  }

  /** state を1回だけ消費して (verifier, nonce, 戻り先) を返す。 */
  def takeLoginState(state: String, now: Instant): IO[Option[(String, String, Option[String])]] = tx {
    val cutoff = now.minusSeconds(600)
    sql"""delete from login_state where state = $state and created_at >= $cutoff
          returning verifier, nonce, return_to""".query[(String, String, Option[String])].option
  }
}
