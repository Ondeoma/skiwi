package skiwi.api

import cats.effect.*
import sbirds.auth.UserEventHandler
import skiwi.db.Store

/**
 * IdP（sruru）で使えなくなった・戻った利用者の処理（`/auth/user-events` の知らせと、1 日 1 回の照らし合わせから呼ばれる）.
 * 止める: 印（idp_revoked_at）を付け、画面のセッションを消す. API トークン（OAuth で発行したもの・MCP も）は消さず、使うたびに印を見て断る.
 * 同時編集の WebSocket は、accessChanged（全ノードに知らせて確かめ直す）で切る.
 * 戻す: 印だけを外す（SCIM・管理者が付けた disabled は変えない）. 何度呼ばれても同じ結果になる. 知らない sub は何もしない.
 */
final class IdpUserEvents(store: Store, accessChanged: IO[Unit] = IO.unit) extends UserEventHandler {

  def revoked(sub: String, reason: String): IO[Unit] = store.idpRevoke(sub, reason) *> accessChanged

  def restored(sub: String): IO[Unit] = store.idpRestore(sub)
}
