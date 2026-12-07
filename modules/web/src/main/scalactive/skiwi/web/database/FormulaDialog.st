<script lang="scala">
import org.scalajs.dom
import skiwi.web.parts.Modal

import scala.scalajs.js

// 数式の列の式を入力する。書き方の説明を分類ごとに出し、列の名前や書き方を押すと入力欄に入る。上の何件かの項目で計算した結果も見せる
// expr: 今の式 / cols: 使える列 / rows・ctx: 結果を試しに計算する項目 / onSave: 正しく読めた式
case class Props(expr: String,
                 cols: List[DbProp],
                 rows: List[DbRow],
                 ctx: Ctx,
                 onSave: String => Unit,
                 onClose: Unit => Unit = _ => ())

case class State(expr: RV[String] = RV(""), topic: RV[String] = RV(FormulaGuide.Topics.head.key))

def initState() = State()

def mounted(s: State, props: Props): Unit = {
  s.expr := props.expr
  js.timers.setTimeout(0)(input().foreach(_.focus()))
}

/** 結果を試しに見せる項目の数 */
val PreviewRows = 3

private def input(): Option[dom.html.TextArea] =
  Option(dom.document.querySelector("[data-testid=formula-input]")).map(_.asInstanceOf[dom.html.TextArea])

/** 入力欄のカーソルの位置に文字を入れる（選んでいた部分は置き換える） */
def insert(s: State, text: String): Unit = {
  val cur = s.expr.v
  input() match {
    case Some(t) =>
      val (a, b) = (t.selectionStart, t.selectionEnd)
      val next = cur.take(a) + text + cur.drop(b)
      t.value = next // 描き直しを待たずに入れて、カーソルを入れた文字の後ろに置く
      t.focus()
      t.setSelectionRange(a + text.length, a + text.length)
      s.expr := next
    case None => s.expr := cur + text
  }
}

/** 項目の名前を使う書き方 */
val TitleCode = "prop(\"名前\")"

def colCode(p: DbProp): String = "prop(\"" + p.name + "\")"

def trimmed(s: State): String = s.expr.v.trim

/** 式を読めないときの理由 */
def problem(s: State): Option[String] = if (trimmed(s).isEmpty) None else Formula.check(trimmed(s))

def statusText(s: State): String =
  if (trimmed(s).isEmpty) "式を入力してください" else problem(s).fold("✓ 正しく読めます")(e => s"⚠ 読めません: $e")

def statusClass(s: State): String =
  if (trimmed(s).isEmpty) "status muted" else if (problem(s).isDefined) "status ng" else "status ok"

/** 上の何件かの項目で計算した結果（項目の名前と結果） */
def previews(s: State, props: Props): List[(String, String)] =
  if (trimmed(s).isEmpty || problem(s).isDefined) Nil
  else {
    val p = DbProp("__formula", "（この列）", "formula", expr = Some(trimmed(s)))
    props.rows.take(PreviewRows).map { r =>
      val v = Formula.show(Db.cellValue(p, Db.like(r), props.ctx))
      (if (r.page.title.isEmpty) "（無題）" else r.page.title, if (v.isEmpty) "（空）" else v)
    }
  }

def topic(s: State): FormulaTopic = FormulaGuide.Topics.find(_.key == s.topic.v).getOrElse(FormulaGuide.Topics.head)

def tabClass(s: State, t: FormulaTopic): String = if (t.key == s.topic.v) "tab on" else "tab"

def canSave(s: State): Boolean = trimmed(s).nonEmpty && problem(s).isEmpty

def save(s: State, props: Props): Unit = if (canSave(s)) props.onSave(trimmed(s))
</script>

