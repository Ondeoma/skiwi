package skiwi.api

import sbirds.shared.MarkdownParse

import cats.effect.*
import cats.syntax.all.*
import io.circe.{Decoder, Json}
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import skiwi.core.*
import skiwi.db.*

import java.util.UUID

/** 本文の書き換え方。 */
enum ContentEditMode {
  case replace, append, replace_section
}
object ContentEditMode {
  given Decoder[ContentEditMode] =
    Decoder[String].emap(s => values.find(_.toString == s).toRight(s"mode は ${values.mkString(" / ")} のどれかです"))
}

final case class ContentEditReq(mode: ContentEditMode, markdown: String, heading: Option[String]) derives Decoder

/**
 * 本文を Markdown で書き換える（API・MCP 用）。サーバーで Yjs の状態を読み、変えるブロックだけの update を作って、開いている人にもそのまま届ける。
 *  - replace: 本文をすべて置き換える
 *  - append: 末尾に足す
 *  - replace_section: 見出し（heading の文字と一致するもの）から、同じか上の階層の次の見出しの手前までを置き換える
 * 置き換える前の本文は版として残す（版の履歴から戻せる）。書き換えは ContentWriter.
 */
final class ContentEditRoutes(protected val store: Store,
                              ops: OpsStore,
                              protected val sessions: SessionAuth,
                              audit: Audit,
                              writer: ContentWriter) extends PageRouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ POST -> Root / "api" / "pages" / UUIDVar(id) / "content" => postPageContent(req, id)
  }

  private def postPageContent(req: Request[IO], id: UUID): IO[Response[IO]] =
    withPage(req, id, Role.Edit) {
      (s, page, _) =>
        decodeBody[ContentEditReq](req).flatMap {
          case Left(e) => err(ErrorCode.InvalidInput, e)
          case Right(b) if b.markdown.length > MaxMarkdown => err(ErrorCode.MarkdownTooLarge)
          case Right(b) if b.mode == ContentEditMode.replace_section && b.heading.forall(_.trim.isEmpty) =>
            err(ErrorCode.ReplaceSectionHeadingRequired)
          case Right(b) =>
            val newBlocks = MarkdownParse.blocks(b.markdown, mermaid = true)
            if newBlocks.size > MaxBlocks then err(ErrorCode.TooManyBlocks)
            else edit(s, page, b, newBlocks)
        }
    }

  private val MaxMarkdown = 256 * 1024
  private val MaxBlocks = 5000

  /** 見出しの節の範囲（最上位のブロックの番号。until は含まない）。 */
  private def section(blocks: Vector[Json], heading: String): Either[String, (Int, Int)] = {
    // (見出しの階層, 文字)。見出しでなければ None
    val heads = blocks.map { b =>
      val c = b.hcursor
      Option.when(c.get[String]("type").contains("heading"))(
        (c.downField("attrs").get[Int]("level").getOrElse(1), MarkdownParse.plainText(Vector(b)).trim)
      )
    }
    val want = heading.trim.dropWhile(_ == '#').trim
    heads.indexWhere(_.exists(_._2 == want)) match {
      case -1 =>
        val hs = heads.flatten.map(_._2).take(50)
        Left(s"見出し「$want」が見つかりません。ある見出し: ${if hs.isEmpty then "（なし）" else hs.mkString("、")}")
      case i =>
        val lv = heads(i).get._1
        val end = heads.indexWhere(_.exists(_._1 <= lv), i + 1)
        Right((i, if end < 0 then blocks.size else end))
    }
  }

  private def edit(s: AuthSession, page: Page, b: ContentEditReq, newBlocks: Vector[Json]): IO[Response[IO]] =
    writer.write(page.id, s.user.id, newBlocks, Some("API で本文を変える前")) { old =>
      b.mode match {
        case ContentEditMode.replace => Right((0, old.size))
        case ContentEditMode.append => Right((old.size, old.size))
        case ContentEditMode.replace_section => section(old, b.heading.getOrElse(""))
      }
    }.flatMap {
      case Left(ContentWriteError.Unreadable(m)) => err(ErrorCode.ContentUnreadable, m)
      case Left(ContentWriteError.Range(m)) => err(ErrorCode.ItemNotFound, m)
      case Right(w) =>
        val summary = Json.obj(
          "mode" -> b.mode.toString.asJson,
          "removed" -> (w.until - w.from).asJson,
          "added" -> newBlocks.size.asJson
        )
        for {
          _ <- sbirds.observe.Metrics.count("skiwi.pages.updated", "via" -> "api")
          _ <- (
            // 本文が変わらない編集（同じ内容での置き換えなど）では知らせない
            IO.whenA(w.changed)(ops.enqueuePageEdited(page.id, Set(s.user.id), 300, 1800).void),
            audit.log(
              s,
              "page.edit",
              "page",
              page.id,
              summary.deepMerge(Json.obj("title" -> page.title.asJson, "from" -> w.from.asJson))
            )
          ).parTupled
          r <- Ok(summary.deepMerge(Json.obj("pageId" -> page.id.asJson, "blocks" -> w.blocks.size.asJson)))
        } yield r
    }
}
