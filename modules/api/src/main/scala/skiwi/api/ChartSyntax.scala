package skiwi.api

import io.circe.Json
import io.circe.syntax.*

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * 取り込みの本文のグラフの書き方（ImportMarkdown の `:::chart`）.
 *
 * {{{
 * :::chart pie 売上の内訳
 * height: 350
 * label: 1
 * values: 2, 3
 * legend: auto
 * colors: #4C78A8, #F58518
 *
 * | 店 | 4月 | 5月 |
 * |---|---|---|
 * | 本店 | 120 | 130 |
 * :::
 * }}}
 *
 *  - 1 行目: 種類（pie・donut・bar・line・area. 省けば pie）と題名.
 *  - 続く「名前: 値」の行が設定（空行か、ほかの行で終わる）. 列は左から 1, 2, … と数える.
 *    table（データの表の名前）・height・label・values・legend（auto・top・bottom・left・right・none）・orientation（vertical・horizontal）・
 *    xLabel・yLabel・smooth・points・aggregate・stacked（true・false）・colors（切れ目ごとの色）・seriesColors（系列ごとの色. #rrggbb を「,」区切り）.
 *  - 中に表を書けば、その表を本文に置いて、グラフのデータにする.
 *    中に表がなければ、table: の名前の表（`[[table:名前]]` を付けた表）、それもなければグラフより前で一番近い表をデータにする.
 */
object ChartSyntax {

  private val Types = Map(
    "pie" -> "pie",
    "donut" -> "donut",
    "doughnut" -> "donut",
    "bar" -> "bar",
    "column" -> "bar",
    "line" -> "line",
    "area" -> "area"
  )
  private val OptLine = """^\s*([A-Za-z]+)\s*[:=]\s*(.*?)\s*$""".r
  private val Keys = Set(
    "table",
    "height",
    "label",
    "values",
    "legend",
    "orientation",
    "xlabel",
    "ylabel",
    "smooth",
    "points",
    "aggregate",
    "stacked",
    "colors",
    "seriescolors"
  )
  private val Hex = """^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6})$""".r
  private val Name = """^[A-Za-z0-9_.:-]{1,100}$""".r

  /** 先頭の設定の行（キーは小文字）と、残りの行. */
  def options(lines: Vector[String]): (Map[String, String], Vector[String]) = {
    val head = lines.takeWhile {
      case OptLine(k, _) => Keys(k.toLowerCase)
      case _ => false
    }
    (head.collect { case OptLine(k, v) => k.toLowerCase -> v }.toMap, lines.drop(head.size))
  }

  /** 最初の表に blockId を付ける. 戻り値: (ブロック, 付けたか). */
  def nameTable(blocks: Vector[Json], id: String): (Vector[Json], Boolean) =
    blocks.indexWhere(isTable) match {
      case -1 => (blocks, false)
      case i => (blocks.updated(i, withId(blocks(i), id)), true)
    }

  private def isTable(b: Json) = b.hcursor.get[String]("type").contains("table")
  private def withId(b: Json, id: String) =
    b.mapObject(o => o.add("attrs", o("attrs").getOrElse(Json.obj()).deepMerge(Json.obj("blockId" -> id.asJson))))

  private def bool(s: String): Boolean = Set("true", "yes", "on", "1")(s.trim.toLowerCase)

  /** 1 から数えた列の番号を、0 からに直す. */
  private def column(s: String): Option[Int] = s.trim.toIntOption.filter(_ >= 1).map(_ - 1)

  private def colors(s: String): String = s.split("[,\\s]+").map(_.trim).filter(c => Hex.matches(c)).mkString(",")

  /**
   * グラフのブロック（中に表があれば、その表をグラフの前に置く）.
   * args: 1 行目の残り（種類と題名）、inner: 中身のブロック、body: 中身の行（表の名前を決めるのに使う）.
   */
  def blocks(args: String, opts: Map[String, String], inner: Vector[Json], body: Vector[String]): Vector[Json] = {
    val (tpe, title) = args.split("\\s+", 2).toList match {
      case t :: rest if Types.contains(t.toLowerCase) => (Types(t.toLowerCase), rest.headOption.getOrElse(""))
      case _ => ("pie", args)
    }
    val named = opts.get("table").filter(Name.matches)
    val (content, source) = inner.indexWhere(isTable) match {
      case -1 => (inner, named)
      case i =>
        val id = named
          .orElse(inner(i).hcursor.downField("attrs").get[String]("blockId").toOption)
          .getOrElse("chart-" + digest(args + "\n" + body.mkString("\n")))
        (inner.updated(i, withId(inner(i), id)), Some(id))
    }
    val legend = opts.get("legend").map(_.toLowerCase).map {
      case "false" | "hide" | "off" => "none"
      case l if Set("auto", "top", "bottom", "left", "right", "none")(l) => l
      case _ => "auto"
    }
    val values = opts.get("values").map(_.split("[,\\s]+").flatMap(column).distinct.mkString(",")).filter(_.nonEmpty)
    val attrs = Json.obj(
      "type" -> tpe.asJson,
      "source" -> source.asJson,
      "title" -> title.trim.take(200).asJson,
      "height" -> opts.get("height").flatMap(_.trim.toIntOption).map(_.max(120).min(1200)).getOrElse(350).asJson,
      "labelColumn" -> opts.get("label").flatMap(column).getOrElse(0).asJson,
      "valueColumns" -> values.getOrElse("1").asJson,
      "legend" -> legend.getOrElse("auto").asJson,
      "orientation" -> opts.get("orientation").filter(_.trim.equalsIgnoreCase("horizontal")).fold("vertical")(_ =>
        "horizontal"
      ).asJson,
      "xLabel" -> opts.getOrElse("xlabel", "").take(200).asJson,
      "yLabel" -> opts.getOrElse("ylabel", "").take(200).asJson,
      "smooth" -> opts.get("smooth").exists(bool).asJson,
      "points" -> opts.get("points").forall(bool).asJson,
      "aggregate" -> opts.get("aggregate").exists(bool).asJson,
      "stacked" -> opts.get("stacked").exists(bool).asJson,
      "colors" -> opts.get("colors").map(colors).getOrElse("").asJson,
      "seriesColors" -> opts.get("seriescolors").map(colors).getOrElse("").asJson
    )
    content :+ Json.obj("type" -> "chart".asJson, "attrs" -> attrs)
  }

  private def digest(s: String): String =
    MessageDigest.getInstance(
      "SHA-256"
    ).digest(s.getBytes(StandardCharsets.UTF_8)).take(6).map("%02x".format(_)).mkString
}
