package skiwi.db

import sbirds.db.*
import cats.effect.*
import doobie.*

/**
 * すべての永続化操作の入口（各メソッドは1トランザクションで実行される）。
 * 中身は扱う対象ごとのストア（UserStore・SessionStore・AccessStore・WorkspaceStore・PageStore・TrashStore・
 * PageInfoStore・AppearanceStore・PageMoveStore）に分けてあり、ここではまとめるだけ。
 */
final class Store(xa: Transactor[IO])
  extends TxStore(xa)
  with UserStore
  with SessionStore
  with AccessStore
  with WorkspaceStore
  with PageStore
  with TrashStore
  with PageInfoStore
  with AppearanceStore
  with PageMoveStore
