package skiwi.api

import cats.effect.*
import com.comcast.ip4s.{Cidr, IpAddress}
import org.http4s.*
import sbirds.auth.Crypto
import sbirds.db.SharedCounter
import skiwi.db.PageShare

import java.time.Instant
import scala.concurrent.duration.*

/** 公開リンクのパスワード（PBKDF2-HMAC-SHA256）と、解錠済みのしるし（リンクごとの Cookie）。 */
object SharePassword {

  /** パスワードの長さ（文字数） */
  val MinLength = 8
  val MaxLength = 200

  private val iterations = 120000
  private val b64 = java.util.Base64.getUrlEncoder.withoutPadding()
  private val b64d = java.util.Base64.getUrlDecoder

  private def pbkdf2(pw: String, salt: Array[Byte], iter: Int): Array[Byte] = {
    val spec = new javax.crypto.spec.PBEKeySpec(pw.toCharArray, salt, iter, 256)
    javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded
  }

  /** 保存する形: "pbkdf2$回数$ソルト$ハッシュ" */
  def hash(pw: String): IO[String] = IO.blocking {
    val salt = new Array[Byte](16)
    new java.security.SecureRandom().nextBytes(salt)
    s"pbkdf2$$$iterations$$${b64.encodeToString(salt)}$$${b64.encodeToString(pbkdf2(pw, salt, iterations))}"
  }

  def verify(pw: String, stored: String): IO[Boolean] = IO.blocking {
    stored.split('$') match {
      case Array("pbkdf2", it, salt, hash) =>
        java.security.MessageDigest.isEqual(pbkdf2(pw, b64d.decode(salt), it.toInt), b64d.decode(hash))
      case _ => false
    }
  }

  def cookieName(token: String): String = s"skiwi_guest_${token.take(10)}"

  /** 解錠の Cookie の有効期間 */
  val UnlockSeconds = 86400L

  /** 解錠の Cookie の値は「期限（エポック秒）.ハッシュ」。期限を過ぎるか、パスワードを変えると無効になる。 */
  def unlockValue(token: String, hash: String, exp: Long): String =
    s"$exp." + b64.encodeToString(Crypto.sha256(s"$token:$hash:$exp"))

  /** パスワードがない、または解錠済みの Cookie を持っているか */
  def unlocked(req: Request[IO], s: PageShare): Boolean =
    s.passwordHash.forall(h =>
      req.cookies.exists(c =>
        c.name == cookieName(s.token) &&
          (c.content.split('.') match {
            case Array(e, _) => e.toLongOption.exists(exp =>
                exp > Instant.now().getEpochSecond && Crypto.constantTimeEquals(c.content, unlockValue(s.token, h, exp))
              )
            case _ => false
          })
      )
    )
}

/**
 * 公開リンクのパスワードの総当たり対策（回数は全ノードで共有する）。
 *  - 接続元（TRUSTED_PROXIES を見て決める. IPv6 は /64 ごと）ごとに、10分間に10回まで
 *  - リンク全体で10分間に100回を超えたら、1時間はだれも解錠できない（接続元を変えながら試す相手を止める）
 * 接続元の上限を超えた試行はリンク全体の回数に数えない。
 */
final class ShareUnlockLimit(attempts: SharedCounter, trustedProxies: List[Cidr[IpAddress]]) {
  private val PerClient = 10
  private val PerLink = 100
  private val Window = 10.minutes
  private val LockFor = 1.hour

  /** 1回数えて、試してよければ true */
  def allow(req: Request[IO], token: String): IO[Boolean] = {
    val client = sbirds.http.RateLimit.clientKey(req, trustedProxies).getOrElse("-")
    val lock = s"share-unlock-lock:$token"
    attempts.count(lock).flatMap {
      case n if n > 0 => IO.pure(false)
      case _ =>
        attempts.hit(s"share-unlock:$token|$client", Window).flatMap {
          case n if n > PerClient => IO.pure(false)
          case _ =>
            attempts.hit(s"share-unlock:$token", Window).flatMap {
              case n if n > PerLink => attempts.hit(lock, LockFor).as(false)
              case _ => IO.pure(true)
            }
        }
    }
  }
}
