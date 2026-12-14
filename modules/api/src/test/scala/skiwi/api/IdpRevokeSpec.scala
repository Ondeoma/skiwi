package skiwi.api

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.headers.Authorization
import org.http4s.implicits.*
import sbirds.auth.{Crypto, IdpDirectory, OidcClient, OidcConfig, UserEvent}
import sbirds.http.{UserEventRoutes, UserReconciler}
import skiwi.db.*

import java.time.Instant
import java.util.UUID

/** IdP（sruru）で使えなくなった利用者を止める・戻す（IdpUserEvents・/auth/user-events・照らし合わせ）。TEST_DATABASE_URL がある場合のみ実行。 */
class IdpRevokeSpec extends DbSuite {

  private val apiCfg = ApiConfig(adminGroups = Set("skiwi-admins"), cookieSecure = false)
  private val oidcCfg = OidcConfig("http://idp.invalid", "skiwi", "secret", "http://localhost:8080/auth/callback")

  final case class Env(store: Store,
                       ops: OpsStore,
                       scim: ScimStore,
                       sess: SessionAuth,
                       app: HttpApp[IO],
                       changed: Ref[IO, Int],
                       events: IdpUserEvents)

  private val res: Resource[IO, Env] = cfg match {
    case None => Resource.eval(IO.raiseError[Env](new IllegalStateException("TEST_DATABASE_URL not set")))
    case Some(c) =>
      for {
        _ <- Resource.eval(Database.migrate(c))
        xa <- Database.transactor(c)
        changed <- Resource.eval(Ref.of[IO, Int](0))
      } yield {
        val store = new Store(xa)
        val ops = new OpsStore(xa)
        val sess = new SessionAuth(store, ops, apiCfg)
        val audit = new Audit(ops)
        val app =
          (new ApiRoutes(store, new DocStore(xa), ops, sess, audit).routes <+>
            new OpsRoutes(ops, sess, audit).routes).orNotFound
        Env(store, ops, new ScimStore(xa), sess, app, changed, new IdpUserEvents(store, changed.update(_ + 1)))
      }
  }

  private val fixture = ResourceSuiteLocalFixture("env", res)
  override def munitFixtures = if cfg.isDefined then List(fixture) else Nil
  private def env = fixture()

  private final case class Who(sub: String, id: UUID, cookie: String, token: String)

  /** ログインした人（セッションと write の API トークン）。 */
  private def login(name: String): IO[Who] = {
    val cookie = Crypto.randomToken()
    for {
      u <- env.store.upsertUser(s"$name-${UUID.randomUUID()}", None, name)
      _ <- env.store.createSession(Crypto.sha256(cookie), u.id, Instant.now().plusSeconds(600))
      t <- status(
        Request[IO](Method.POST, uri"/api/tokens").addCookie("skiwi_session", cookie)
          .withEntity(Json.obj("name" -> "t".asJson, "scope" -> "write".asJson)),
        body = true
      )
    } yield Who(u.sub, u.id, cookie, t._2.hcursor.get[String]("token").toOption.get)
  }

  private def status(req: Request[IO], body: Boolean = false): IO[(Status, Json)] =
    env.app.run(req).flatMap(r =>
      if body then r.as[Json].map(r.status -> _) else IO.pure(r.status -> Json.Null)
    )

