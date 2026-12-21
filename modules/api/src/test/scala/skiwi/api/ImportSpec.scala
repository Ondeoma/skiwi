package skiwi.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import sbirds.auth.Crypto
import skiwi.db.*
import fs2.Stream
import org.http4s.headers.`Content-Type`
import org.http4s.multipart.{Multiparts, Part}
import sbirds.storage.MemoryBlobStore
import sbirds.auth.{IdpDirectory, OidcConfig}
import org.http4s.dsl.io.*

import java.time.Instant
import java.util.UUID

/** 外からの取り込み（/api/workspaces/{id}/import/…）: 上書き、親子、本文の参照の解決、コメント、人、日時、権限. */
class ImportSpec extends DbSuite {

  private val apiCfg = ApiConfig(adminGroups = Set("skiwi-admins"), cookieSecure = false)

  final case class Env(store: Store, app: HttpApp[IO])

  /** sruru の利用者の検索（skiwi にまだいない「平野 太郎」だけがいる） */
  private val sruru = new IdpDirectory(
    org.http4s.client.Client.fromHttpApp(HttpRoutes.of[IO] {
      case req @ GET -> Root / "api" / "directory" / "users" =>
        val q = req.uri.query.params.getOrElse("q", "").toLowerCase
        val all = List(Json.obj(
          "sub" -> "sruru-hirano-sub".asJson,
          "name" -> "平野 太郎".asJson,
          "email" -> "hirano@sruru.example".asJson
        ))
        Ok(Json.obj("users" -> Json.fromValues(all.filter(j =>
          q.nonEmpty && (j.noSpaces.toLowerCase.contains(q) || q == "hirano")
        ))))
    }.orNotFound),
    Some(OidcConfig("https://idp.example.com", "skiwi", "secret", "https://skiwi.example.com/auth/callback"))
  )

  private val res: Resource[IO, Env] = for {
    xa <- xaResource
  } yield {
    val store = new Store(xa)
    val docs = new DocStore(xa)
    val ops = new OpsStore(xa)
    val sess = new SessionAuth(store, ops, apiCfg)
    val audit = new Audit(ops)
    val writer = new ContentWriter(docs, (id, u) => docs.appendUpdate(id, u))
    val routes = new ApiRoutes(store, docs, ops, sess, audit, IO.unit).routes <+>
      new CommentRoutes(store, new CommentStore(xa), ops, sess, audit, new Mentions(store, ops, sess)).routes <+>
      new PageExtraRoutes(store, docs, ops, sess, audit).routes <+>
      new ImportRoutes(
        store,
        new ImportStore(xa),
        writer,
        sess,
        audit,
        attach = Some(new AttachmentRoutes(store, new AttachmentStore(xa), Some(new MemoryBlobStore), sess)),
        directory = sruru
      ).routes <+>
      new OpsRoutes(ops, sess, audit).routes
    Env(store, routes.orNotFound)
  }

  private val fixture = ResourceSuiteLocalFixture("import", res)
  override def munitFixtures = if dbCfg.isDefined then List(fixture) else Nil
  private def env = fixture()

  private def login(name: String, groups: List[String] = Nil, email: Option[String] = None): IO[String] = {
    val cookie = Crypto.randomToken()
    for {
      u <- env.store.upsertUser(s"$name-${UUID.randomUUID()}", email, name)
      _ <- if groups.nonEmpty then env.store.syncGroups(u.id, groups) else IO.unit
      _ <- env.store.createSession(Crypto.sha256(cookie), u.id, Instant.now().plusSeconds(600))
    } yield cookie
  }

  private def call(cookie: String, method: Method, path: String, body: Option[Json] = None): IO[(Status, Json)] = {
    val base = Request[IO](method, Uri.unsafeFromString(path)).addCookie("skiwi_session", cookie)
    env.app.run(body.fold(base)(base.withEntity(_)))
      .flatMap(r => r.bodyText.compile.string.map(s => (r.status, parse(s).getOrElse(Json.Null))))
  }

  private def newWorkspace(cookie: String): IO[UUID] =
    call(cookie, Method.POST, "/api/workspaces", Some(Json.obj("name" -> "取り込み先".asJson)))
      .map(_._2.hcursor.get[UUID]("id").toOption.get)

