package skiwi.api

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.implicits.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import sbirds.auth.{Crypto, IdpDirectory, OidcConfig}
import skiwi.db.*

import java.time.Instant
import java.util.UUID

/** TEST_DATABASE_URL が設定されている場合のみ実行。IdPを介さず、DBに直接セッションを作ってAPIを叩く。 */
class ApiRoutesSpec extends DbSuite {

  private val apiCfg = ApiConfig(adminGroups = Set("skiwi-admins"), cookieSecure = false)

  private val res: Resource[IO, (Store, HttpApp[IO])] = for {
    xa <- xaResource
  } yield {
    val store = new Store(xa)
    val ops = new OpsStore(xa)
    val sess = new SessionAuth(store, ops, apiCfg)
    val api = new ApiRoutes(store, new DocStore(xa), ops, sess, new Audit(ops), idp = fakeIdp).routes
    (store, (api <+> new AdminSpaceRoutes(store, ops, sess, new Audit(ops)).routes).orNotFound)
  }

  /** sruru の directory の代わり: グループは「sruruだけ-」で始まる q に、その名前のグループを 1 つ返す（利用者はいない） */
  private val fakeIdp = new IdpDirectory(
    Client.fromHttpApp(HttpRoutes.of[IO] {
      case req @ GET -> Root / "api" / "directory" / "groups" =>
        val q = req.params.getOrElse("q", "")
        Ok(Json.obj("groups" -> (if q.startsWith("sruruだけ-") then List(Json.obj("name" -> q.asJson)) else Nil).asJson))
      case GET -> Root / "api" / "directory" / "users" => Ok(Json.obj("users" -> Json.arr()))
    }.orNotFound),
    Some(OidcConfig("https://idp.example", "skiwi", "secret", "https://skiwi.example/auth/callback"))
  )

  private val fixture = ResourceSuiteLocalFixture("api", res)
  override def munitFixtures = if dbCfg.isDefined then List(fixture) else Nil

  private def login(name: String, groups: List[String] = Nil): IO[String] = {
    val (store, _) = fixture()
    val token = Crypto.randomToken()
    for {
      u <- store.upsertUser(s"$name-${UUID.randomUUID()}", None, name)
      _ <- store.syncGroups(u.id, groups)
      _ <- store.createSession(Crypto.sha256(token), u.id, Instant.now().plusSeconds(600))
    } yield token
  }

  private def call(token: Option[String],
                   method: Method,
                   path: String,
                   body: Option[Json] = None): IO[(Status, Json)] = {
    val (_, app) = fixture()
    var req = Request[IO](method, Uri.unsafeFromString(path))
    token.foreach(t => req = req.addCookie("skiwi_session", t))
    body.foreach(b => req = req.withEntity(b))
    app.run(req).flatMap(r =>
      r.bodyText.compile.string.map(s => (r.status, io.circe.parser.parse(s).getOrElse(Json.Null)))
    )
  }

  private def id(j: Json) = UUID.fromString(j.hcursor.get[String]("id").toOption.get)

  test("共有の相手の候補: sruru にだけあるグループ（まだメンバーがログインしていない）も出て、ログインすると同じグループになる") {
    val name = s"sruruだけ-${UUID.randomUUID().toString.take(6)}"
    run(for {
      store <- IO(fixture()._1)
      t <- login("候補を探す人")
      (st, j) <- call(Some(t), Method.GET, s"/api/directory?q=${java.net.URLEncoder.encode(name, "UTF-8")}")
      _ = assertEquals(st, Status.Ok)
      hit = j.asArray.get.find(e => e.hcursor.get[String]("principalType").contains("group"))
      _ = assertEquals(hit.flatMap(_.hcursor.get[String]("name").toOption), Some(name))
      gid = hit.flatMap(_.hcursor.get[String]("id").toOption).get
      // 2 回目も同じ行（重ねて作らない）
      (_, j2) <- call(Some(t), Method.GET, s"/api/directory?q=${java.net.URLEncoder.encode(name, "UTF-8")}")
      _ = assertEquals(j2.asArray.get.flatMap(_.hcursor.get[String]("id").toOption).toList, List(gid))
      // メンバーがログインすると、同じグループに所属が付く
      u <- store.upsertUser(s"member-${UUID.randomUUID()}", None, "メンバー")
      _ <- store.syncGroups(u.id, List(name))
      gs <- store.userWithGroups(u.id).map(_.toList.flatMap(_._2))
    } yield assertEquals(gs.map(_.id.toString), List(gid)))
  }

