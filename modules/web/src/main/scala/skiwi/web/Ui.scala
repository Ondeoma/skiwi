package skiwi.web

import io.github.ondeoma.scalactive.components.ComponentManager.*
import org.scalajs.dom

import scala.scalajs.js

object Ui {

  /** Mac・iPhone・iPad（ショートカットの修飾キーが ⌘） */
  val isMac: Boolean = "Mac|iPhone|iPad".r.findFirstIn(dom.window.navigator.platform).isDefined

  /** 検索用の正規化: 全角/半角・大文字/小文字・カタカナ/ひらがなを区別しない */
  def normalizeForSearch(s: String): String =
    s.asInstanceOf[js.Dynamic].normalize("NFKC").asInstanceOf[String].toLowerCase.map(c =>
      if (c >= 'ァ' && c <= 'ヶ') (c - 0x60).toChar else c
    )

  /** クリップボードへコピーし、copied を key にして 1.5 秒後に戻す */
  def copy[K](text: String, copied: RV[Option[K]], key: K): Unit =
    dom.window.navigator.clipboard.writeText(text).`then`[Unit](_ => {
      copied := Some(key)
      dom.window.setTimeout(() => copied := None, 1500)
      ()
    })

  /** 日時の表示（2026/11/13 10:48） */
  def date(iso: String): String = sbirds.web.IsoDates.dateTime(iso)

  // いつ書かれたか（1 時間以内は「3分前」、それより前は個人設定の形式の日時）
  export sbirds.web.IsoDates.at

  /** 文字をファイルとして保存させる */
  def downloadText(filename: String, text: String, mime: String = "text/plain;charset=utf-8"): Unit =
    sbirds.web.Dom.download(new dom.Blob(js.Array(text), new dom.BlobPropertyBag { `type` = mime }), filename)

}
