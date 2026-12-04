<script lang="scala">
import sbirds.web.Dom
import skiwi.web.Dialog
import skiwi.web.parts.Modal
import org.scalajs.dom

import scala.concurrent.Future

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 選択の列の選択肢をまとめて編集する（追加・名前と色の変更・削除・並べ替えを、保存でまとめて反映する）
// prop: 編集する列 / onSave: 保存する選択肢の一覧
case class Props(prop: DbProp, onSave: List[DbOption] => Unit, onClose: Unit => Unit = _ => ())

/** 編集中の選択肢（入力中に行を作り直さないよう、値は RV で持つ）. used: 保存済みの選択肢か */
final case class OptRow(id: String, name: RV[String], color: RV[String], picked: RV[Boolean], removed: RV[Boolean], used: Boolean)

case class State(rows: RV[List[OptRow]] = RV(Nil),
                 bulk: RV[String] = RV(""),
                 error: RV[String] = RV(""))

/** 選択肢の上限（サーバーの検証と同じ） */
val MaxOptions = 100
val MaxName = 100

def initState() = State()

def mounted(s: State, props: Props): Unit =
  s.rows := props.prop.opts.map(o => OptRow(o.id, RV(o.name), RV(o.color), RV(false), RV(false), used = true))

def live(s: State): List[OptRow] = s.rows.v.filterNot(_.removed.v)

def picked(s: State): List[OptRow] = s.rows.v.filter(_.picked.v)

/** 貼り付けた文字を選択肢の名前に分ける（改行・タブ区切り。空行と重複は除く） */
def splitNames(text: String): List[String] =
  text.split("[\\r\\n\\t]+").toList.map(_.trim).filter(_.nonEmpty).distinct

def addBulk(s: State): Unit = {
  val have = live(s).map(_.name.v.trim).toSet
  val names = splitNames(s.bulk.v).filterNot(have)
  val start = s.rows.v.size
  s.rows := s.rows.v ++ names.zipWithIndex.map { (n, i) =>
    OptRow(Db.newId(), RV(n.take(MaxName)), RV(Db.Colors((start + i) % Db.Colors.size)), RV(false), RV(false), used = false)
  }
  s.bulk := ""
  s.error := (if (names.isEmpty) "追加する名前がありません（すでにあるものは除きます）" else "")
}

def toggleRemove(s: State, r: OptRow): Unit =
  if (r.used) r.removed := !r.removed.v else s.rows := s.rows.v.filterNot(_ eq r)

def removePicked(s: State): Unit = {
  s.rows := s.rows.v.filterNot(r => r.picked.v && !r.used)
  s.rows.v.foreach { r => if (r.picked.v) { r.removed := true; r.picked := false } }
}

/** 選んだものの色をまとめて変える（選んだ後は、また同じ色を選べるよう見出しに戻す） */
def colorPicked(s: State, e: dom.Event): Unit = {
  val c = Dom.value(e)
  if (c.nonEmpty) picked(s).foreach(_.color := c)
  e.target.asInstanceOf[dom.HTMLSelectElement].value = ""
}

def allPicked(s: State): Boolean = s.rows.v.nonEmpty && s.rows.v.forall(_.picked.v)

def pickAll(s: State, on: Boolean): Unit = s.rows.v.foreach(_.picked := on)

def move(s: State, i: Int, d: Int): Unit = {
  val rs = s.rows.v
  val j = i + d
  if (j >= 0 && j < rs.size) s.rows := rs.updated(i, rs(j)).updated(j, rs(i))
}

def rowClass(r: OptRow): String = if (r.removed.v) "row removed" else "row"

def removeLabel(r: OptRow): String = if (r.removed.v) "戻す" else "削除"

def counts(s: State): String = {
  val added = s.rows.v.count(!_.used)
  val removed = s.rows.v.count(_.removed.v)
  s"${live(s).size}個" + (if (added > 0) s"・追加 $added" else "") + (if (removed > 0) s"・削除 $removed" else "")
}

def validate(s: State): Option[String] = {
  val names = live(s).map(_.name.v.trim)
  if (names.exists(_.isEmpty)) Some("名前が空の選択肢があります")
  else if (names.exists(_.length > MaxName)) Some(s"名前は${MaxName}文字までです")
  else if (names.size > MaxOptions) Some(s"選択肢は${MaxOptions}個までです")
  else names.diff(names.distinct).headOption.map(n => s"「$n」が重なっています")
}