  test("unauthenticated requests get 401") {
    run(call(None, Method.GET, "/api/me").map((st, _) => assertEquals(st, Status.Unauthorized)))
  }

  test("me returns Japanese name and groups") {
    run {
      for {
        t <- login("山田太郎", List("dev"))
        (st, j) <- call(Some(t), Method.GET, "/api/me")
      } yield {
        assertEquals(st, Status.Ok)
        assertEquals(j.hcursor.get[String]("name"), Right("山田太郎"))
        assertEquals(j.hcursor.get[List[String]]("groups"), Right(List("dev")))
        assertEquals(j.hcursor.get[Boolean]("isAdmin"), Right(false))
      }
    }
  }

  test("admin group makes isAdmin true") {
    run(login("boss", List("skiwi-admins")).flatMap(t => call(Some(t), Method.GET, "/api/me")).map((_, j) =>
      assertEquals(j.hcursor.get[Boolean]("isAdmin"), Right(true))
    ))
  }

  test("管理者も、共有されていないものは通常の API では見えない. 管理画面の API で共有を変えると見えるようになる") {
    def acl(entries: (String, String)*) = Some(Json.obj(
      "defaultRole" -> Json.Null,
      "entries" -> entries.map((id, role) =>
        Json.obj("principalType" -> "user".asJson, "principalId" -> id.asJson, "role" -> role.asJson)
      ).asJson
    ))
    def me(t: String) = call(Some(t), Method.GET, "/api/me").map(_._2.hcursor.get[String]("id").toOption.get)
    run {
      for {
        owner <- login("owner")
        boss <- login("boss", List("skiwi-admins"))
        oid <- me(owner)
        bid <- me(boss)
        (_, w) <- call(Some(owner), Method.POST, "/api/workspaces", Some(Json.obj("name" -> "人事".asJson)))
        ws = id(w)
        (_, p) <- call(Some(owner), Method.POST, s"/api/workspaces/$ws/pages", Some(Json.obj("title" -> "評価".asJson)))
        page = id(p)
        // 通常の API では、あることも分からない
        (_, list) <- call(Some(boss), Method.GET, "/api/workspaces")
        _ = assert(!list.asArray.get.exists(id(_) == ws))
        st <- List(s"/api/pages/$page", s"/api/pages/$page/acl", s"/api/workspaces/$ws/acl")
          .traverse(call(Some(boss), Method.GET, _).map(_._1))
        _ = assertEquals(st.distinct, List(Status.NotFound))
        // 管理の API: 一覧と共有の設定だけ. 管理者でなければ使えない
        adminPath = s"/api/admin/workspaces/$ws/acl"
        (no, _) <- call(Some(owner), Method.GET, "/api/admin/workspaces")
        (no2, _) <- call(Some(owner), Method.PUT, adminPath, acl(oid -> "edit"))
        _ = assertEquals((no, no2), (Status.Forbidden, Status.Forbidden))
        row = (j: Json) => j.asArray.get.find(id(_) == ws).get.hcursor
        (_, all) <- call(Some(boss), Method.GET, "/api/admin/workspaces")
        _ = assertEquals(row(all).get[Boolean]("visible"), Right(false))
        _ = assertEquals((row(all).get[Int]("people"), row(all).get[Int]("editors")), (Right(1), Right(1)))
        // 自分を加えると見える. 外すと、また見えなくなる（所有者の設定は残る）
        (add, _) <- call(Some(boss), Method.PUT, adminPath, acl(oid -> "edit", bid -> "view"))
        (seen, _) <- call(Some(boss), Method.GET, s"/api/pages/$page")
        (_, all2) <- call(Some(boss), Method.GET, "/api/admin/workspaces")
        _ = assertEquals((add, seen, row(all2).get[Boolean]("visible")), (Status.NoContent, Status.Ok, Right(true)))
        _ <- call(Some(boss), Method.PUT, adminPath, acl(oid -> "edit"))
        (gone, _) <- call(Some(boss), Method.GET, s"/api/pages/$page")
        (still, _) <- call(Some(owner), Method.GET, s"/api/pages/$page")
        _ = assertEquals((gone, still), (Status.NotFound, Status.Ok))
        // 個別の設定があるページ
        pageAcl = Some(Json.obj(
          "inherit" -> false.asJson,
          "entries" -> acl(oid -> "edit").get.hcursor.get[Json]("entries").toOption.get
        ))
        _ <- call(Some(owner), Method.PUT, s"/api/pages/$page/acl", pageAcl)
        (_, ps) <- call(Some(boss), Method.GET, s"/api/admin/workspaces/$ws/pages")
        _ = assertEquals(ps.asArray.get.toList.map(id), List(page))
        (pst, pa) <- call(Some(boss), Method.GET, s"/api/admin/pages/$page/acl")
        _ = assertEquals((pst, pa.hcursor.get[Boolean]("inherit")), (Status.Ok, Right(false)))
      } yield ()
    }
  }

