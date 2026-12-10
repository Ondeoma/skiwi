package skiwi.api

import io.circe.{Decoder, Encoder, Json}

import java.time.Instant
import java.util.UUID

// 公開リンク（ShareRoutes の設定・GuestRoutes のゲスト向け）の DTO

/** mode: live（編集中の内容をそのまま公開）| pinned（公開した時点の内容）。pendingChanges: 公開版に未反映の変更がある（pinned のときのみ） */
final case class PublicShareDto(token: String,
                                includeChildren: Boolean,
                                createdAt: Instant,
                                createdBy: Option[String],
                                expiresAt: Option[Instant],
                                hasPassword: Boolean,
                                expired: Boolean,
                                hideHeader: Boolean = false,
                                sidebar: String = "auto",
                                mode: String = "live",
                                publishedAt: Option[Instant] = None,
                                publishedBy: Option[String] = None,
                                pendingChanges: Option[Boolean] = None,
                                startsAt: Option[Instant] = None,
                                notStarted: Boolean = false,
                                slug: Option[String] = None,
                                indexable: Boolean = false,
                                description: Option[String] = None,
                                showReleases: Boolean = false) derives Encoder.AsObject
final case class InheritedShareDto(pageId: UUID,
                                   title: String,
                                   token: String,
                                   slug: Option[String] = None,
                                   mode: String = "live") derives Encoder.AsObject

/** available=false はサーバー設定で公開機能が無効。pageSlug: このページのURL名 */
final case class ShareInfoDto(available: Boolean,
                              share: Option[PublicShareDto],
                              inherited: Option[InheritedShareDto],
                              pageSlug: Option[String] = None) derives Encoder.AsObject

final case class UnlockReq(password: String) derives Decoder
final case class PageSlugDto(slug: Option[String]) derives Encoder.AsObject, Decoder
final case class AdminShareDto(pageId: UUID,
                               title: String,
                               icon: Option[String],
                               workspaceId: UUID,
                               workspaceName: String,
                               share: PublicShareDto) derives Encoder.AsObject

final case class GuestPageDto(id: UUID,
                              parentId: Option[UUID],
                              position: String,
                              title: String,
                              icon: Option[String],
                              updatedAt: Instant,
                              slug: Option[String] = None) derives Encoder.AsObject

/** sidebar: auto（2ページ以上なら表示）| show | hide。key: URLに使う名前（URL名があればそれ、なければトークン） */
final case class GuestShareDto(rootId: UUID,
                               pages: List[GuestPageDto],
                               hideHeader: Boolean = false,
                               sidebar: String = "auto",
                               key: String = "",
                               releases: Boolean = false) derives Encoder.AsObject

/** 公開の履歴（編集者向け）。note: 変更点のメモ */
final case class ReleaseDto(id: UUID,
                            publishedAt: Instant,
                            publishedBy: Option[String],
                            note: Option[String],
                            pageCount: Int) derives Encoder.AsObject
final case class ReleasePageDto(pageId: UUID,
                                parentId: Option[UUID],
                                title: String,
                                icon: Option[String],
                                content: Json,
                                text: String) derives Encoder.AsObject
final case class ReleaseContentDto(release: ReleaseDto, pages: List[ReleasePageDto]) derives Encoder.AsObject
final case class ReleaseNoteReq(note: Option[String]) derives Decoder

/** ゲスト向けの更新履歴 */
final case class GuestReleaseDto(publishedAt: Instant, note: String) derives Encoder.AsObject

/**
 * top / bottom: 本文の上下に入れるHTML（上は外側から、下は内側から）。
 * fullWidth: 全幅で表示するページか（公開版を固定していても、今のページの設定に従う）
 */
final case class GuestContentDto(page: GuestPageDto,
                                 content: Json,
                                 styles: List[String] = Nil,
                                 top: List[String] = Nil,
                                 bottom: List[String] = Nil,
                                 fullWidth: Boolean = false) derives Encoder.AsObject
final case class GuestSearchHitDto(page: GuestPageDto, snippet: Option[String], titleHit: Boolean)
  derives Encoder.AsObject

/** 公開ページのHTMLに埋め込む情報（タイトル・OGP・検索エンジン） */
final case class GuestHead(title: String,
                           description: Option[String],
                           image: Option[String],
                           url: String,
                           indexable: Boolean)
final case class NotStartedDto(error: String, startsAt: Instant) derives Encoder.AsObject
