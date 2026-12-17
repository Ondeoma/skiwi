package skiwi.api

import io.circe.Json
import munit.FunSuite
import sbirds.shared.MarkdownParse

/** Markdown の読み取り（sbirds-lib の MarkdownParse）と skiwi の書き出し（MarkdownExport）が噛み合うか。読み取りそのもののテストは sbirds-lib にある。 */
class MarkdownParseSpec extends FunSuite {

  private def p(s: String): Vector[Json] = MarkdownParse.blocks(s, mermaid = true)

  test("書き出し（MarkdownExport）した Markdown を読み直すと同じ本文になる") {
    val md = "## 予定\n\n**太字** と [リンク](https://e.com)\n\n- 一\n  - 入れ子\n\n- [x] 済み\n\n> 引用"
    val doc = Json.obj("type" -> Json.fromString("doc"), "content" -> Json.fromValues(p(md)))
    assertEquals(MarkdownExport(identity, _ => "").body(doc), md)
  }
}
