package skiwi.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import skiwi.core.*

import java.nio.charset.StandardCharsets.UTF_8
import java.security.{MessageDigest, SecureRandom}
import java.util.{Base64, UUID}
import javax.crypto.Cipher
import javax.crypto.spec.{GCMParameterSpec, SecretKeySpec}

/** 秘密の値の暗号化: 平文・前の形式の値を、起動のときに v2 に移す. 値で引く秘密はハッシュで引ける. TEST_DATABASE_URL が必要. */
class SecretsSpec extends DbSuite {

  private val Secret = "skiwi-test-secret-0123456789abcdef"
  private val box = Secrets.box(Secret, Nil)

  private val xaFixture = ResourceSuiteLocalFixture(
    "xa",
    cfg.fold(Resource.eval(IO.raiseError[Transactor[IO]](new IllegalStateException("TEST_DATABASE_URL not set"))))(c =>
      Resource.eval(Database.migrate(c)) *> Database.transactor(c)
    )
  )
  override def munitFixtures = if cfg.isDefined then List(xaFixture) else Nil
  private def xa = xaFixture()

  /** 前の skiwi 独自の SecretBox の形（接頭辞なし. base64(iv + 暗号文)、鍵は SHA-256("skiwi-secret-box:" + secret)、文脈を AAD）. */
  private def legacy(plain: String, context: String): String = {
    val key = new SecretKeySpec(
      MessageDigest.getInstance("SHA-256").digest(("skiwi-secret-box:" + Secret).getBytes(UTF_8)),
      "AES"
    )
    val iv = new Array[Byte](12)
    new SecureRandom().nextBytes(iv)
    val c = Cipher.getInstance("AES/GCM/NoPadding")
    c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv))
    c.updateAAD(context.getBytes(UTF_8))
    Base64.getEncoder.encodeToString(iv ++ c.doFinal(plain.getBytes(UTF_8)))
  }

  private def q[A: Read](f: Fragment): IO[A] = f.query[A].unique.transact(xa)

  test("平文・前の形式の値を起動のときに v2 に移し、同じ値として使える. 値で引く秘密はハッシュで引ける") {
    run {
      val store = new Store(xa)
      val shares = new ShareStore(xa, box)
      val dbs = new DatabaseStore(xa, box)
      val tag = UUID.randomUUID().toString.take(8)
      val hookUrl = s"https://chat.example.com/hooks/$tag-abcd"
      val shareTok = s"share-$tag-token"
      val formTok = s"form-$tag-token"
      for {
        u <- store.upsertUser(s"sec-$tag", None, "暗号 太郎")
        ws <- store.createWorkspace(s"暗号 $tag", u.id)
        p <- store.createPage(ws.id, None, Placement.Last, "公開", None, u.id).map(_.toOption.get)
        hid <- q[UUID](sql"""insert into webhook (workspace_id, name, url, format, events, secret)
                             values (${ws.id}, 'slack', $hookUrl, 'slack', ${Array(
            "page.created"
          )}, 'whsec') returning id""")
        _ <- sql"insert into page_share (page_id, token) values (${p.id}, $shareTok)".update.run.transact(xa)
        fid <- q[UUID](
          sql"""insert into db_form (database_page_id, token, title) values (${p.id}, $formTok, 'フォーム') returning id"""
        )
        _ <- sql"""insert into integration_connection (service, user_id, token_enc)
                   values ('skea', ${u.id}, ${legacy("skea_tok", s"skea.token:${u.id}")})
                   on conflict (service, user_id) do update set token_enc = excluded.token_enc""".update.run.transact(
          xa
        )
        _ <- sql"""insert into integration_setting (key, value) values ('skea.client_secret', ${legacy(
            "cs",
            "skea.client_secret"
          )})
                   on conflict (key) do update set value = excluded.value""".update.run.transact(xa)
        // 移す前も引ける（平文の列）
        before <- shares.resolve(shareTok)
        _ = assertEquals(before.map(_._1.token), Some(shareTok))
        _ <- Secrets.migrate(xa, new JobLock(xa, "secrets-spec"), box)
        hook <- q[(Option[String], Option[String], Option[String], Option[String])](
          sql"select url, url_enc, secret, secret_enc from webhook where id = $hid"
        )
        share <- q[(Option[String], Option[String], Option[String])](
          sql"select token, token_hash, token_enc from page_share where page_id = ${p.id}"
        )
        form <- q[(Option[String], Option[String], Option[String])](
          sql"select token, token_hash, token_enc from db_form where id = $fid"
        )
        conn <-
          q[String](sql"select token_enc from integration_connection where service = 'skea' and user_id = ${u.id}")
        setting <- q[String](sql"select value from integration_setting where key = 'skea.client_secret'")
        h <- new WebhookStore(xa, box).get(hid).map(_.get)
        after <- shares.resolve(shareTok)
        byToken <- dbs.formByToken(formTok)
        _ <- sql"delete from integration_setting where key = 'skea.client_secret'".update.run.transact(xa)
      } yield {
        // 平文の列は空になり、暗号文は v2
        assertEquals((hook._1, hook._3), (None, None))
        assertEquals((share._1, form._1), (None, None))
        List(hook._2.get, hook._4.get, share._3.get, form._3.get, conn, setting).foreach(v =>
          assert(v.startsWith(box.currentPrefix), v)
        )
        assertEquals((h.url, h.secret), (hookUrl, "whsec"))
        assertEquals(share._2, Some(sbirds.auth.SecretBox.hash(shareTok)))
        assertEquals(form._2, Some(sbirds.auth.SecretBox.hash(formTok)))
        assertEquals(after.map(_._1.token), Some(shareTok))
        assertEquals(byToken.map(f => (f.id, f.token)), Some((fid, formTok)))
        assertEquals(box.decrypt(conn, Secrets.integrationToken("skea", u.id)), Some("skea_tok"))
        assertEquals(box.decrypt(setting, Secrets.clientSecret("skea")), Some("cs"))
        // 別の行・列の文脈では開けない
        assertEquals(box.decrypt(hook._4.get, Secrets.webhookUrl(hid)), None)
        assertEquals(box.decrypt(hook._4.get, Secrets.webhookSecret(UUID.randomUUID())), None)
      }
    }
  }

  test("新しく作る公開リンク・フォーム・Webhook は、平文を持たない") {
    run {
      val store = new Store(xa)
      val tag = UUID.randomUUID().toString.take(8)
      for {
        u <- store.upsertUser(s"sec2-$tag", None, "暗号 花子")
        ws <- store.createWorkspace(s"暗号2 $tag", u.id)
        p <- store.createPage(ws.id, None, Placement.Last, "公開", None, u.id).map(_.toOption.get)
        s <- new ShareStore(xa, box).upsert(p.id, s"tok-$tag", u.id, ShareUpdate()).map(_.toOption.get)
        f <- new DatabaseStore(xa, box).createForm(p.id, s"ftok-$tag", "フォーム", None, "[]", false, None, u.id)
        h <- new WebhookStore(
          xa,
          box
        ).create(ws.id, "g", "https://example.com/hook", "generic", List("page.created"), "sec", u.id)
        share <-
          q[(Option[String], Option[String])](sql"select token, token_enc from page_share where page_id = ${p.id}")
        form <- q[(Option[String], Option[String])](sql"select token, token_enc from db_form where id = ${f.id}")
        hook <- q[(Option[String], Option[String], Option[String])](
          sql"select url, url_enc, secret from webhook where id = ${h.id}"
        )
      } yield {
        assertEquals((s.token, f.token, h.secret), (s"tok-$tag", s"ftok-$tag", "sec"))
        assertEquals((share._1, form._1), (None, None))
        assert(share._2.exists(_.startsWith("v2:")) && form._2.exists(_.startsWith("v2:")))
        // generic の URL は鍵ではないので平文のまま. 署名の秘密は暗号文だけ
        assertEquals(hook, (Some("https://example.com/hook"), None, None))
      }
    }
  }
}
