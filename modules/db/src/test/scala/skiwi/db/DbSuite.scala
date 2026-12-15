package skiwi.db

import cats.effect.IO

/** DB を使うテストの共通部分（sbirds.testkit.DbSuite の上に、skiwi のテストで使うものを足す）。TEST_DATABASE_URL がなければテストを飛ばす。 */
abstract class DbSuite extends sbirds.testkit.DbSuite("skiwi") {

  /** DB を使うテストの本体（DB がなければ飛ばす）。 */
  protected def run(body: => IO[Unit]): IO[Unit] =
    if dbCfg.isEmpty then IO(assume(false, "TEST_DATABASE_URL が未設定")) else body

  // for内のタプルパターン用（Scala 3 は withFilter を要求する）
  extension [A](io: IO[A]) {
    protected def withFilter(p: A => Boolean): IO[A] = io
  }
}

object DbSuite {

  /** テストで秘密の値の暗号化に使う鍵（APP_SECRET は 32 文字以上） */
  val box: sbirds.auth.SecretBox = Secrets.box("skiwi-test-secret-0123456789abcdef", Nil)
}
