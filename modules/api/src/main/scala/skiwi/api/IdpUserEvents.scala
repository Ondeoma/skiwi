package skiwi.api

import cats.effect.*
import io.circe.Json
import sbirds.auth.UserEventHandler
import skiwi.db.Store

/**
 * IdP（sruru）で使えなくなった・戻った・値が変わった利用者の処理（`/auth/user-events` の知らせと、1 日 1 回の照らし合わせから呼ばれる）.
 * 止める: 印（idp_revoked_at）を付け、画面のセッションを消す. API トークン（OAuth で発行したもの・MCP も）は消さず、使うたびに印を見て断る.
 * 同時編集の WebSocket は、accessChanged（全ノードに知らせて確かめ直す）で切る.
 * 戻す: 印だけを外す（SCIM・管理者が付けた disabled は変えない）. 何度呼ばれても同じ結果になる. 知らない sub は何もしない.
 * 値が変わった: ログインのときと同じく、名前・メールアドレス・アイコンの URL とグループの所属（groups のクレーム）を合わせる.
 * グループの所属が変わったら、権限が変わるので accessChanged を呼ぶ. 知らない sub（まだログインしていない人）は何もしない.
 * groupsClaim: ID トークンのグループのクレームの名前. scimManagesGroups: SCIM を正とするときは groups で所属を変えない.
 */
final class IdpUserEvents(store: Store,
                          accessChanged: IO[Unit] = IO.unit,
                          groupsClaim: String = "groups",
                          scimManagesGroups: Boolean = false)
  extends UserEventHandler {

  def revoked(sub: String, reason: String): IO[Unit] = store.idpRevoke(sub, reason) *> accessChanged

  def restored(sub: String): IO[Unit] = store.idpRestore(sub)

  override def updated(sub: String, claims: Json): IO[Unit] = {
    val c = claims.hcursor
    val email = c.get[String]("email").toOption
    // 名前の決め方はログイン（sbirds-lib の IdToken）と同じ. どれもなければ今の名前のまま
    val name = c.get[String]("name").toOption.filter(_.nonEmpty)
      .orElse(c.get[String]("preferred_username").toOption)
      .orElse(email)
    // groups のクレームがない知らせ（groups を渡さない設定）では、所属を変えない
    val groups = if scimManagesGroups then None else c.downField(groupsClaim).as[List[String]].toOption
    store.updateFromIdp(sub, email, name, c.get[String]("picture").toOption).flatMap {
      case None => IO.unit
      case Some(id) =>
        groups.fold(IO.unit)(gs => store.syncGroups(id, gs).flatMap(changed => IO.whenA(changed)(accessChanged)))
    }
  }
}
