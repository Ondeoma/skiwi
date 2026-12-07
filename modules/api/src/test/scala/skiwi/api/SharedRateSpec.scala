package skiwi.api

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import skiwi.db.DbSuite

import java.util.UUID

/** フォーム・受信の Webhook の回数の制限を、全ノードで共有して数える（表 rate_counter）。TEST_DATABASE_URL が必要。 */
class SharedRateSpec extends DbSuite {

  private val res: Resource[IO, doobie.Transactor[IO]] = cfg match {
    case None => Resource.eval(IO.raiseError(new IllegalStateException("TEST_DATABASE_URL not set")))
    case Some(c) => Resource.eval(Database.migrate(c)) *> Database.transactor(c)
  }

  private val fixture = ResourceSuiteLocalFixture("shared-rate", res)
  override def munitFixtures = if cfg.isDefined then List(fixture) else Nil

  test("2 つのノード（別々の SharedCounter）で数えた回数を合わせて上限を決め、purge は窓の過ぎた行だけを消す") {
    run {
      val (node1, node2) = (new SharedCounter(fixture()), new SharedCounter(fixture()))
      val key = s"form:${UUID.randomUUID()}"
      for {
        a <- List(node1, node2, node1).traverse(perMinute(_, key, 3))
        b <- perMinute(node2, key, 3)
        _ = assertEquals(a :+ b, List(true, true, true, false))
        _ <- node1.purge
        _ <- node2.count(key).map(n => assertEquals(n, 4))
      } yield ()
    }
  }
}