  private def put(cookie: String, ws: UUID, page: Json): IO[(Status, Json)] =
    call(cookie, Method.PUT, s"/api/workspaces/$ws/import/pages", Some(page))

  /** 本文のブロックの種類（入れ子も） */
  private def types(j: Json): List[String] =
    j.hcursor.get[String]("type").toOption.toList ++
      j.hcursor.downField("content").focus.flatMap(_.asArray).toList.flatten.flatMap(types)

  private def content(cookie: String, pageId: UUID): IO[Json] =
    call(cookie, Method.GET, s"/api/pages/$pageId/content").map(_._2.hcursor.downField("content").focus.get)

  test("管理者でなければ使えない") {
    run {
      for {
        user <- login("一般 太郎")
        ws <- newWorkspace(user)
        (st, _) <- put(user, ws, Json.obj("ref" -> "1".asJson, "title" -> "x".asJson))
        _ = assertEquals(st, Status.Forbidden)
      } yield ()
    }
  }

  private def token(cookie: String, scope: String = "write"): IO[String] =
    call(cookie, Method.POST, "/api/tokens", Some(Json.obj("name" -> "取り込み".asJson, "scope" -> scope.asJson)))
      .map(_._2.hcursor.get[String]("token").toOption.get)

  private def withToken(tok: String, method: Method, path: String, body: Json): IO[Status] =
    env.app.run(
      Request[IO](method, Uri.unsafeFromString(path))
        .putHeaders(org.http4s.headers.Authorization(Credentials.Token(AuthScheme.Bearer, tok)))
        .withEntity(body)
    ).map(_.status)

  private def uploadWithToken(tok: String, path: String, name: String): IO[(Status, Json)] =
    Multiparts.forSync[IO].flatMap { mps =>
      val part = Part.fileData[IO](
        "file",
        name,
        Entity.stream(Stream.emits("秘密の鍵".getBytes("UTF-8")).covary[IO]),
        `Content-Type`(MediaType.text.plain)
      )
      mps.multipart(Vector(part)).flatMap { mp =>
        env.app.run(
          Request[IO](Method.POST, Uri.unsafeFromString(path)).withEntity(mp).putHeaders(mp.headers)
            .putHeaders(org.http4s.headers.Authorization(Credentials.Token(AuthScheme.Bearer, tok)))
        ).flatMap(r => r.bodyText.compile.string.map(s => (r.status, parse(s).getOrElse(Json.Null))))
      }
    }

  test("添付: 閲覧制限で自分が見られないページにも、取り込みの口なら管理者のトークンで上げられる") {
    run {
      for {
        admin <- login("取り込み 添付管理者", List("skiwi-admins"))
        user <- login("取り込み 添付一般")
        mail = s"${UUID.randomUUID().toString.take(8)}@example.com"
        _ <- login("鍵の 持ち主", email = Some(mail))
        ws <- newWorkspace(admin)
        _ <- call(
          admin,
          Method.PUT,
          s"/api/workspaces/$ws/acl",
          Some(Json.obj("defaultRole" -> "edit".asJson, "entries" -> Json.arr()))
        )
        at <- token(admin)
        ut <- token(user)
        (_, r) <- put(
          admin,
          ws,
          Json.obj("ref" -> "key".asJson, "title" -> "鍵".asJson, "restrict" -> Json.obj("view" -> List(mail).asJson))
        )
        pageId = r.hcursor.get[UUID]("pageId").toOption.get
        // 今までの口では、見られないページには上げられない
        (st0, _) <- uploadWithToken(at, s"/api/pages/$pageId/attachments", "a.txt")
        _ = assertEquals(st0, Status.NotFound)
        (st, a) <- uploadWithToken(at, s"/api/workspaces/$ws/import/pages/key/attachments", "id_rsa.txt")
        _ = assertEquals(st, Status.Created, a.noSpaces)
        _ = assertEquals(a.hcursor.get[String]("filename").toOption, Some("id_rsa.txt"))
        _ = assert(a.hcursor.get[String]("sha256").toOption.exists(_.length == 64), a.noSpaces)
        (ng, _) <- uploadWithToken(ut, s"/api/workspaces/$ws/import/pages/key/attachments", "b.txt")
        _ = assertEquals(ng, Status.Forbidden)
        (nf, _) <- uploadWithToken(at, s"/api/workspaces/$ws/import/pages/none/attachments", "c.txt")
        _ = assertEquals(nf, Status.NotFound)
        (_, got) <- call(admin, Method.GET, s"/api/workspaces/$ws/import/pages/key")
        _ = assertEquals(got.hcursor.downField("attachments").focus.flatMap(_.asArray).map(_.size), Some(1))
      } yield ()
    }
  }

