package skiwi.api

import io.circe.Json
import io.circe.syntax.*
import sbirds.shared.MarkdownParse
import skiwi.db.ImportAttachmentRow

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import scala.collection.mutable
import scala.util.matching.Regex

/**
 * 取り込みの本文（Markdown に、skiwi のブロックと参照の書き方を足したもの）を、本文のブロックにする.
 *
 * 参照（コードの中は変えない. 名前・ref は URL エンコードしてもよい）:
 *  - `[文字](page:ref)`・`[文字](page:ref#見出し)`: 取り込んだページへのリンク. まだ取り込んでいなければ文字だけにして、unresolved に残す.
 *  - `![説明](attachment:ファイル名)`・`[文字](attachment:ファイル名)`: そのページの添付の画像・リンク.
 *
 * ブロック（行の頭に書く. `:::` だけの行で閉じる. 入れ子にできる）:
 *  - `:::info 題名`・`:::note`・`:::tip`・`:::success`・`:::warning`・`:::error`: 情報パネル（題名は省ける）.
 *  - `:::panel 色 アイコン`: 色（gray・brown・orange・yellow・green・blue・purple・pink・red）とアイコンを選んだパネル.
 *  - `:::details 題名`（`:::expand` も）: 開閉ブロック.
 *  - `[[toc]]`・`[[toc 2]]`: 目次（数字は見出しの深さ. 既定 3）.
 *  - `[[children]]`・`[[children 2]]`: 子ページの一覧（数字は何階層下まで出すか. 既定 1. 最大 3）.
 *  - `[[file:ファイル名]]`: 添付のファイルのブロック.
 *  - `[[table:名前]]`: 次の表に名前を付ける（グラフの table: で指す）.
 *  - `:::chart 種類 題名` 〜 `:::`: グラフ（ChartSyntax）. 中に表を書けば、その表をデータにする.
 */
object ImportMarkdown {

  /** pages: ref → ページ、attachments: このページの添付（新しい順）. */
  final case class Refs(workspaceId: UUID, pages: Map[String, UUID], attachments: List[ImportAttachmentRow])

  /** unresolved: 解決できなかった参照（"page:ref"・"attachment:名前"）. */
  final case class Result(blocks: Vector[Json], unresolved: List[String])

  private val Colors = Set("gray", "brown", "orange", "yellow", "green", "blue", "purple", "pink", "red")

  /** パネルの種類 → (アイコン, 色). Confluence の情報・注意・ヒント・警告マクロに合わせる. */
  private val PanelKinds = Map(
    "info" -> ("ℹ️", "blue"),
    "note" -> ("📝", "yellow"),
    "tip" -> ("💡", "green"),
    "success" -> ("✅", "green"),
    "warning" -> ("⚠️", "orange"),
    "error" -> ("⛔", "red")
  )

  private val Fence = """^ {0,3}(```|~~~).*$""".r
  private val Open = """^ {0,3}:::\s*([A-Za-z]+)\s*(.*)$""".r
  private val Close = """^ {0,3}:::\s*$""".r
  private val TocLine = """^\s*\[\[toc(?:\s+([1-6]))?\]\]\s*$""".r
  private val ChildrenLine = """^\s*\[\[children(?:\s+([1-9]))?\]\]\s*$""".r
  private val FileLine = """^\s*\[\[file:([^\]]+)\]\]\s*$""".r
  private val TableAnchor = """^\s*\[\[table:([A-Za-z0-9_.:-]{1,100})\]\]\s*$""".r
  private val RefLink = """(!?)\[([^\]]*)\]\((page|attachment):([^)\s]+)\)""".r

  private def isContainer(name: String): Boolean = {
    val n = name.toLowerCase
    n == "details" || n == "expand" || n == "panel" || n == "chart" || PanelKinds.contains(n)
  }

  /** 本文が参照しているページの ref（取り込み済みかを調べるのに使う）. */
  def pageRefs(md: String): List[String] =
    outsideCode(md.linesIterator.toVector).flatMap(l =>
      RefLink.findAllMatchIn(l).filter(_.group(3) == "page").map(m => pageRef(m.group(4)))
    ).distinct.toList

