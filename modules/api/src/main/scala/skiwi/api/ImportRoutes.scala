package skiwi.api

import cats.data.EitherT
import cats.effect.*
import cats.syntax.all.*
import io.circe.{Decoder, Encoder, Json}
import io.circe.derivation.{Configuration, ConfiguredDecoder}
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import sbirds.auth.{IdpDirectory, IdpUser}
import sbirds.shared.AppError
import skiwi.core.*
import skiwi.db.*

import java.time.Instant
import java.util.UUID
import scala.collection.mutable

private given Configuration = Configuration.default.withDefaults

/**
 * 取り込むコメント. ref は元のコメントの ID（取り込み済みなら足さない）. replyTo は返信先のコメントの ref.
 * author は人（メール・ユーザー名・名前、または「名前 <メール>」）. at は投稿日時.
 * quote はインラインコメントの元の選択範囲の文字（本文には印を付けず、コメントに引用として残す）.
 */
final case class ImportCommentReq(ref: String,
                                  body: String,
                                  author: Option[String] = None,
                                  at: Option[Instant] = None,
                                  replyTo: Option[String] = None,
                                  quote: Option[String] = None,
                                  resolved: Boolean = false)
object ImportCommentReq {
  given Decoder[ImportCommentReq] = ConfiguredDecoder.derived[ImportCommentReq]
}

/** 閲覧・編集できる人とグループ（メール・ユーザー名・名前・グループ名）. どちらも空なら、制限を外す（上の権限を引き継ぐ）. */
final case class ImportRestrictReq(view: List[String] = Nil, edit: List[String] = Nil)
object ImportRestrictReq {
  given Decoder[ImportRestrictReq] = ConfiguredDecoder.derived[ImportRestrictReq]
}

/**
 * 取り込むページ（1 ページずつ. 同じ ref なら上書きする）. 省いた項目は変えない（新しく作るときは既定のまま）.
 *  - ref: 元のページの ID. parentRef: 親のページの ref（親を先に取り込む. 省けばワークスペースの直下）.
 *    新しく作るページは親の末尾に足すので、元の並び順に取り込めば同じ順に並ぶ.
 *  - markdown: 本文（ImportMarkdown の書き方）. 本文の参照は、取り込み済みのページ・このページの添付で解決する.
 *  - author・editor: 作成者・最後の更新者. createdAt・updatedAt: 作成日時・更新日時.
 *  - createPeople: 見つからない人を、ログインできない利用者として作る（false なら呼び出した人にして、警告を返す）.
 *  - restrict: 閲覧の制限. labels: ラベル（置き換える）. comments: コメント（まだないものだけ足す）.
 */
final case class ImportPageReq(ref: String,
                               title: String,
                               parentRef: Option[String] = None,
                               icon: Option[String] = None,
                               markdown: Option[String] = None,
                               labels: Option[List[String]] = None,
                               author: Option[String] = None,
                               editor: Option[String] = None,
                               createdAt: Option[Instant] = None,
                               updatedAt: Option[Instant] = None,
                               comments: List[ImportCommentReq] = Nil,
                               restrict: Option[ImportRestrictReq] = None,
                               createPeople: Boolean = false)
object ImportPageReq {
  given Decoder[ImportPageReq] = ConfiguredDecoder.derived[ImportPageReq]
}

/** created: 新しく作った、comments: 足したコメントの数、unresolved: 本文の中で解決できなかった参照. */
final case class ImportPageResultDto(pageId: UUID,
                                     created: Boolean,
                                     comments: Int,
                                     unresolved: List[String],
                                     warnings: List[String]) derives Encoder.AsObject

final case class ImportAttachmentDto(id: UUID,
                                     url: String,
                                     filename: String,
                                     contentType: String,
                                     size: Long,
                                     sha256: String)
  derives Encoder.AsObject

/** 取り込んだページと、その添付（同じファイルを上げ直さないために見る）. */
final case class ImportedPageDto(pageId: UUID, unresolved: List[String], attachments: List[ImportAttachmentDto])
  derives Encoder.AsObject

