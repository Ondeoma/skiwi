package skiwi.web.admin

export skiwi.web.model.PublicShare

import io.circe.*
import io.circe.syntax.*
import skiwi.shared.{AgentDto, CreateAgentReq, CreateTokenReq, CreatedTokenDto, UpdateAgentReq}
import skiwi.web.Api

import java.util.UUID
import scala.concurrent.Future

// 管理者の画面（公開中のページ・外部連携）が使う API

final case class AdminShare(pageId: String,
                            title: String,
                            icon: Option[String] = None,
                            workspaceId: String,
                            workspaceName: String,
                            share: PublicShare) derives Codec.AsObject

/** skiwi が外部サービスのクライアントになる連携の設定（client_secret は返らない. 設定済みかどうかだけ） */
final case class IntegrationSettings(url: String,
                                     clientId: String,
                                     clientSecretSet: Boolean,
                                     projectKeys: List[String] = Nil,
                                     redirectUri: String,
                                     connections: Int = 0) derives Codec.AsObject

/** skea → skiwi: skiwi に登録する skea（OAuth のクライアント）. connections: 連携しているユーザーの数 */
final case class OAuthClientSettings(clientId: String,
                                     clientSecretSet: Boolean,
                                     redirectUri: String,
                                     name: String,
                                     connections: Int = 0) derives Codec.AsObject

/** ワークスペース（visible: 自分にも通常の画面で見えるか） */
final case class AdminWorkspace(id: String,
                                name: String,
                                defaultRole: Option[String],
                                createdBy: Option[String],
                                people: Int,
                                groups: Int,
                                editors: Int,
                                restrictedPages: Int,
                                visible: Boolean) derives Codec.AsObject

/** 個別の共有設定があるページ */
final case class AdminPage(id: String, title: String, icon: Option[String], inherit: Boolean, entries: Int)
  derives Codec.AsObject

object AdminApi {

  /** すべてのワークスペース（共有されていないものも） */
  def workspaces(): Future[List[AdminWorkspace]] = Api.get[List[AdminWorkspace]]("/api/admin/workspaces")

  def restrictedPages(wsId: String): Future[List[AdminPage]] =
    Api.get[List[AdminPage]](s"/api/admin/workspaces/${Api.seg(wsId)}/pages")

  def stopShare(pageId: String): Future[Unit] = Api.delete(s"/api/admin/shares/${Api.seg(pageId)}")

  def shares(): Future[List[AdminShare]] = Api.get[List[AdminShare]]("/api/admin/shares")

  /** key: 公開リンクのトークンまたはURL名 */
  def shareUrl(key: String): String = s"${org.scalajs.dom.window.location.origin}/s/$key"

  def integrationSettings(svc: String): Future[IntegrationSettings] =
    Api.get[IntegrationSettings](s"/api/admin/integrations/${Api.seg(svc)}")

  /** clientSecret: 空なら今の値のまま. projectKeys: skea だけ */
  def saveIntegrationSettings(svc: String,
                              url: String,
                              clientId: String,
                              clientSecret: Option[String],
                              projectKeys: Option[List[String]]): Future[IntegrationSettings] =
    Api.put[IntegrationSettings](
      s"/api/admin/integrations/${Api.seg(svc)}",
      Api.obj(
        "url" -> url.asJson,
        "clientId" -> clientId.asJson,
        "clientSecret" -> clientSecret.asJson,
        "projectKeys" -> projectKeys.asJson
      )
    )

  /** 連携の状態を読み直す（ログイン中の画面で共有している状態. workspace.Integrations） */
  def reloadIntegration(svc: String): Unit = skiwi.web.workspace.Integrations.reload(svc)

  def oauthClient(): Future[OAuthClientSettings] = Api.get[OAuthClientSettings]("/api/admin/integrations/skea/client")

  def saveOauthClient(clientId: String,
                      clientSecret: Option[String],
                      redirectUri: String,
                      name: String): Future[OAuthClientSettings] =
    Api.put[OAuthClientSettings](
      "/api/admin/integrations/skea/client",
      Api.obj(
        "clientId" -> clientId.asJson,
        "clientSecret" -> clientSecret.asJson,
        "redirectUri" -> redirectUri.asJson,
        "name" -> name.asJson
      )
    )

  def removeOauthClient(): Future[Unit] = Api.delete("/api/admin/integrations/skea/client")

  // ---------------------------------------------------------------- エージェント専用アカウント

  def agents(): Future[List[AgentDto]] = Api.get[List[AgentDto]]("/api/admin/agents")

  def createAgent(name: String): Future[AgentDto] = Api.post[AgentDto]("/api/admin/agents", CreateAgentReq(name).asJson)

  def updateAgent(id: UUID, req: UpdateAgentReq): Future[AgentDto] =
    Api.patch[AgentDto](s"/api/admin/agents/${Api.seg(id)}", req.asJson.dropNullValues)

  /** 平文のキーはこの応答でのみ返る */
  def createAgentKey(id: UUID, req: CreateTokenReq): Future[CreatedTokenDto] =
    Api.post[CreatedTokenDto](s"/api/admin/agents/${Api.seg(id)}/keys", req.asJson)

  def revokeAgentKey(id: UUID, keyId: UUID): Future[Unit] =
    Api.delete(s"/api/admin/agents/${Api.seg(id)}/keys/${Api.seg(keyId)}")

}