  def convert(md: String, refs: Refs): Result = {
    val unresolved = mutable.LinkedHashSet.empty[String]
    val blocks = parse(md.replace("\r\n", "\n").split("\n", -1).toVector, refs, unresolved)
    Result(if blocks.isEmpty then Vector(Json.obj("type" -> "paragraph".asJson)) else blocks, unresolved.toList)
  }

  // ---------------------------------------------------------------- 行

  /** コードの外の行. */
  private def outsideCode(lines: Vector[String]): Vector[String] = {
    var fence: Option[String] = None
    lines.filter { l =>
      (l, fence) match {
        case (Fence(f), None) => fence = Some(f); false
        case (Fence(f), Some(open)) if f == open && l.trim == open => fence = None; false
        case (_, Some(_)) => false
        case _ => true
      }
    }
  }

  private def decode(s: String): String =
    try URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8)
    catch { case _: IllegalArgumentException => s }

  private def pageRef(raw: String): String = decode(raw.takeWhile(_ != '#'))

  /** 添付を名前で探す（同じ名前なら新しいもの. 大文字・小文字の違いは問わない）. */
  private def attachment(name: String, refs: Refs): Option[ImportAttachmentRow] = {
    val n = name.split("[/\\\\]").lastOption.getOrElse(name).trim
    refs.attachments.find(_.filename == n).orElse(refs.attachments.find(_.filename.equalsIgnoreCase(n)))
  }

  /** 1 行の中の参照を解決する. */
  private def resolveLine(line: String, refs: Refs, unresolved: mutable.Set[String]): String =
    RefLink.replaceAllIn(
      line,
      m => {
        val (bang, text, kind, raw) = (m.group(1), m.group(2), m.group(3), m.group(4))
        val out = kind match {
          case "page" =>
            val ref = pageRef(raw)
            refs.pages.get(ref) match {
              case Some(id) => s"[${if text.isEmpty then ref else text}](/w/${refs.workspaceId}/p/$id)"
              case None =>
                unresolved += s"page:$ref"
                if text.isEmpty then ref else text
            }
          case _ =>
            val name = decode(raw)
            attachment(name, refs) match {
              case Some(a) =>
                s"$bang[${if text.isEmpty && bang.isEmpty then a.filename else text}](/api/attachments/${a.id})"
              case None =>
                unresolved += s"attachment:$name"
                if bang.nonEmpty then s"（画像: $name）" else if text.isEmpty then name else text
            }
        }
        Regex.quoteReplacement(out)
      }
    )

  // ---------------------------------------------------------------- ブロック

  private def parse(lines: Vector[String], refs: Refs, unresolved: mutable.Set[String]): Vector[Json] = {
    val out = Vector.newBuilder[Json]
    val buf = mutable.ArrayBuffer.empty[String]
    // [[table:名前]] の後の、名前を付ける表
    var anchor: Option[String] = None
    def flush(): Unit = if buf.nonEmpty then {
      val bs = MarkdownParse.blocks(buf.mkString("\n"), mermaid = true)
      out ++= anchor.fold(bs) { id =>
        val (named, done) = ChartSyntax.nameTable(bs, id)
        if done then anchor = None
        named
      }
      buf.clear()
    }
    var fence: Option[String] = None
    var i = 0
    while i < lines.length do {
      val l = lines(i)
      fence match {
        case Some(open) =>
          buf += l
          if l.trim == open then fence = None
          i += 1
        case None =>
          l match {
            case Fence(f) =>
              buf += l
              fence = Some(f)
              i += 1
            case Open(name, args) if name.equalsIgnoreCase("chart") =>
              flush()
              val end = closing(lines, i + 1)
              val (opts, body) = ChartSyntax.options(lines.slice(i + 1, end))
              out ++= ChartSyntax.blocks(args.trim, opts, parse(body, refs, unresolved), body)
              i = end + 1
            case TableAnchor(name) =>
              flush()
              anchor = Some(name)
              i += 1
            case Open(name, args) if isContainer(name) =>
              flush()
              val end = closing(lines, i + 1)
              val inner = parse(lines.slice(i + 1, end), refs, unresolved)
              out += container(name.toLowerCase, resolveLine(args.trim, refs, unresolved), inner)
              i = end + 1
            case TocLine(level) =>
              flush()
              out += Json.obj(
                "type" -> "toc".asJson,
                "attrs" -> Json.obj("maxLevel" -> Option(level).fold(3)(_.toInt).asJson)
              )
              i += 1
            case ChildrenLine(depth) =>
              flush()
              out += Json.obj(
                "type" -> "childPages".asJson,
                "attrs" -> Json.obj("depth" -> Option(depth).fold(1)(d => math.min(3, d.toInt)).asJson)
              )
              i += 1
            case FileLine(raw) =>
              flush()
              val name = decode(raw.trim)
              out +=
                (attachment(name, refs) match {
                  case Some(a) =>
                    Json.obj(
                      "type" -> "fileBlock".asJson,
                      "attrs" -> Json.obj(
                        "id" -> a.id.asJson,
                        "url" -> s"/api/attachments/${a.id}".asJson,
                        "filename" -> a.filename.asJson,
                        "size" -> a.size.asJson,
                        "contentType" -> a.contentType.asJson
                      )
                    )
                  case None =>
                    unresolved += s"attachment:$name"
                    paragraph(s"（ファイル: $name）")
                })
              i += 1
            case _ =>
              buf += resolveLine(l, refs, unresolved)
              i += 1
          }
      }
    }
    flush()
    out.result()
  }

  /** from から始まる中身を閉じる `:::` の行（なければ最後の次）. 入れ子とコードの中は数えない. */
  private def closing(lines: Vector[String], from: Int): Int = {
    var depth = 0
    var fence: Option[String] = None
    var i = from
    while i < lines.length do {
      val l = lines(i)
      fence match {
        case Some(open) => if l.trim == open then fence = None
        case None =>
          l match {
            case Fence(f) => fence = Some(f)
            case Close() if depth == 0 => return i
            case Close() => depth -= 1
            case Open(name, _) if isContainer(name) => depth += 1
            case _ => ()
          }
      }
      i += 1
    }
    lines.length
  }

  private def paragraph(text: String): Json =
    Json.obj(
      "type" -> "paragraph".asJson,
      "content" -> Json.arr(Json.obj("type" -> "text".asJson, "text" -> text.asJson))
    )

  /** 中身が空のブロックは受け付けられないので、空の段落を入れる. */
  private def nonEmpty(inner: Vector[Json]): Vector[Json] =
    if inner.isEmpty then Vector(Json.obj("type" -> "paragraph".asJson)) else inner

  private def container(name: String, args: String, inner: Vector[Json]): Json = name match {
    case "details" | "expand" =>
      val summary = MarkdownParse.inlines(if args.isEmpty then "詳細" else args)
      Json.obj(
        "type" -> "details".asJson,
        "content" -> Json.arr(
          Json.obj("type" -> "detailsSummary".asJson, "content" -> Json.fromValues(summary)),
          Json.obj("type" -> "detailsContent".asJson, "content" -> Json.fromValues(nonEmpty(inner)))
        )
      )
    case "panel" =>
      val words = args.split("\\s+").filter(_.nonEmpty).toList
      val color = words.find(w => Colors(w.toLowerCase)).map(_.toLowerCase).getOrElse("blue")
      val icon = words.find(w => !Colors(w.toLowerCase)).map(_.take(MaxPageIcon)).getOrElse("ℹ️")
      panel(icon, color, nonEmpty(inner))
    case kind =>
      val (icon, color) = PanelKinds(kind)
      // 題名は太字の段落にして、中身の前に置く
      val title = Option.when(args.nonEmpty)(Json.obj(
        "type" -> "paragraph".asJson,
        "content" -> Json.fromValues(MarkdownParse.inlines(s"**$args**"))
      ))
      panel(icon, color, nonEmpty(title.toVector ++ inner))
  }

  private def panel(icon: String, color: String, inner: Vector[Json]): Json =
    Json.obj(
      "type" -> "panel".asJson,
      "attrs" -> Json.obj("icon" -> icon.asJson, "color" -> color.asJson),
      "content" -> Json.fromValues(inner)
    )
}
