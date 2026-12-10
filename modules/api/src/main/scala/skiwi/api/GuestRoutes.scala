package skiwi.api

import skiwi.shared.Titles

import cats.effect.*
import cats.syntax.all.*
import cats.effect.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.`Content-Type`
import org.typelevel.ci.CIString
import skiwi.core.*
import skiwi.db.{AttachmentStore, DocStore, PageShare, ShareStore, SharedPage, Store}

import java.time.Instant
import java.util.UUID

/**
 * ゲスト（未ログイン）向けの読み取り専用の公開（設定は ShareRoutes）。
 *  - 閲覧: /api/public/{トークンまたはURL名}/…（認証なし。公開範囲外は存在を隠して404）
 *  - 公開ページのHTML（/s/…）には、OGP・検索エンジン向けの情報を埋め込む（headFor・renderHead）
 *  - robots.txt・sitemap.xml
 */
final class GuestRoutes(store: Store,
                        shares: ShareStore,
                        docs: DocStore,
                        attachments: AttachmentStore,
                        files: AttachmentRoutes,
                        protected val sessions: SessionAuth,
                        unlockLimit: ShareUnlockLimit,
                        enabled: Boolean,
                        publicUrl: String) extends RouteSupport {
  import SharePassword.*

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ POST -> Root / "api" / "public" / key / "unlock" => postPublicUnlock(req, key)
    case req @ GET -> Root / "api" / "public" / key => getPublic(req, key)
    case req @ GET -> Root / "api" / "public" / key / "releases" => getPublicReleases(req, key)
    case req @ GET -> Root / "api" / "public" / key / "pages" / pageKey => getPublicPage(req, key, pageKey)
    case req @ GET -> Root / "api" / "public" / key / "search" => getPublicSearch(req, key)
    case req @ GET -> Root / "api" / "public" / key / "attachments" / UUIDVar(aid) => getPublicAttachment(req, aid, key)
    case GET -> Root / "robots.txt" => getRobotsTxt()
    case GET -> Root / "sitemap.xml" => getSitemapXml()
  }

  private val base = publicUrl.stripSuffix("/")

  private def postPublicUnlock(req: Request[IO], key: String): IO[Response[IO]] =
    withShare(req, key, checkPassword = false) { v =>
      body[UnlockReq](req) { b =>
        val s = v.share
        s.passwordHash match {
          case None => NoContent()
          case Some(h) =>
            unlockLimit.allow(req, s.token).flatMap {
              case false => err(ErrorCode.ShareTooManyAttempts)
              case true =>
                verify(b.password, h).flatMap {
                  case false => err(ErrorCode.SharePasswordWrong)
                  case true =>
                    NoContent().map(_.addCookie(ResponseCookie(
                      cookieName(s.token),
                      unlockValue(s.token, h, Instant.now().getEpochSecond + UnlockSeconds),
                      maxAge = Some(UnlockSeconds),
                      path = Some(s"/api/public/$key"),
                      httpOnly = true,
                      secure = sessions.cookieSecure,
                      sameSite = Some(SameSite.Lax)
                    )))
                }
            }
        }
      }
    }

  private def getPublic(req: Request[IO], key: String): IO[Response[IO]] =
    withShare(req, key)(v =>
      Ok(GuestShareDto(
        v.share.pageId,
        v.pages.map(v.dto),
        v.share.hideHeader,
        v.share.sidebar,
        v.key,
        v.share.pinned && v.share.showReleases
      ))
    )

  private def getPublicReleases(req: Request[IO], key: String): IO[Response[IO]] =
    withShare(req, key) { v =>
      if !(v.share.pinned && v.share.showReleases) then err(ErrorCode.ItemNotFound)
      else
        shares.releases(v.share.pageId).flatMap(rs =>
          Ok(rs.flatMap(r => r.note.map(n => GuestReleaseDto(r.publishedAt, n))))
        )
    }

  private def getPublicPage(req: Request[IO], key: String, pageKey: String): IO[Response[IO]] =
    withShare(req, key) { v =>
      v.find(pageKey) match {
        case None => err(ErrorCode.ItemNotFound)
        case Some(p) =>
          sbirds.observe.Metrics.count("skiwi.public.views") *>
            (v.content(p.id), store.cssLayers(p.id), store.guestHtmlLayers(p.id), store.isFullWidth(p.id)).parFlatMapN {
              (content, css, html, wide) =>
                Ok(GuestContentDto(
                  v.dto(p),
                  forGuest(key, v.pages.map(_.id).toSet)(content),
                  css.map(_.css),
                  top = html.flatMap(_.top),
                  bottom = html.reverse.flatMap(_.bottom),
                  fullWidth = wide
                ))
            }
      }
    }

  private def getPublicSearch(req: Request[IO], key: String): IO[Response[IO]] =
    withShare(req, key) { v =>
      val q = req.uri.query.params.getOrElse("q", "").take(200)
      v.texts.flatMap { texts =>
        val docs = v.pages.map(p => GuestSearch.Doc(p.id, p.title, texts.getOrElse(p.id, "")))
        val byId = v.pages.map(p => p.id -> p).toMap
        Ok(GuestSearch.search(q, docs).map(h => GuestSearchHitDto(v.dto(byId(h.id)), h.snippet, h.titleHit)))
      }
    }

  private def getPublicAttachment(req: Request[IO], aid: UUID, key: String): IO[Response[IO]] =
    withShare(req, key) { v =>
      attachments.get(aid).flatMap {
        case Some(a) if v.pages.exists(_.id == a.pageId) => files.serve(a, "private, no-store")
        case _ => err(ErrorCode.ItemNotFound)
      }
    }

  private def getRobotsTxt(): IO[Response[IO]] = {
    val body =
      if enabled then s"User-agent: *\nAllow: /s/\nDisallow: /\nSitemap: $base/sitemap.xml\n"
      else "User-agent: *\nDisallow: /\n"
    text(body, MediaType.text.plain)
  }

  private def getSitemapXml(): IO[Response[IO]] =
    (IO.realTime.map(_.toMillis), if enabled then shares.indexable else IO.pure(Nil)).flatMapN {
      (now, xs) =>
        val key = xs.hashCode
        sitemapCache.get.flatMap {
          case Some((at, k, body)) if k == key && now - at < 600000 => IO.pure(body)
          case _ => buildSitemap(xs).flatTap(b => sitemapCache.set(Some((now, key, b))))
        }.flatMap(text(_, MediaType.application.xml))
    }

  /** ゲスト向け応答: 検索エンジンに載せない（APIの応答そのもの）・キャッシュさせない。 */
  private def guestHeaders(r: Response[IO]): Response[IO] =
    r.putHeaders(
      Header.Raw(CIString("X-Robots-Tag"), "noindex, nofollow"),
      Header.Raw(CIString("Cache-Control"), "no-store")
    )

  private val notFound = err(ErrorCode.ItemNotFound).map(guestHeaders)

  /**
   * ゲストに見せる版。pages はゲストに見せるページ（公開版を固定（pinned）しているなら、公開版のタイトルなど。
   * 現在の公開範囲にあるページだけ）。本文も、固定しているなら公開版、そうでなければ現在の内容。
   */
  private final case class GuestView(share: PageShare, pages: List[SharedPage]) {
    def find(key: String): Option[SharedPage] =
      uuidOpt(key).flatMap(id => pages.find(_.id == id))
        .orElse(pages.find(_.slug.contains(key.toLowerCase)))

    /** ゲストに渡すページの情報（起点のページの親は、公開していないページなので出さない） */
    def dto(p: SharedPage): GuestPageDto =
      GuestPageDto(
        p.id,
        if p.id == share.pageId then None else p.parentId,
        p.position,
        p.title,
        p.icon,
        p.updatedAt,
        p.slug
      )

    /** ゲストに見せる本文（JSON）。固定（pinned）なら公開版、そうでなければ最新の本文 */
    private def contents(ids: List[UUID]): IO[Map[UUID, String]] =
      if share.pinned then shares.pubContents(share, ids) else docs.currentContents(ids)
    def content(id: UUID): IO[Json] = contents(List(id)).map(_.get(id).fold(Json.Null)(parseOrNull))
    private def savedTexts: IO[Map[UUID, String]] = {
      val ids = pages.map(_.id)
      if share.pinned then shares.pubPlainTexts(share, ids) else docs.plainTexts(ids)
    }

    /**
     * ゲストに見せる平文（検索用）。保存済みの平文はエディタが作るので、ページへのリンクのタイトル（公開範囲外のページのものを含む）が入る。
     * そこで本文の JSON から作り直す（ページへのリンク・メンションは含めない）。重いので、保存済みの平文が変わらない間は覚えておく
     */
    def texts: IO[Map[UUID, String]] = savedTexts.flatMap { saved =>
      guestTextCache.get.flatMap { cache =>
        val keys = pages.map(p => p.id -> (p.id, saved.getOrElse(p.id, "").hashCode))
        val missing = keys.filterNot((_, k) => cache.contains(k))
        // 覚えていないページの本文は1回の問い合わせでまとめて読む
        contents(missing.map(_._1)).flatMap { cs =>
          val fresh = missing.map((id, k) => k -> guestText(cs.get(id).fold(Json.Null)(parseOrNull)))
          IO.whenA(fresh.nonEmpty)(guestTextCache.update(m => (if m.size > 20000 then Map.empty else m) ++ fresh))
            .as {
              val all = cache ++ fresh
              keys.map((id, k) => id -> all(k)).toMap
            }
        }
      }
    }
    def key: String = share.slug.getOrElse(share.token)
  }

  private val guestTextCache = Ref.unsafe[IO, Map[(UUID, Int), String]](Map.empty)
  private def guestText(content: Json): String = if content.isNull then "" else MarkdownParse.plainText(Vector(content))

  private def view(s: PageShare, live: List[SharedPage]): IO[GuestView] =
    if s.pinned then shares.pubPages(s, live).map(GuestView(s, _))
    else IO.pure(GuestView(s, live))

  /** 公開リンクを確認する。期限切れは 410、公開前は 403、パスワード未入力は 401（ゲスト画面が案内を出す）。 */
  private def withShare(req: Request[IO],
                        key: String,
                        checkPassword: Boolean = true)(f: GuestView => IO[Response[IO]]): IO[Response[IO]] =
    if !enabled || key.length > 100 then notFound
    else
      (shares.resolve(key), IO.realTimeInstant).flatMapN {
        case (None, _) => notFound
        case (Some((s, _)), now) if s.expired(now) => err(ErrorCode.ShareExpired).map(guestHeaders)
        case (Some((s, _)), now) if s.notStarted(now) =>
          Response[IO](Status.Forbidden).withEntity(NotStartedDto(
            "not_started",
            s.startsAt.get
          )).pure[IO].map(guestHeaders)
        case (Some((s, _)), _) if checkPassword && !unlocked(req, s) =>
          err(ErrorCode.SharePasswordRequired).map(guestHeaders)
        case (Some((s, ps)), _) => view(s, ps).flatMap(f).map(guestHeaders)
      }

  /**
   * ゲストに渡す本文を整える。
   *  - 添付ファイルのURLを公開リンク経由のものに置き換える
   *  - 公開範囲外のページへのリンクは、タイトルを伏せる
   *  - メンションの利用者の ID・コメントの印（スレッドのアンカー）は渡さない（表示の名前・本文はそのまま）
   */
  private def forGuest(key: String, visible: Set[UUID])(j: Json): Json = {
    val prefix = "/api/attachments/"
    def attrs(o: Json, linkHidden: Boolean, mention: Boolean): Json = o.mapObject { obj =>
      val replaced = obj.mapValues(v =>
        v.asString match {
          case Some(s) if s.startsWith(prefix) =>
            Json.fromString(s"/api/public/$key/attachments/${s.drop(prefix.length)}")
          case Some(s) if s.contains("\"" + prefix) =>
            // ホワイトボードのスナップショット（JSON文字列）の中の画像
            Json.fromString(s.replace("\"" + prefix, s"\"/api/public/$key/attachments/"))
          case _ => v
        }
      )
      val titled = if linkHidden then replaced.add("title", Json.Null) else replaced
      if mention then titled.add("userId", Json.Null) else titled
    }
    def isComment(m: Json): Boolean = m.hcursor.get[String]("type").toOption.contains("comment")
    def walk(j: Json): Json =
      j.arrayOrObject(
        j,
        arr => Json.fromValues(arr.map(walk)),
        obj => {
          val tpe = obj("type").flatMap(_.asString)
          val hidden = tpe.contains("pageLink") && !obj("attrs").flatMap(_.hcursor.get[String]("pageId").toOption)
            .flatMap(uuidOpt).exists(visible)
          Json.fromJsonObject(obj.toList.foldLeft(obj) { case (acc, (k, v)) =>
            k match {
              case "attrs" if v.isObject => acc.add(k, attrs(v, hidden, tpe.contains("mention")))
              case "marks" => acc.add(k, walk(v.mapArray(_.filterNot(isComment))))
              case "content" => acc.add(k, walk(v))
              case _ => acc
            }
          })
        }
      )
    walk(j)
  }

  // --- 公開ページのHTML（OGP・検索エンジン） ------------------------------------------------

  private def summary(text: String): Option[String] = {
    val t = text.replaceAll("\\s+", " ").trim
    Option.when(t.nonEmpty)(if t.length > 120 then t.take(119) + "…" else t)
  }

  /** /s/{key}/{pageKey} のHTMLに入れる情報。None は公開されていない・パスワード付きなど（内容を出さず、検索エンジンにも載せない）。 */
  def headFor(key: String, pageKey: Option[String]): IO[Option[GuestHead]] =
    if !enabled || key.length > 100 then IO.pure(None)
    else
      (shares.resolve(key), IO.realTimeInstant).flatMapN {
        case (Some((s, live)), now) if !s.expired(now) && !s.notStarted(now) && s.passwordHash.isEmpty =>
          view(s, live).flatMap { v =>
            pageKey.fold(v.pages.headOption)(v.find) match {
              case None => IO.pure(None)
              case Some(p) =>
                v.content(p.id).map { content =>
                  val isRoot = p.id == s.pageId
                  // 説明文は本文の JSON から作る（公開範囲外のページへのリンクのタイトルを出さない）
                  val desc = (if isRoot then s.description else None).orElse(summary(guestText(content)))
                  val img = firstImageSrc(forGuest(v.key, Set.empty)(content))
                    .filter(_.startsWith("/api/public/")).map(base + _)
                  val url = s"$base/s/${v.key}" + (if isRoot then "" else s"/${p.slug.getOrElse(p.id.toString)}")
                  Some(GuestHead(Titles.display(p.title), desc, img, url, s.indexable))
                }
            }
          }
        case _ => IO.pure(None)
      }

  private def attr(s: String) = Html.escape(s)

  /** index.html に埋め込む（タイトル・OGP・検索エンジン向けの指定）。 */
  def renderHead(html: String, h: Option[GuestHead]): String = {
    val tags = h match {
      case None => """<meta name="robots" content="noindex, nofollow">"""
      case Some(x) =>
        List(
          Option.when(!x.indexable)("""<meta name="robots" content="noindex, nofollow">"""),
          x.description.map(d => s"""<meta name="description" content="${attr(d)}">"""),
          Some(s"""<link rel="canonical" href="${attr(x.url)}">"""),
          Some(s"""<meta property="og:type" content="article">"""),
          Some(s"""<meta property="og:title" content="${attr(x.title)}">"""),
          Some(s"""<meta property="og:url" content="${attr(x.url)}">"""),
          x.description.map(d => s"""<meta property="og:description" content="${attr(d)}">"""),
          x.image.map(i => s"""<meta property="og:image" content="${attr(i)}">"""),
          Some(s"""<meta name="twitter:card" content="${
              if x.image.isDefined then "summary_large_image" else "summary"
            }">""")
        ).flatten.mkString("\n    ")
    }
    val title = h.fold("skiwi")(x => s"${attr(x.title)} - skiwi")
    val withTitle =
      html.replaceFirst("<title>[^<]*</title>", java.util.regex.Matcher.quoteReplacement(s"<title>$title</title>"))
    withTitle.replaceFirst("</head>", java.util.regex.Matcher.quoteReplacement(s"    $tags\n  </head>"))
  }

  private def text(body: String, mt: MediaType): IO[Response[IO]] =
    IO.pure(Response[IO](Status.Ok).withEntity(body)(using EntityEncoder.stringEncoder).withContentType(`Content-Type`(
      mt,
      Charset.`UTF-8`
    )))

  /**
   * sitemap.xml は公開リンクごとに公開範囲をたどるので、10分覚えておく（ログインなしで呼べるため）。
   * 載せる公開リンク（設定を含む）が変わったら作り直す。(作った時刻, 公開リンクの一覧のハッシュ, 中身)
   */
  private val sitemapCache = Ref.unsafe[IO, Option[(Long, Int, String)]](None)

  private def buildSitemap(xs: List[PageShare]): IO[String] =
    xs.parTraverseN(4) { s =>
      shares.resolve(s.token).flatMap {
        case None => IO.pure(Nil)
        case Some((sh, live)) =>
          view(sh, live).map { v =>
            v.pages.map { p =>
              val path = if p.id == sh.pageId then "" else s"/${p.slug.getOrElse(p.id.toString)}"
              s"  <url><loc>${Html.escape(s"$base/s/${v.key}$path")}</loc><lastmod>${p.updatedAt}</lastmod></url>"
            }
          }
      }
    }.map { urls =>
      s"""<?xml version="1.0" encoding="UTF-8"?>
         |<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
         |${urls.flatten.mkString("\n")}
         |</urlset>
         |""".stripMargin
    }
}