  test("人: sruru にだけいる人を見つけて登録する・名前だけの人を本物の利用者にまとめる") {
    run {
      for {
        admin <- login("取り込み 人の管理者", List("skiwi-admins"))
        mail = s"${UUID.randomUUID().toString.take(8)}@example.com"
        _ <- login("本物の 花子", email = Some(mail))
        ws <- newWorkspace(admin)
        name = s"退職 花子 ${UUID.randomUUID().toString.take(4)}"
        (st, r) <- put(
          admin,
          ws,
          Json.obj(
            "ref" -> "people".asJson,
            "title" -> "人".asJson,
            "createPeople" -> true.asJson,
            "comments" -> Json.arr(
              Json.obj("ref" -> "h1".asJson, "body" -> "sruru の人".asJson, "author" -> "hirano".asJson),
              Json.obj("ref" -> "h2".asJson, "body" -> "名前だけの人".asJson, "author" -> name.asJson)
            )
          )
        )
        _ = assertEquals(st, Status.Ok, r.noSpaces)
        pageId = r.hcursor.get[UUID]("pageId").toOption.get
        authors = (cs: Json) =>
          cs.asArray.get.map(c =>
            c.hcursor.get[String]("body").toOption.get -> c.hcursor.get[String]("authorName").toOption.get
          ).toMap
        (_, cs) <- call(admin, Method.GET, s"/api/pages/$pageId/comments")
        _ = assertEquals(authors(cs)("sruru の人"), "平野 太郎")
        _ = assertEquals(authors(cs)("名前だけの人"), name)
        (_, people) <- call(admin, Method.GET, "/api/import/people")
        _ = assert(people.noSpaces.contains(name), people.noSpaces)
        (st, m) <- call(
          admin,
          Method.POST,
          "/api/import/people/merge",
          Some(Json.obj("from" -> name.asJson, "to" -> mail.asJson))
        )
        _ = assertEquals(st, Status.Ok, m.noSpaces)
        _ = assertEquals(m.hcursor.get[String]("toName").toOption, Some("本物の 花子"))
        (_, cs2) <- call(admin, Method.GET, s"/api/pages/$pageId/comments")
        _ = assertEquals(authors(cs2)("名前だけの人"), "本物の 花子")
        // まとめ先が名前だけの人・見つからない人なら断る
        (ng, _) <- call(
          admin,
          Method.POST,
          "/api/import/people/merge",
          Some(Json.obj("from" -> name.asJson, "to" -> "いない 人".asJson))
        )
        _ = assertEquals(ng, Status.NotFound)
      } yield ()
    }
  }

  test("API トークン: 持ち主が管理者なら使える・管理者でなければ 403") {
    run {
      for {
        admin <- login("取り込み トークン管理者", List("skiwi-admins"))
        user <- login("取り込み トークン一般")
        ws <- newWorkspace(admin)
        _ <- call(
          admin,
          Method.PUT,
          s"/api/workspaces/$ws/acl",
          Some(Json.obj("defaultRole" -> "edit".asJson, "entries" -> Json.arr()))
        )
        at <- token(admin)
        ut <- token(user)
        page = Json.obj("ref" -> "tok".asJson, "title" -> "トークンで".asJson)
        ok <- withToken(at, Method.PUT, s"/api/workspaces/$ws/import/pages", page)
        _ = assertEquals(ok, Status.Ok)
        ng <- withToken(ut, Method.PUT, s"/api/workspaces/$ws/import/pages", page)
        _ = assertEquals(ng, Status.Forbidden)
      } yield ()
    }
  }