  private def me(cookie: String) =
    status(Request[IO](Method.GET, uri"/api/me").addCookie("skiwi_session", cookie)).map(_._1)
  private def meToken(token: String) =
    status(Request[IO](Method.GET, uri"/api/me").putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token))))
      .map(_._1)

  private def form(token: String) =
    Request[IO](Method.POST, uri"/auth/user-events").withEntity(UrlForm("user_update_token" -> token))

  test("revoked でセッションが消え、トークンも断る。restored でトークンが戻り、SCIM・管理者の disabled は残る") {
    run {
      for {
        w <- login("止める")
        before <- env.changed.get
        _ <- env.events.revoked(w.sub, "disabled")
        _ <- env.changed.get.map(n => assertEquals(n, before + 1, "同時編集の接続を確かめ直す"))
        _ <- me(w.cookie).map(assertEquals(_, Status.Unauthorized))
        _ <- meToken(w.token).map(assertEquals(_, Status.Unauthorized))
        _ <- env.sess.sessionFor(w.id).map(s => assertEquals(s, None, "通知・自動化・受信の Webhook の持ち主にもしない"))
        _ <- env.store.isActive(w.id).map(a => assert(!a))
        // 何度呼ばれても同じ
        _ <- env.events.revoked(w.sub, "deleted")
        _ <- env.events.restored(w.sub) *> env.events.restored(w.sub)
        _ <- meToken(w.token).map(assertEquals(_, Status.Ok, "戻すとトークンはそのまま使える"))
        _ <- me(w.cookie).map(assertEquals(_, Status.Unauthorized, "消したセッションは戻らない"))
        // SCIM で無効にした人は、IdP で戻しても無効のまま
        _ <- env.scim.deleteUser(w.id)
        _ <- env.events.revoked(w.sub, "disabled") *> env.events.restored(w.sub)
        _ <- meToken(w.token).map(assertEquals(_, Status.Unauthorized))
        // 知らない sub は何もしない
        _ <- env.events.revoked("unknown-sub", "deleted") *> env.events.restored("unknown-sub")
      } yield ()
    }
  }

  test("IdP で止めた人は、共有の相手の候補・共有の知らせの宛先に出ない（戻すと出る）") {
    import skiwi.core.{Principal, PrincipalType}
    def shown(w: Who, name: String, in: Boolean) =
      for {
        found <- env.ops.searchDirectory(name)
        to <- env.ops.expandToUsers(List(Principal(PrincipalType.User, w.id)))
      } yield {
        assertEquals(found.exists(_.id == w.id), in, "共有の相手の候補")
        assertEquals(to.contains(w.id), in, "共有の知らせの宛先")
      }
    run {
      val name = s"候補${UUID.randomUUID().toString.take(8)}"
      for {
        w <- login(name)
        _ <- shown(w, name, true)
        _ <- env.events.revoked(w.sub, "disabled")
        _ <- shown(w, name, false)
        _ <- env.events.restored(w.sub)
        _ <- shown(w, name, true)
      } yield ()
    }
  }

  test("ログイン（upsertUser）で IdP で止めた印が外れる") {
    run {
      for {
        w <- login("戻る")
        _ <- env.events.revoked(w.sub, "access_removed")
        _ <- meToken(w.token).map(assertEquals(_, Status.Unauthorized))
        _ <- env.store.upsertUser(w.sub, None, "戻る")
        _ <- meToken(w.token).map(assertEquals(_, Status.Ok))
      } yield ()
    }
  }

  test("/auth/user-events: 偽の JWT は 401、本文が無ければ 400、確かめた知らせで止める・戻す") {
    run {
      for {
        oidc <- OidcClient.create(oidcCfg, Client.fromHttpApp(HttpApp.notFound[IO]))
        real = UserEventRoutes(oidc, env.events).orNotFound
        _ <- real.run(form("abc.def.ghi")).map(r => assertEquals(r.status, Status.Unauthorized))
        _ <- real.run(Request[IO](Method.POST, uri"/auth/user-events").withEntity(UrlForm()))
          .map(r => assertEquals(r.status, Status.BadRequest))
        w <- login("知らせ")
        stub = (ev: UserEvent) => UserEventRoutes.of(_ => IO.pure(Right(ev)), env.events).orNotFound
        _ <- stub(UserEvent.Revoked(w.sub, "consent_revoked")).run(form("x")).map(r =>
          assertEquals(r.status, Status.NoContent)
        )
        _ <- meToken(w.token).map(assertEquals(_, Status.Unauthorized))
        _ <-
          stub(UserEvent.Updated(w.sub, Json.obj())).run(form("x")).map(r => assertEquals(r.status, Status.NoContent))
        _ <- meToken(w.token).map(assertEquals(_, Status.Ok))
      } yield ()
    }
  }

  test("1 日 1 回の照らし合わせ: revoked の人を止め、active で戻す") {
    run {
      def directory(answer: String => Json) = new IdpDirectory(
        Client.fromHttpApp(HttpRoutes.of[IO] {
          case req @ POST -> Root / "api" / "directory" / "status" =>
            req.as[Json].flatMap(j =>
              Ok(Json.obj("users" -> Json.fromValues(j.hcursor.get[List[String]]("subs").getOrElse(Nil).map(answer))))
            )
        }.orNotFound),
        Some(oidcCfg)
      )
      for {
        w <- login("照合")
        _ <- env.store.oidcSubs.map(s => assert(s.contains(w.sub)))
        revoke = directory(s => Json.obj("sub" -> s.asJson, "status" -> "revoked".asJson, "reason" -> "deleted".asJson))
        r <- new UserReconciler(revoke, IO.pure(List(w.sub)), env.events).runOnce
        _ = assertEquals(r.revoked, 1)
        _ <- meToken(w.token).map(assertEquals(_, Status.Unauthorized))
        active = directory(s => Json.obj("sub" -> s.asJson, "status" -> "active".asJson))
        _ <- new UserReconciler(active, IO.pure(List(w.sub)), env.events).runOnce
        _ <- meToken(w.token).map(assertEquals(_, Status.Ok))
      } yield ()
    }
  }

  test("updated: 知っている人の名前・メールアドレス・グループを合わせ、所属が変わったら確かめ直す（知らない sub は作らない）") {
    import skiwi.core.{Principal, PrincipalType}
    val parent = s"親-${UUID.randomUUID()}"
    val child = s"子-${UUID.randomUUID()}"
    def claims(groups: Option[List[String]]) =
      Json.obj("name" -> "新しい名前".asJson, "email" -> "new@example.com".asJson).deepMerge(
        groups.fold(Json.obj())(gs => Json.obj("groups" -> gs.asJson))
      )
    def groups(id: UUID) = env.store.userWithGroups(id).map(_.toList.flatMap(_._2))
    run {
      for {
        w <- login("所属の変更")
        _ <- env.store.syncGroups(w.id, List(child))
        before <- env.changed.get
        // 子グループを親の下に付けた: sruru は親グループも含めて知らせる
        _ <- env.events.updated(w.sub, claims(Some(List(child, parent))))
        gid <- groups(w.id).map(_.find(_.name == parent).map(_.id))
        to <- env.ops.expandToUsers(gid.toList.map(Principal(PrincipalType.Group, _)))
        after <- env.changed.get
        names <- env.store.userNames(List(w.id))
        // 同じ所属なら確かめ直さない. groups のない知らせでは所属を変えない
        _ <- env.events.updated(w.sub, claims(Some(List(parent, child))))
        _ <- env.events.updated(w.sub, claims(None))
        again <- env.changed.get
        gs <- groups(w.id).map(_.map(_.name).toSet)
        // 知らない sub は作らない
        _ <- env.events.updated(s"unknown-${UUID.randomUUID()}", claims(Some(List(parent))))
        to2 <- env.ops.expandToUsers(gid.toList.map(Principal(PrincipalType.Group, _)))
      } yield {
        assert(gid.isDefined)
        assertEquals(to, Set(w.id), "親グループに共有したときの宛先に入る")
        assertEquals(after, before + 1)
        assertEquals(names.get(w.id), Some("新しい名前"))
        assertEquals(again, after)
        assertEquals(gs, Set(parent, child))
        assertEquals(to2, Set(w.id))
      }
    }
  }
}