  test("workspace favorites are per user and listed first") {
    run {
      def ids(j: Json) = j.asArray.get.toList.map(id)
      def favs(j: Json) = j.asArray.get.toList.filter(_.hcursor.get[Boolean]("favorite").contains(true)).map(id)
      for {
        owner <- login("fav-owner")
        other <- login("fav-other")
        (_, a) <- call(Some(owner), Method.POST, "/api/workspaces", Some(Json.obj("name" -> "あ".asJson)))
        (_, b) <- call(Some(owner), Method.POST, "/api/workspaces", Some(Json.obj("name" -> "ん".asJson)))
        (_, before) <- call(Some(owner), Method.GET, "/api/workspaces")
        _ = assert(ids(before).indexOf(id(a)) < ids(before).indexOf(id(b)), "名前順")
        (st, f) <-
          call(Some(owner), Method.PUT, s"/api/workspaces/${id(b)}/favorite", Some(Json.obj("favorite" -> true.asJson)))
        _ = assertEquals(st, Status.Ok)
        _ = assertEquals(f.hcursor.get[Boolean]("favorite"), Right(true))
        (_, after) <- call(Some(owner), Method.GET, "/api/workspaces")
        _ = assertEquals(ids(after).headOption, Some(id(b))) // お気に入りが先頭
        _ = assertEquals(favs(after), List(id(b)))
        // 他のユーザーには影響しない・見えないワークスペースは登録できない
        (sOther, _) <-
          call(Some(other), Method.PUT, s"/api/workspaces/${id(b)}/favorite", Some(Json.obj("favorite" -> true.asJson)))
        _ = assertEquals(sOther, Status.NotFound)
        (_, otherList) <- call(Some(other), Method.GET, "/api/workspaces")
        _ = assert(!ids(otherList).contains(id(b)))
        // 解除
        _ <- call(
          Some(owner),
          Method.PUT,
          s"/api/workspaces/${id(b)}/favorite",
          Some(Json.obj("favorite" -> false.asJson))
        )
        (_, last) <- call(Some(owner), Method.GET, "/api/workspaces")
      } yield assertEquals(favs(last), Nil)
    }
  }