def save(s: State, props: Props): Unit = validate(s) match {
  case Some(e) => s.error := e
  case None =>
    val out = live(s).map(r => DbOption(r.id, r.name.v.trim, r.color.v))
    val removed = s.rows.v.count(_.removed.v)
    val ok =
      if (removed == 0) Future.successful(true)
      else Dialog.confirm(s"${removed}個の選択肢を削除します。${Db.optionRemovedNote(props.prop)}。保存しますか？", okLabel = "保存", danger = true)
    ok.foreach { yes =>
      if (yes) {
        props.onSave(out)
        props.onClose(())
      }
    }
}
</script>

<template>
  <Modal label="選択肢の編集" testid="options" :width="560" :title='"選択肢: " + props.prop.name' :onClose="_ => props.onClose(())">
    <div class="bar">
      <label class="all"><input type="checkbox" :checked="allPicked(s)" @change="pickAll(s, Dom.checked(event))" data-testid="opt-pick-all"> すべて</label>
      <button :disabled="picked(s).isEmpty" data-testid="opt-remove-picked" @click="removePicked(s)">選んだものを削除</button>
      <select :disabled="picked(s).isEmpty" title="選んだものの色" data-testid="opt-color-picked" @change="colorPicked(s, event)">
        <option value="">選んだものの色…</option>
        <option v-for="c in Db.Colors" :key="c" :value="c">{{ Db.ColorLabel(c) }}</option>
      </select>
      <span class="spacer"></span>
      <span class="muted small">{{ counts(s) }}</span>
    </div>
    <div class="list">
      <p v-if="s.rows.v.isEmpty" class="muted">選択肢がありません。下の欄から追加してください。</p>
      <div v-for="ri in s.rows.v.zipWithIndex" :key="ri._1.id" :class="rowClass(ri._1)" data-testid="opt-row">
        <input v-model="ri._1.picked" type="checkbox" title="選ぶ">
        <span :class='"dot c-" + ri._1.color.v'></span>
        <input v-model="ri._1.name" class="name" maxlength="100" :disabled="ri._1.removed.v" data-testid="opt-name">
        <select title="色" :disabled="ri._1.removed.v" @change="ri._1.color := Dom.value(event)">
          <option v-for="c in Db.Colors" :key="c" :value="c" :selected="c == ri._1.color.v">{{ Db.ColorLabel(c) }}</option>
        </select>
        <button type="button" class="ghost" title="上へ" @click="move(s, ri._2, -1)">↑</button>
        <button type="button" class="ghost" title="下へ" @click="move(s, ri._2, 1)">↓</button>
        <button type="button" class="ghost" data-testid="opt-remove" @click="toggleRemove(s, ri._1)">{{ removeLabel(ri._1) }}</button>
      </div>
    </div>
    <label class="col"><span>まとめて追加（1 行に 1 つ。表計算ソフトの列も貼り付けられます）</span>
      <textarea v-model="s.bulk" rows="4" placeholder="未着手&#10;進行中&#10;完了" data-testid="opt-bulk"></textarea>
    </label>
    <div class="acts">
      <button type="button" data-testid="opt-bulk-add" @click="addBulk(s)">＋ 追加</button>
      <span class="spacer"></span>
      <span v-if="s.error.v.nonEmpty" class="error" data-testid="opt-error">{{ s.error }}</span>
      <button type="button" @click="props.onClose(())">やめる</button>
      <button type="button" class="primary" data-testid="opt-save" @click="save(s, props)">保存</button>
    </div>
  </Modal>
</template>

<style scoped>
.bar { display: flex; align-items: center; gap: .4rem; font-size: .82rem; margin-bottom: .4rem; }
.all { display: flex; align-items: center; gap: .25rem; white-space: nowrap; }
.spacer { flex: 1; }
.list { display: flex; flex-direction: column; gap: .25rem; max-height: 46vh; overflow-y: auto; margin-bottom: .6rem; }
.row { display: flex; align-items: center; gap: .35rem; }
.row.removed .name { text-decoration: line-through; opacity: .5; }
.dot { width: .8rem; height: .8rem; border-radius: 3px; flex: none; }
.name { flex: 1; min-width: 0; }
.col { display: flex; flex-direction: column; gap: .3rem; font-size: .85rem; }
.col > span { font-size: .78rem; color: var(--muted); }
input:not([type=checkbox]), textarea, select { font: inherit; padding: .25rem .5rem; border: 1px solid var(--line); border-radius: 6px; background: var(--bg); color: inherit; }
.ghost { border: none; background: none; color: var(--muted); padding: 0 4px; white-space: nowrap; }
.acts { display: flex; align-items: center; gap: .4rem; margin-top: .5rem; }
.error { font-size: .8rem; }
</style>
