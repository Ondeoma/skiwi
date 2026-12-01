package skiwi.collab

import sbirds.db.*
import cats.effect.*
import skiwi.core.Rendezvous

import java.util.UUID
import skiwi.core.ErrorCode

/** ノードの生存管理（sbirds-lib の Cluster）と、ページの担当の決定. */
final class ClusterManager(val cfg: ClusterConfig, store: ClusterStore) {

  private val core =
    new Cluster(
      cfg,
      store,
      ErrorCode.ClusterHeartbeatFailed,
      ErrorCode.ClusterLeaveFailed,
      ErrorCode.ClusterRefreshFailed
    )

  def self: String = core.self

  def aliveNodes: IO[List[ClusterNode]] = core.aliveNodes

  /** ページの担当ノード。生存ノードが分からない間（起動直後・DB障害時）は None（＝自ノードで処理）。 */
  def ownerOf(pageId: UUID): IO[Option[ClusterNode]] =
    core.aliveNodes.map(ns => Rendezvous.pick(pageId.toString, ns)(_.id))

  /** ハートビートを打ち、生存ノード集合が変わったら onChange を呼ぶ（起動直後の最初の読み込みでは呼ばない）。 */
  def loop(onChange: IO[Unit]): IO[Nothing] =
    core.loop((old, now) => IO.whenA(old.nonEmpty && old.map(_.id) != now.map(_.id))(onChange))

  /** 停止時に登録を消し、他ノードがすぐに担当を引き継げるようにする。 */
  def leave: IO[Unit] = core.leave

  /** 起動時: 生存ノード一覧だけを読む（自分の登録は loop で行う）。 */
  def refresh: IO[Unit] = core.refresh

  /** 生存確認用の HTTP クライアント（使い回す） */
  private lazy val http = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(2)).build()

  /** 担当ノードが応答するか（/healthz）。担当でないページの接続を閉じる前に確認する。 */
  def reachable(node: ClusterNode): IO[Boolean] =
    IO.blocking {
      val r = java.net.http.HttpRequest.newBuilder(java.net.URI.create(node.url.stripSuffix("/") + "/healthz"))
        .timeout(java.time.Duration.ofSeconds(2)).GET().build()
      http.send(r, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode() == 200
    }.handleError(_ => false)
}