final case class ImportPersonDto(id: UUID, name: String, email: Option[String]) derives Encoder.AsObject
final case class ImportMergeReq(from: String, to: String) derives Decoder
final case class ImportMergeDto(fromId: UUID, fromName: String, toId: UUID, toName: String, rows: Int)
  derives Encoder.AsObject

/** pages: 本文を書き直したページの数、unresolved: まだ解決できない参照（ref → 参照）. */
final case class ImportRelinkDto(pages: Int, unresolved: Map[String, List[String]]) derives Encoder.AsObject

/**
 * 外（Confluence など）からの取り込み. スクリプトから 1 ページずつ呼ぶ（管理者の API トークンで）.
 *  1. PUT  /api/workspaces/{id}/import/pages: ページを作る・上書きする（ImportPageReq）
 *  2. GET  /api/workspaces/{id}/import/pages/{ref}: 取り込んだページと添付（同じファイルを上げ直さないために見る）
 *  3. POST /api/workspaces/{id}/import/pages/{ref}/attachments: 添付を上げる（multipart のパート名 file. ページの閲覧制限によらない）
 *  4. POST /api/workspaces/{id}/import/relink: あとから取り込んだページ・添付への参照を解決して、本文を書き直す
 * 本文に添付を埋め込むなら、ページを作る → 添付を上げる → 本文を入れる（もう一度 PUT）の順にする.
 * 元の作成者・日時を残すため、管理者だけが使える. 通知・Webhook・自動化ルールは動かさない.
 */
