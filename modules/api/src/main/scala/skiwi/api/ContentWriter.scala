package skiwi.api

import cats.effect.*
import io.circe.Json
import io.circe.syntax.*
import sbirds.shared.MarkdownParse
import skiwi.db.DocStore
import skiwi.ydoc.YEdit

import java.util.UUID
import scala.concurrent.duration.*

/** 本文の書き換えの結果. old: 変える前のブロック、blocks: 変えた後のブロック、from・until: 置き換えた範囲. */
final case class ContentWritten(old: Vector[Json], blocks: Vector[Json], from: Int, until: Int) {
  def changed: Boolean = blocks != old
}

/** 本文の書き換えの失敗. Unreadable: 今の本文（Yjs）を読めない、Range: 置き換える範囲を決められない（理由）. */
enum ContentWriteError {
  case Unreadable(message: String)
  case Range(message: String)
}

/**
 * サーバーで本文を書き換える（API・MCP・取り込み）. Yjs の状態を読み、変えるブロックだけの update を作って、
 * 開いている人にもそのまま届け（inject: Collab.injectUpdate）、本文を保存する. 消すものがあれば、変える前の本文を版として残せる.
 */
final class ContentWriter(docs: DocStore, inject: (UUID, Array[Byte]) => IO[Long]) {

  /** Yjs の状態の読み込みにかけてよい時間 */
  private val LoadTimeout = 10.seconds

  def doc(blocks: Vector[Json]): Json = Json.obj("type" -> "doc".asJson, "content" -> Json.fromValues(blocks))

  /**
   * range: 今の本文のブロックから、置き換える範囲（最上位のブロックの番号. until は含まない）を決める.
   * beforeLabel: 変える前の本文を残す版の名前（None なら残さない）. 本文が変わらなければ、何も書かない.
   */
  def write(pageId: UUID,
            by: UUID,
            newBlocks: Vector[Json],
            beforeLabel: Option[String])(range: Vector[Json] => Either[String, (Int, Int)])
    : IO[Either[ContentWriteError, ContentWritten]] =
    docs.load(pageId).flatMap { parts =>
      // Yjs の状態を読む（CPU を使うので、計算用のスレッドを長く占めないよう別のスレッドで）。
      // 細工した update で読み込みが終わらないことがあるので、時間で打ち切る（YState は割り込みを見てやめる）
      IO.interruptible(YEdit.load(parts.snapshots.map(_._2) ++ parts.updates.map(_._2)))
        .timeoutTo(
          LoadTimeout,
          IO.raiseError(new java.util.concurrent.TimeoutException(s"${LoadTimeout.toSeconds} 秒以内に読み終わりませんでした"))
        ).attempt
    }.flatMap {
      case Left(e) => IO.pure(Left(ContentWriteError.Unreadable(s"本文を読めませんでした: ${e.getMessage}")))
      case Right(state) =>
        val old = state.json
        range(old) match {
          case Left(m) => IO.pure(Left(ContentWriteError.Range(m)))
          case Right((from, until)) =>
            val blocks = old.patch(from, newBlocks, until - from)
            val written = ContentWritten(old, blocks, from, until)
            if !written.changed then IO.pure(Right(written))
            else {
              val update = YEdit.replace(state, from, until, newBlocks.flatMap(_.asObject))
              val before =
                beforeLabel.filter(_ => until > from).map(l => (doc(old), MarkdownParse.plainText(old), l))
              inject(pageId, update) *>
                docs.saveServerEdit(pageId, update, doc(blocks), MarkdownParse.plainText(blocks), by, before)
                  .as(Right(written))
            }
        }
    }
}