  test("作る・上書きする・親子・リンクの解決し直し・日時") {
    run {
      for {
        admin <- login("取り込み 管理者", List("skiwi-admins"))
        ws <- newWorkspace(admin)
        // 親がまだなければ断る
        (st, _) <- put(admin, ws, Json.obj("ref" -> "c1".asJson, "title" -> "子".asJson, "parentRef" -> "p1".asJson))
        _ = assertEquals(st, Status.Conflict)
        (st, p) <- put(
          admin,
          ws,
          Json.obj(
            "ref" -> "p1".asJson,
            "title" -> "親".asJson,
            "markdown" ->
              "[[toc]]\n\n# 見出し\n\n子は [こちら](page:c1)\n\n:::info 注意\n本文\n:::\n\n:::details 開く\n中身\n:::".asJson,
            "createdAt" -> "2020-01-02T03:04:05Z".asJson,
            "updatedAt" -> "2021-01-02T03:04:05Z".asJson,
            "labels" -> List("移行", "#confluence").asJson
          )
        )
        _ = assertEquals(st, Status.Ok)
        parentId = p.hcursor.get[UUID]("pageId").toOption.get
        _ = assertEquals(p.hcursor.get[Boolean]("created").toOption, Some(true))
        _ = assertEquals(p.hcursor.get[List[String]]("unresolved").toOption, Some(List("page:c1")))
        (_, c) <- put(admin, ws, Json.obj("ref" -> "c1".asJson, "title" -> "子".asJson, "parentRef" -> "p1".asJson))
        childId = c.hcursor.get[UUID]("pageId").toOption.get
        (_, page) <- call(admin, Method.GET, s"/api/pages/$childId")
        _ = assertEquals(page.hcursor.get[UUID]("parentId").toOption, Some(parentId))
        // 解決し直すと、子へのリンクになる
        (st, rl) <- call(admin, Method.POST, s"/api/workspaces/$ws/import/relink")
        _ = assertEquals(st, Status.Ok)
        _ = assertEquals(rl.hcursor.get[Int]("pages").toOption, Some(1))
        doc <- content(admin, parentId)
        _ = assert(doc.noSpaces.contains(s"/w/$ws/p/$childId"), doc.noSpaces)
        _ = assert(
          Set("toc", "panel", "details", "detailsSummary", "detailsContent").subsetOf(types(doc).toSet),
          types(doc)
        )
        (_, pp) <- call(admin, Method.GET, s"/api/pages/$parentId")
        _ = assertEquals(pp.hcursor.get[Instant]("updatedAt").toOption, Some(Instant.parse("2021-01-02T03:04:05Z")))
        (_, ls) <- call(admin, Method.GET, s"/api/pages/$parentId/labels")
        _ = assertEquals(ls.hcursor.get[List[String]]("labels").toOption.map(_.toSet), Some(Set("移行", "confluence")))
        // 同じ ref なら作り直さない
        (_, again) <- put(admin, ws, Json.obj("ref" -> "p1".asJson, "title" -> "親（直した）".asJson))
        _ = assertEquals(again.hcursor.get[UUID]("pageId").toOption, Some(parentId))
        _ = assertEquals(again.hcursor.get[Boolean]("created").toOption, Some(false))
        (_, got) <- call(admin, Method.GET, s"/api/workspaces/$ws/import/pages/p1")
        _ = assertEquals(got.hcursor.get[UUID]("pageId").toOption, Some(parentId))
        _ = assertEquals(got.hcursor.get[List[String]]("unresolved").toOption, Some(Nil))
      } yield ()
    }
  }