final class ImportRoutes(protected val store: Store,
                         imports: ImportStore,
                         writer: ContentWriter,
                         protected val sessions: SessionAuth,
                         audit: Audit,
                         accessChanged: AccessChanged = IO.unit,
                         attach: Option[AttachmentRoutes] = None,
                         directory: IdpDirectory = IdpDirectory.none) extends PageRouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ PUT -> Root / "api" / "workspaces" / UUIDVar(ws) / "import" / "pages" => putImportPage(req, ws)
    case req @ GET -> Root / "api" / "workspaces" / UUIDVar(ws) / "import" / "pages" / ref =>
      getImportPage(req, ws, ref)
    case req @ POST -> Root / "api" / "workspaces" / UUIDVar(ws) / "import" / "pages" / ref / "attachments" =>
      postImportAttachment(req, ws, ref)
    case req @ POST -> Root / "api" / "workspaces" / UUIDVar(ws) / "import" / "relink" => postImportRelink(req, ws)
    case req @ GET -> Root / "api" / "import" / "people" => getImportPeople(req)
    case req @ POST -> Root / "api" / "import" / "people" / "merge" => postImportPeopleMerge(req)
  }

  private val MaxMarkdown = 2 * 1024 * 1024
  private val MaxBlocks = 20000
  private val MaxComment = 10000

  /**
   * 管理者で、ワークスペースを編集できるときだけ. スクリプトから呼ぶので、管理者の書き込みできる API トークンでも使える
   * （トークンのセッションは管理者の権限を持たないので、持ち主が管理者かを見る. ワークスペースの権限は持ち主のものを見る）.
   */
  private def withImport(req: Request[IO], ws: UUID)(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    importAdmin(req)(s => checkWs(s, ws, Role.Edit)((_, _) => f(s)))

  private def importAdmin(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    authed(req)(s => if s.isAdmin || sessions.holderIsAdmin(s) then f(s) else err(ErrorCode.AdminOnly))

  private def getImportPage(req: Request[IO], ws: UUID, ref: String): IO[Response[IO]] =
    withImport(req, ws) { _ =>
      imports.page(ws, ref).flatMap {
        case None => err(ErrorCode.ImportPageNotFound)
        case Some(p) =>
          imports.attachments(p.pageId).flatMap(as =>
            Ok(ImportedPageDto(
              p.pageId,
              p.unresolved,
              as.map(a =>
                ImportAttachmentDto(a.id, s"/api/attachments/${a.id}", a.filename, a.contentType, a.size, a.sha256)
              )
            ))
          )
      }
    }

  /**
   * 取り込んだページに添付を上げる. 管理者の取り込みなので、ページの閲覧制限（取り込みの restrict）によらず上げられる
   * （制限を付ける前に上げると、制限のかかるファイルが一時的に見えてしまうため）.
   */
  private def postImportAttachment(req: Request[IO], ws: UUID, ref: String): IO[Response[IO]] =
    withImport(req, ws) { s =>
      imports.page(ws, ref).flatMap {
        case None => err(ErrorCode.ImportPageNotFound)
        case Some(p) =>
          store.getPage(p.pageId).flatMap {
            case Some(page) if page.workspaceId == ws =>
              attach.fold(err(ErrorCode.AttachmentStorageNotConfigured))(_.upload(req, s, page))
            case _ => err(ErrorCode.ImportPageNotFound)
          }
      }
    }

  // ---------------------------------------------------------------- 人

  private val NameMail = """^(.*?)\s*<([^<>\s]+@[^<>\s]+)>\s*$""".r

  /**
   * 人を探す（「名前 <メール>」ならメールで、なければ名前で）. 順に:
   *  1. skiwi の利用者（メール・ユーザー名・名前）
   *  2. sruru の利用者（skiwi にまだログインしたことのない人も. 見つかれば skiwi に先に登録する）
   *  3. 前の取り込みで作った、名前だけの人
   *  4. create なら、名前だけの人を作る（ログインできない利用者）
   */
  private def person(raw: Option[String], create: Boolean, warnings: mutable.Buffer[String]): IO[Option[UUID]] =
    raw.map(_.trim).filter(_.nonEmpty) match {
      case None => IO.pure(None)
      case Some(r) =>
        val (name, email) = split(r)
        val key = email.orElse(name).getOrElse(r)
        realPerson(r)
          .flatMap(_.fold(imports.findImportPerson(key))(found => IO.pure(Some(found))))
          .flatMap {
            case found @ Some(_) => IO.pure(found)
            case None if create =>
              imports.importPerson(key, name.orElse(email.map(_.takeWhile(_ != '@'))).getOrElse(r).take(200), email)
                .map(Some(_))
            case None => IO(warnings += s"人が見つかりません: $r").as(None)
          }
    }

  /** 「名前 <メール>」・メール・名前に分ける. */
  private def split(r: String): (Option[String], Option[String]) = r match {
    case NameMail(n, m) => (Option(n).map(_.trim).filter(_.nonEmpty), Some(m))
    case m if m.contains('@') => (None, Some(m))
    case n => (Some(n), None)
  }

  /** 本物の利用者（skiwi の利用者、なければ sruru の利用者）. 取り込みで作った名前だけの人は含めない. */
  private def realPerson(r: String): IO[Option[UUID]] = {
    val (name, email) = split(r.trim)
    val keys = (email.toList ++ name.toList).distinct
    firstSome(keys.map(imports.findUser)).flatMap(_.fold(firstSome(keys.map(fromDirectory)))(found =>
      IO.pure(Some(found))
    ))
  }

  private def firstSome[A](xs: List[IO[Option[A]]]): IO[Option[A]] =
    xs.foldLeft(IO.pure(Option.empty[A]))((acc, next) => acc.flatMap(_.fold(next)(a => IO.pure(Some(a)))))

  /**
   * sruru で探す. メールか名前がちょうど同じ人（1 人だけ）、それがなければ候補が 1 人だけのときその人.
   * 見つかれば skiwi に先に登録して（ログインしたときは同じ行を使う）、その ID を返す.
   */
  private def fromDirectory(key: String): IO[Option[UUID]] =
    directory.search(key, 10).flatMap { cands =>
      val exact = cands.filter(u => u.email.exists(_.equalsIgnoreCase(key)) || u.name == key)
      (exact match {
        case List(one) => Some(one)
        case Nil if cands.size == 1 => cands.headOption
        case _ => None
      }).flatTraverse((u: IdpUser) => store.preRegister(u) *> imports.userBySub(u.sub))
    }

  // ---------------------------------------------------------------- 名前だけの人をまとめる

  private def getImportPeople(req: Request[IO]): IO[Response[IO]] =
    importAdmin(req) { _ =>
      imports.importPeople.flatMap(ps =>
        Ok(ps.map((id, name, email, _) => ImportPersonDto(id, name, email)))
      )
    }

  /**
   * 取り込みで作った名前だけの人（from: 名前・メール・ID）を、本物の利用者（to: メール・ユーザー名・名前. sruru にいる人も）にまとめる.
   * ページの作成者・本文の版・コメントなどを付け替える. 閲覧制限には名前だけの人を入れないので、付け替えない.
   */
  private def postImportPeopleMerge(req: Request[IO]): IO[Response[IO]] =
    importAdmin(req) { s =>
      body[ImportMergeReq](req) { b =>
        imports.importPersonBy(b.from.trim).flatMap {
          case None => err(ErrorCode.ItemNotFound, s"取り込みで作った人が見つかりません（同じ名前が複数いるときは ID で指してください）: ${b.from}")
          case Some((fromId, fromName)) =>
            realPerson(b.to).flatMap {
              case Some(to) if to != fromId =>
                for {
                  n <- imports.mergePerson(fromId, to)
                  names <- store.userNames(List(to))
                  _ <- audit.log(
                    s,
                    "user.import.merge",
                    "user",
                    to,
                    Json.obj("from" -> fromId.asJson, "fromName" -> fromName.asJson, "rows" -> n.asJson)
                  )
                  r <- Ok(ImportMergeDto(fromId, fromName, to, names.getOrElse(to, ""), n))
                } yield r
              case _ => err(ErrorCode.ItemNotFound, s"まとめ先の利用者が見つかりません: ${b.to}")
            }
        }
      }
    }

  // ---------------------------------------------------------------- ページ

  private def putImportPage(req: Request[IO], ws: UUID): IO[Response[IO]] =
    withImport(req, ws) { s =>
      body[ImportPageReq](req) { b =>
        val ref = b.ref.trim
        if ref.isEmpty || ref.length > 200 then err(ErrorCode.ImportRefInvalid)
        else if b.icon.exists(_.length > MaxPageIcon) then err(ErrorCode.IconTooLong)
        else if b.markdown.exists(_.length > MaxMarkdown) then err(ErrorCode.MarkdownTooLarge)
        else importPage(s, ws, ref, b).value.flatMap(_.fold(fail, Ok(_)))
      }
    }

  private def importPage(s: AuthSession,
                         ws: UUID,
                         ref: String,
                         b: ImportPageReq): EitherT[IO, AppError, ImportPageResultDto] = {
    val warnings = mutable.ArrayBuffer.empty[String]
    val title = b.title.trim.take(MaxPageTitle)
    for {
      parent <- b.parentRef.map(_.trim).filter(_.nonEmpty) match {
        case None => EitherT.rightT[IO, AppError](Option.empty[UUID])
        case Some(pr) =>
          EitherT.fromOptionF(imports.page(ws, pr).map(_.map(_.pageId)), AppError(ErrorCode.ImportParentNotImported))
            .map(Option(_))
      }
      existing <- EitherT.liftF(imports.page(ws, ref))
      author <- EitherT.liftF(person(b.author, b.createPeople, warnings))
      editor <- EitherT.liftF(person(b.editor, b.createPeople, warnings)).map(_.orElse(author))
      page <- existing match {
        case None =>
          EitherT(store.createPage(ws, parent, Placement.Last, title, b.icon, author.getOrElse(s.user.id)))
            .semiflatTap(p => imports.putPage(ws, ref, p.id, None, Nil))
        case Some(e) =>
          EitherT.fromOptionF(
            store.updatePage(e.pageId, Some(title), b.icon.map(i => Option(i).filter(_.nonEmpty))),
            AppError(ErrorCode.PageNotFound)
          ).flatMap { p =>
            if p.parentId == parent then EitherT.rightT[IO, AppError](p)
            else EitherT(store.movePage(p.id, parent, Placement.Last)).semiflatTap(_ => accessChanged)
          }
      }
      // 閲覧の制限は、本文より先に付ける（制限の付く前の本文を、ほかの人に見せない）
      _ <- EitherT.liftF(b.restrict.traverse_(r => restrict(page.id, r, warnings)))
      unresolved <- b.markdown match {
        case None => EitherT.rightT[IO, AppError](existing.fold(List.empty[String])(_.unresolved))
        case Some(md) => writeBody(s, ws, ref, page.id, md, editor, existing.nonEmpty)
      }
      _ <- EitherT.liftF(b.labels.traverse_(ls => store.setLabels(page.id, Labels.normalize(ls))))
      added <- EitherT.liftF(addComments(s, ws, page.id, b.comments, b.createPeople, warnings))
      // 本文・ラベル・権限の書き込みで更新日時が変わるので、最後に元の日時にする
      _ <- EitherT.liftF(imports.setPageMeta(
        page.id,
        author,
        b.createdAt,
        b.updatedAt.orElse(b.createdAt)
      ))
      _ <- EitherT.liftF(audit.log(
        s,
        "page.import",
        "page",
        page.id,
        Json.obj("title" -> title.asJson, "ref" -> ref.asJson, "created" -> existing.isEmpty.asJson)
      ))
      _ <- EitherT.liftF(sbirds.observe.Metrics.count(
        if existing.isEmpty then "skiwi.pages.created" else "skiwi.pages.updated",
        "via" -> "import"
      ))
    } yield ImportPageResultDto(page.id, existing.isEmpty, added, unresolved, warnings.distinct.toList)
  }

  /** 本文を解決して書く. 戻り値: 解決できなかった参照. */
  private def writeBody(s: AuthSession,
                        ws: UUID,
                        ref: String,
                        pageId: UUID,
                        md: String,
                        editor: Option[UUID],
                        overwrite: Boolean): EitherT[IO, AppError, List[String]] =
    EitherT(render(ws, pageId, md).flatMap { res =>
      if res.blocks.size > MaxBlocks then IO.pure(Left(AppError(ErrorCode.TooManyBlocks)))
      else
        writer.write(pageId, editor.getOrElse(s.user.id), res.blocks, Option.when(overwrite)("取り込み直す前"))(old =>
          Right((0, old.size))
        ).flatMap {
          case Left(ContentWriteError.Unreadable(m)) => IO.pure(Left(AppError(ErrorCode.ContentUnreadable, Some(m))))
          case Left(ContentWriteError.Range(m)) => IO.pure(Left(AppError(ErrorCode.InvalidInput, Some(m))))
          case Right(_) => imports.putPage(ws, ref, pageId, Some(md), res.unresolved).as(Right(res.unresolved))
        }
    })

  private def render(ws: UUID, pageId: UUID, md: String): IO[ImportMarkdown.Result] =
    (imports.pages(ws, ImportMarkdown.pageRefs(md)), imports.attachments(pageId)).parMapN((pages, atts) =>
      ImportMarkdown.convert(md, ImportMarkdown.Refs(ws, pages, atts))
    )

  /** 閲覧の制限. 編集できる人は閲覧もできる. 見つからない人・グループと、取り込みで作った名前だけの人は、入れずに警告にする. */
  private def restrict(pageId: UUID, r: ImportRestrictReq, warnings: mutable.Buffer[String]): IO[Unit] = {
    def principal(key: String): IO[Option[Principal]] =
      imports.findGroup(key).flatMap {
        case Some(g) => IO.pure(Some(Principal(PrincipalType.Group, g)))
        case None => realPerson(key).flatTap(u => IO(warnings += s"人が見つかりません: $key").whenA(u.isEmpty))
            .map(_.map(Principal(PrincipalType.User, _)))
      }
    for {
      edit <- r.edit.distinct.traverse(principal).map(_.flatten)
      view <- r.view.distinct.traverse(principal).map(_.flatten.filterNot(edit.contains))
      entries = edit.map(AclEntry(_, Role.Edit)) ++ view.map(AclEntry(_, Role.View))
      _ <- store.setPageAcl(pageId, PageAcl(entries.isEmpty && r.view.isEmpty && r.edit.isEmpty, entries))
      _ <- accessChanged
    } yield ()
  }

  /** まだないコメントを、並べた順に足す. 戻り値: 足した数. */
  private def addComments(s: AuthSession,
                          ws: UUID,
                          pageId: UUID,
                          cs: List[ImportCommentReq],
                          create: Boolean,
                          warnings: mutable.Buffer[String]): IO[Int] =
    if cs.isEmpty then IO.pure(0)
    else
      (for {
        before <- imports.comments(ws, pageId)
        // 同じ人を何度も（IdP にも）探さないよう、先にまとめて探す
        names = cs.filterNot(c => before.contains(c.ref.trim) || c.body.trim.isEmpty).flatMap(_.author).distinct
        people <- names.traverse(a => person(Some(a), create, warnings).tupleLeft(a)).map(_.toMap)
      } yield (before, people)).flatMap { (before, people) =>
        cs.foldLeftM((before, 0)) {
          case ((done, n), c) =>
            val ref = c.ref.trim
            if ref.isEmpty || ref.length > 200 || done.contains(ref) || c.body.trim.isEmpty then IO.pure((done, n))
            else {
              val author = c.author.flatMap(people.getOrElse(_, None))
              // 人が見つからなければ、呼び出した人の投稿にして、元の投稿者を本文の頭に書く
              val body = (author, c.author.map(_.trim).filter(_.nonEmpty)) match {
                case (None, Some(a)) => s"（元の投稿者: $a）\n${c.body}"
                case _ => c.body
              }
              val thread = c.replyTo.flatMap(r => done.get(r.trim)).map(_._2)
              imports.addComment(
                ws,
                ref,
                pageId,
                thread,
                body.take(MaxComment),
                author.getOrElse(s.user.id),
                c.at,
                c.resolved,
                c.quote.map(_.trim).filter(_.nonEmpty).map(_.take(1000))
              ).map(id => (done + (ref -> (id, thread.getOrElse(id))), n + 1))
            }
        }.map(_._2)
      }

  // ---------------------------------------------------------------- 解決し直し

  private def postImportRelink(req: Request[IO], ws: UUID): IO[Response[IO]] =
    withImport(req, ws) { s =>
      imports.pagesWithUnresolved(ws).flatMap { ps =>
        ps.foldLeftM((0, Map.empty[String, List[String]])) {
          case ((n, left), p) =>
            p.markdown match {
              case None => IO.pure((n, left + (p.ref -> p.unresolved)))
              case Some(md) =>
                render(ws, p.pageId, md).flatMap { res =>
                  if res.unresolved.toSet == p.unresolved.toSet then IO.pure((n, left + (p.ref -> p.unresolved)))
                  else
                    writer.write(p.pageId, s.user.id, res.blocks, Some("参照を解決し直す前"))(old =>
                      Right((0, old.size))
                    ).flatMap {
                      case Left(_) => IO.pure((n, left + (p.ref -> p.unresolved)))
                      case Right(_) =>
                        imports.putPage(ws, p.ref, p.pageId, Some(md), res.unresolved).as(
                          (n + 1, if res.unresolved.isEmpty then left else left + (p.ref -> res.unresolved))
                        )
                    }
                }
            }
        }.flatMap { (n, left) =>
          audit.log(s, "workspace.import.relink", "workspace", ws, Json.obj("pages" -> n.asJson)) *>
            Ok(ImportRelinkDto(n, left))
        }
      }
    }
}
