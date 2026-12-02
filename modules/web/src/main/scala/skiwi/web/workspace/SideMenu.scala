package skiwi.web.workspace

import io.github.ondeoma.scalactive.components.ComponentManager.*
import org.scalajs.dom
import skiwi.web.Prefs

import scala.scalajs.js

/**
 * サイドメニューの開閉と幅. 広い画面では横に置き、開閉と幅をこのブラウザに保存する（幅は右端の境界をドラッグして変える）.
 * 狭い画面（スマートフォンなど）では閉じた状態から始め、狭くなったときも閉じる（保存はしない. 幅も固定）.
 */
object SideMenu {

  private val Key = "skiwi.sideOpen"
  private val WidthKey = "skiwi.sideWidth"
  private val mq = dom.window.matchMedia("(max-width: 768px)")

  val DefaultWidth = 290
  private val MinWidth = 200
  private val MaxWidth = 640

  val narrow: RV[Boolean] = RV(mq.matches)
  val open: RV[Boolean] = RV(if (mq.matches) false else !Prefs.get(Key).contains("0"))

  /** 幅（px） */
  val width: RV[Int] = RV(Prefs.get(WidthKey).flatMap(_.toIntOption).fold(DefaultWidth)(clamp))

  /** 境界をドラッグしている間（開閉のアニメーションを止める） */
  val resizing: RV[Boolean] = RV(false)

  mq.addEventListener(
    "change",
    (_: dom.Event) => {
      narrow := mq.matches
      if (mq.matches) open := false
    }
  )

  open.addWatcher(_ => if (!narrow.v) Prefs.set(Key, if (open.v) "1" else "0"))

  def toggle(): Unit = open := !open.v

  /** 本文の場所が残るよう、画面の幅の 6 割までにする */
  private def clamp(w: Int): Int =
    math.max(MinWidth, math.min(math.min(MaxWidth, (dom.window.innerWidth * 0.6).toInt), w))

  private def setWidth(w: Int): Unit = {
    width := clamp(w)
    Prefs.set(WidthKey, width.v.toString)
  }

  /** 境界のドラッグ（マウス・タッチ・ペン）. 押したところからの移動の分だけ幅を変え、離したときに保存する */
  def startResize(e: dom.Event): Unit = {
    val pe = e.asInstanceOf[dom.PointerEvent]
    if (pe.button == 0) {
      pe.preventDefault()
      val x0 = pe.clientX
      val w0 = width.v
      val body = dom.document.body.style
      resizing := true
      body.setProperty("cursor", "col-resize")
      body.setProperty("user-select", "none")
      lazy val move: js.Function1[dom.PointerEvent, Unit] = (ev: dom.PointerEvent) =>
        width := clamp((w0 + ev.clientX - x0).toInt)
      lazy val up: js.Function1[dom.PointerEvent, Unit] = (_: dom.PointerEvent) => {
        dom.window.removeEventListener("pointermove", move)
        dom.window.removeEventListener("pointerup", up)
        dom.window.removeEventListener("pointercancel", up)
        body.removeProperty("cursor")
        body.removeProperty("user-select")
        resizing := false
        setWidth(width.v)
      }
      dom.window.addEventListener("pointermove", move)
      dom.window.addEventListener("pointerup", up)
      dom.window.addEventListener("pointercancel", up)
    }
  }

  /** キーボードでの幅の変更（← → で 16px、Shift と一緒なら 64px ずつ. Home で元の幅） */
  def resizeKey(e: dom.Event): Unit = {
    val ke = e.asInstanceOf[dom.KeyboardEvent]
    val step = if (ke.shiftKey) 64 else 16
    ke.key match {
      case "ArrowLeft" => ke.preventDefault(); setWidth(width.v - step)
      case "ArrowRight" => ke.preventDefault(); setWidth(width.v + step)
      case "Home" => ke.preventDefault(); resetWidth()
      case _ =>
    }
  }

  /** 元の幅に戻す（境界のダブルクリック・Home） */
  def resetWidth(): Unit = {
    width := DefaultWidth
    Prefs.remove(WidthKey)
  }

}
