package skiwi.api

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import skiwi.db.DbSuite

import java.util.UUID

/** フォーム・受信の Webhook の回数の制限を、全ノードで共有して数える（表 rate_counter）。TEST_DATABASE_URL が必要。 */
class SharedRateSpec extends DbSuite {

  test("2 つのノード（別々の SharedCounter）で数えた回数を合わせて上限を決め、purge は窓の過ぎた行だけを消す") {
    run {
      val (node1, node2) = (new SharedCounter(xaFixture()), new SharedCounter(xaFixture()))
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