  test("コメント・人（メール・作る・見つからない）・取り込み直しで増えない") {
    run {
      for {
        admin <- login("取り込み 管理者2", List("skiwi-admins"))
        mail = s"${UUID.randomUUID().toString.take(8)}@example.com"
        _ <- login("元の 作者", email = Some(mail))
        ws <- newWorkspace(admin)
        comments = Json.arr(
          Json.obj(
            "ref" -> "k1".asJson,
            "body" -> "最初".asJson,
            "quote" -> "選んだ文字".asJson,
            "author" -> mail.asJson,
            "at" -> "2020-05-01T00:00:00Z".asJson
          ),
          Json.obj("ref" -> "k2".asJson, "body" -> "返信".asJson, "author" -> "退職 次郎".asJson, "replyTo" -> "k1".asJson),
          Json.obj("ref" -> "k3".asJson, "body" -> "名無し".asJson, "author" -> "いない 三郎".asJson)
        )
        page = Json.obj(
          "ref" -> "p".asJson,
          "title" -> "コメントつき".asJson,
          "author" -> mail.asJson,
          "comments" -> comments
        )
        (st, r) <- put(
          admin,
          ws,
          page.deepMerge(Json.obj("comments" -> Json.arr(comments.asArray.get.take(2)*), "createPeople" -> true.asJson))
        )
        _ = assertEquals(st, Status.Ok, r.noSpaces)
        _ = assertEquals(r.hcursor.get[Int]("comments").toOption, Some(2))
        pageId = r.hcursor.get[UUID]("pageId").toOption.get
        (st, r2) <- put(admin, ws, page)
        _ = assertEquals(r2.hcursor.get[Int]("comments").toOption, Some(1))
        _ = assert(r2.hcursor.get[List[String]]("warnings").toOption.get.exists(_.contains("いない 三郎")))
        (_, cs) <- call(admin, Method.GET, s"/api/pages/$pageId/comments")
        list = cs.asArray.get
        _ = assertEquals(list.size, 3)
        first = list.find(_.hcursor.get[String]("body").toOption.contains("最初")).get
        reply = list.find(_.hcursor.get[String]("body").toOption.contains("返信")).get
        _ = assertEquals(first.hcursor.get[String]("authorName").toOption, Some("元の 作者"))
        _ = assertEquals(first.hcursor.get[String]("quote").toOption, Some("選んだ文字"))
        _ = assertEquals(first.hcursor.get[Instant]("createdAt").toOption, Some(Instant.parse("2020-05-01T00:00:00Z")))
        _ = assertEquals(reply.hcursor.get[UUID]("threadId").toOption, first.hcursor.get[UUID]("id").toOption)
        _ = assertEquals(reply.hcursor.get[String]("authorName").toOption, Some("退職 次郎"))
        _ = assert(list.exists(_.hcursor.get[String]("body").toOption.exists(_.startsWith("（元の投稿者: いない 三郎）"))))
      } yield ()
    }
  }

  test("閲覧の制限: 指定した人だけが見られる") {
    run {
      for {
        admin <- login("取り込み 管理者3", List("skiwi-admins"))
        mail = s"${UUID.randomUUID().toString.take(8)}@example.com"
        allowed <- login("見られる 人", email = Some(mail))
        other <- login("見られない 人")
        ws <- newWorkspace(admin)
        _ <- call(
          admin,
          Method.PUT,
          s"/api/workspaces/$ws/acl",
          Some(Json.obj("defaultRole" -> "view".asJson, "entries" -> Json.arr()))
        )
        (_, r) <- put(
          admin,
          ws,
          Json.obj(
            "ref" -> "secret".asJson,
            "title" -> "秘密".asJson,
            "restrict" -> Json.obj("view" -> List(mail).asJson)
          )
        )
        pageId = r.hcursor.get[UUID]("pageId").toOption.get
        (a, _) <- call(allowed, Method.GET, s"/api/pages/$pageId")
        (o, _) <- call(other, Method.GET, s"/api/pages/$pageId")
        _ = assertEquals(a, Status.Ok)
        _ = assertEquals(o, Status.NotFound)
      } yield ()
    }
  }
}

/** 取り込みの本文の書き方（DB なし）. */
class ImportMarkdownSpec extends munit.FunSuite {

  private val ws = UUID.randomUUID()
  private val page = UUID.randomUUID()
  private val att = ImportAttachmentRow(UUID.randomUUID(), "図 1.png", "image/png", 10, "x")
  private val refs = ImportMarkdown.Refs(ws, Map("100" -> page), List(att))

  private def json(md: String) = {
    val r = ImportMarkdown.convert(md, refs)
    (Json.fromValues(r.blocks).noSpaces, r.unresolved)
  }