<template>
  <Modal label="数式" testid="formula" :width="720" title="ƒ 数式" :onClose="_ => props.onClose(())">
    <p class="lead">ほかの列の値から計算した結果を表示する列です。下の説明の書き方や例を押すと、入力欄に入ります。</p>
    <textarea v-model="s.expr" class="expr" rows="3" spellcheck="false" placeholder='例: prop("単価") * prop("数量")' data-testid="formula-input"></textarea>
    <div :class="statusClass(s)" data-testid="formula-status">{{ statusText(s) }}</div>
    <div v-if="previews(s, props).nonEmpty" class="preview" data-testid="formula-preview">
      <span class="muted small">結果の例:</span>
      <span v-for="r in previews(s, props)" :key="r._1" class="pv"><span class="muted">{{ r._1 }}</span> → <b>{{ r._2 }}</b></span>
    </div>

    <div class="sec">
      <span class="muted small">列を入れる</span>
      <div class="cols">
        <button type="button" class="chip" @click="insert(s, TitleCode)">≡ 名前</button>
        <button v-for="p in props.cols" :key="p.id" type="button" class="chip" :data-testid='"formula-col-" + p.name' @click="insert(s, colCode(p))">{{ Db.icon(p.tpe) }} {{ p.name }}</button>
      </div>
    </div>

    <div class="sec">
      <div class="tabs">
        <button v-for="t in FormulaGuide.Topics" :key="t.key" type="button" :class="tabClass(s, t)" @click="s.topic := t.key">{{ t.label }}</button>
      </div>
      <div class="guide-box">
      <table class="guide" data-testid="formula-guide">
        <tbody>
          <tr v-for="h in topic(s).hints" :key="h.code">
            <td class="code"><button v-if="h.insertable" type="button" class="mono" title="入力欄に入れる" @click="insert(s, h.code)">{{ h.code }}</button><span v-else class="mono">{{ h.code }}</span></td>
            <td>{{ h.text }}<template v-if="h.example.nonEmpty"><br><button type="button" class="mono ex" title="この例を入力欄に入れる" @click="insert(s, h.example)">例: {{ h.example }}</button></template></td>
          </tr>
        </tbody>
      </table>
      </div>
    </div>

    <div class="acts">
      <button type="button" @click="props.onClose(())">キャンセル</button>
      <button type="button" class="primary" :disabled="!canSave(s)" data-testid="formula-save" @click="save(s, props)">設定</button>
    </div>
  </Modal>
</template>

<style scoped>
.lead { font-size: .82rem; color: var(--muted); margin: 0 0 .5rem; line-height: 1.5; }
.expr { width: 100%; box-sizing: border-box; font-family: var(--mono, ui-monospace, monospace); font-size: .9rem; padding: .45rem .6rem; border: 1px solid var(--line); border-radius: 6px; background: var(--bg); color: inherit; resize: vertical; }
.status { font-size: .8rem; margin: .25rem 0; }
.status.ok { color: var(--ok, #16a34a); }
.status.ng { color: var(--danger); }
.preview { display: flex; flex-wrap: wrap; align-items: baseline; gap: .3rem .9rem; font-size: .82rem; margin-bottom: .3rem; }
.sec { margin-top: .7rem; }
.cols { display: flex; flex-wrap: wrap; gap: .3rem; margin-top: .25rem; }
.chip { font-size: .78rem; padding: .1rem .5rem; border: 1px solid var(--line); border-radius: 999px; background: none; color: inherit; }
.chip:hover { border-color: var(--accent); }
.tabs { display: flex; gap: .2rem; border-bottom: 1px solid var(--line); }
.tab { border: none; background: none; color: var(--muted); padding: .3rem .6rem; font-size: .82rem; border-bottom: 2px solid transparent; border-radius: 0; }
.tab.on { color: inherit; border-bottom-color: var(--accent); font-weight: 600; }
.guide-box { max-height: 34vh; overflow-y: auto; }
.guide { width: 100%; border-collapse: collapse; font-size: .82rem; }
.guide td { padding: .4rem .3rem; border-bottom: 1px solid var(--line); vertical-align: top; line-height: 1.5; }
.guide td.code { width: 38%; color: var(--accent); }
.mono { font-family: var(--mono, ui-monospace, monospace); }
.guide button { border: none; background: none; color: var(--accent); padding: 0; text-align: left; font-size: .8rem; cursor: pointer; }
.guide .ex { color: var(--muted); }
.guide button:hover { text-decoration: underline; }
.acts { display: flex; justify-content: flex-end; gap: .4rem; margin-top: .8rem; }
.acts .primary:disabled { opacity: .45; cursor: not-allowed; }
</style>