  test("workspace/page lifecycle with permissions over HTTP") {
    run {
      for {
        owner <- login("owner")
        other <- login("other")
        (s1, ws) <- call(Some(owner), Method.POST, "/api/workspaces", Some(Json.obj("name" -> "社内Wiki".asJson)))
        _ = assertEquals(s1, Status.Created)
        wsId = id(ws)

        // 他人はワークスペース直下にページを作れない（存在を隠して404）
        (sOther, _) <-
          call(Some(other), Method.POST, s"/api/workspaces/$wsId/pages", Some(Json.obj("title" -> "x".asJson)))
        _ = assertEquals(sOther, Status.NotFound)

        (s2, root) <-
          call(Some(owner), Method.POST, s"/api/workspaces/$wsId/pages", Some(Json.obj("title" -> "トップ".asJson)))
        _ = assertEquals(s2, Status.Created)
        rootId = id(root)
        (_, child) <- call(
          Some(owner),
          Method.POST,
          s"/api/workspaces/$wsId/pages",
          Some(Json.obj("title" -> "子".asJson, "parentId" -> rootId.asJson))
        )
        childId = id(child)

        // 共有前: other は見えない
        (s3, _) <- call(Some(other), Method.GET, s"/api/pages/$rootId")
        _ = assertEquals(s3, Status.NotFound)

        // other に view を付与 → GET 可、PATCH は 403
        otherId <- call(Some(other), Method.GET, "/api/me").map((_, j) => id(j))
        acl = Json.obj(
          "inherit" -> true.asJson,
          "entries" -> List(
            Json.obj("principalType" -> "user".asJson, "principalId" -> otherId.asJson, "role" -> "view".asJson)
          ).asJson
        )
        (s4, _) <- call(Some(owner), Method.PUT, s"/api/pages/$rootId/acl", Some(acl))
        _ = assertEquals(s4, Status.NoContent)
        (s5, g) <- call(Some(other), Method.GET, s"/api/pages/$childId")
        _ = assertEquals(s5, Status.Ok)
        _ = assertEquals(g.hcursor.get[String]("role"), Right("view"))
        _ = assertEquals(g.hcursor.get[String]("title"), Right("子"))
        (s6, _) <- call(Some(other), Method.PATCH, s"/api/pages/$childId", Some(Json.obj("title" -> "改ざん".asJson)))
        _ = assertEquals(s6, Status.Forbidden)

        // owner は編集・移動できる。自分の子孫の下への移動は400
        (s7, up) <- call(
          Some(owner),
          Method.PATCH,
          s"/api/pages/$childId",
          Some(Json.obj("title" -> "子(改)".asJson, "icon" -> "📄".asJson))
        )
        _ = assertEquals(s7, Status.Ok)
        _ = assertEquals(up.hcursor.get[String]("icon"), Right("📄"))
        // 項目を省くとアイコンは変わらず、null で外れる
        (_, keep) <- call(Some(owner), Method.PATCH, s"/api/pages/$childId", Some(Json.obj("title" -> "子(改)".asJson)))
        _ = assertEquals(keep.hcursor.get[String]("icon"), Right("📄"))
        (_, cleared) <- call(Some(owner), Method.PATCH, s"/api/pages/$childId", Some(Json.obj("icon" -> Json.Null)))
        _ = assertEquals(cleared.hcursor.get[Option[String]]("icon"), Right(None))
        _ = assertEquals(cleared.hcursor.get[String]("title"), Right("子(改)"))
        (s8, _) <-
          call(Some(owner), Method.POST, s"/api/pages/$rootId/move", Some(Json.obj("parentId" -> childId.asJson)))
        _ = assertEquals(s8, Status.BadRequest)

        // 継承停止しても設定者本人は締め出されない
        (s9, _) <- call(
          Some(owner),
          Method.PUT,
          s"/api/pages/$childId/acl",
          Some(Json.obj("inherit" -> false.asJson, "entries" -> Json.arr()))
        )
        _ = assertEquals(s9, Status.NoContent)
        (s10, _) <- call(Some(owner), Method.GET, s"/api/pages/$childId")
        (s11, _) <- call(Some(other), Method.GET, s"/api/pages/$childId")
        _ = assertEquals(s10, Status.Ok)
        _ = assertEquals(s11, Status.NotFound)

        // ツリー一覧: other には root のみ
        (_, list) <- call(Some(other), Method.GET, s"/api/workspaces/$wsId/pages")
        _ = assertEquals(list.asArray.map(_.size), Some(1))

        // 削除は子孫ごと
        (s12, _) <- call(Some(owner), Method.DELETE, s"/api/pages/$rootId")
        _ = assertEquals(s12, Status.NoContent)
        (s13, _) <- call(Some(owner), Method.GET, s"/api/pages/$childId")
        _ = assertEquals(s13, Status.NotFound)
      } yield ()
    }
  }
}