  test("ページ・添付の参照（URL エンコードも）と、解決できないもの") {
    val (j, un) = json("[a](page:100) [b](page:200#x) ![図](attachment:%E5%9B%B3%201.png) ![x](attachment:none.png)")
    assert(j.contains(s"/w/$ws/p/$page"), j)
    assert(j.contains(s"/api/attachments/${att.id}"), j)
    assertEquals(un.toSet, Set("page:200", "attachment:none.png"))
    assertEquals(ImportMarkdown.pageRefs("[a](page:100)\n```\n[b](page:9)\n```"), List("100"))
  }

  test("パネル・開閉の入れ子、コードの中の ::: はそのまま、目次・ファイル") {
    val md =
      ":::warning 気をつけて\n:::details 中\n```\n:::\n```\n:::\n:::\n\n[[toc 2]]\n\n[[file:図 1.png]]\n\n:::panel green 🌱\nx\n:::"
    val (j, un) = json(md)
    assert(j.contains("\"type\":\"panel\""), j)
    assert(j.contains("\"color\":\"orange\""), j)
    assert(j.contains("\"type\":\"details\""), j)
    assert(j.contains("\"type\":\"codeBlock\""), j)
    assert(j.contains("\"maxLevel\":2"), j)
    assert(j.contains("\"type\":\"fileBlock\""), j)
    assert(j.contains("\"color\":\"green\"") && j.contains("🌱"), j)
    assertEquals(un, Nil)
  }

  test("子ページの一覧: [[children]] は直下だけ、数字は階層（3 まで）") {
    val (j1, _) = json("[[children]]")
    assert(j1.contains("\"type\":\"childPages\"") && j1.contains("\"depth\":1"), j1)
    val (j2, _) = json("[[children 5]]")
    assert(j2.contains("\"depth\":3"), j2)
  }

  test("閉じ忘れは最後までを中身にする・空のパネルにも段落を入れる") {
    val (j, _) = json(":::info\n\n")
    assert(j.contains("\"type\":\"panel\"") && j.contains("\"type\":\"paragraph\""), j)
  }
  test("グラフ: 中の表に名前を付けて指す・設定・[[table:]] の表を指す・直前の表") {
    val md = """:::chart pie 売上
values: 2, 3
legend: none
colors: #112233, bad, #abc

| 店 | 4月 | 5月 |
|---|---|---|
| 本店 | 1 | 2 |
:::

[[table:t1]]
| a | b |
|---|---|
| x | 1 |

:::chart bar 別の表
table: t1
orientation: horizontal
stacked: true
:::

:::chart line
:::"""
    val r = ImportMarkdown.convert(md, refs)
    val bs = r.blocks
    val types = bs.flatMap(_.hcursor.get[String]("type").toOption)
    assertEquals(types, Vector("table", "chart", "table", "chart", "chart"))
    val a1 = bs(1).hcursor.downField("attrs")
    val id = bs(0).hcursor.downField("attrs").get[String]("blockId").toOption
    assert(id.exists(_.startsWith("chart-")), bs(0).noSpaces)
    assertEquals(a1.get[String]("source").toOption, id)
    assertEquals(a1.get[String]("valueColumns").toOption, Some("1,2"))
    assertEquals(a1.get[String]("legend").toOption, Some("none"))
    assertEquals(a1.get[String]("colors").toOption, Some("#112233,#abc"))
    assertEquals(bs(2).hcursor.downField("attrs").get[String]("blockId").toOption, Some("t1"))
    val a2 = bs(3).hcursor.downField("attrs")
    assertEquals(a2.get[String]("source").toOption, Some("t1"))
    assertEquals(a2.get[String]("type").toOption, Some("bar"))
    assertEquals(a2.get[String]("orientation").toOption, Some("horizontal"))
    assertEquals(a2.get[Boolean]("stacked").toOption, Some(true))
    assertEquals(bs(4).hcursor.downField("attrs").get[String]("type").toOption, Some("line"))
    assert(bs(4).hcursor.downField("attrs").downField("source").focus.forall(_.isNull))
  }
}
