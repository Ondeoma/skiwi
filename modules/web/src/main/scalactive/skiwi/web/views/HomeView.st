<script lang="scala">
import sbirds.web.ApiError
import skiwi.web.{Dialog, Nav, Store}
import skiwi.web.parts.Loading

import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.util.{Failure, Success}

// ワークスペースがないときの最初の画面（あれば最初のワークスペースへ移る）.
// セッションの確認とワークスペースの読み込みが終わるまでは、読み込み中の表示だけを出す
// （ワークスペースへ移るときや、ログインへ移るとき（401）に「ありません」が一瞬出ないように）.
case class State(loading: RV[Boolean] = RV(true), error: RV[Option[String]] = RV(None), name: RV[String] = RV(""))

def initState() = State()

def mounted(s: State): Unit = load(s)

def load(s: State): Unit = {
  s.loading := true
  s.error := None
  Store.init().onComplete {
    case Success(_) =>
      Store.workspaces.v.headOption match {
        case Some(w) => Router.replace(s"/w/${w.id}")
        case None => s.loading := false
      }
    // ログイン画面へ移る途中. 読み込み中のままにする
    case Failure(ApiError(401, _)) => ()
    case Failure(e) =>
      s.error := Some(Option(e.getMessage).filter(_.nonEmpty).getOrElse("読み込めませんでした"))
      s.loading := false
  }
}

def create(s: State): Unit = {
  val n = s.name.v.trim
  if (n.nonEmpty) Store.createWorkspace(n).map(w => Nav.go(s"/w/${w.id}")).recover { case e => Dialog.alertError("作成できませんでした", e) }
}
</script>

<template>
  <Loading v-if="s.loading.v" :full="true" />
  <main v-else-if="s.error.v.isDefined" style="max-width: 28rem; margin: 20vh auto; padding: 0 1rem">
    <h1>読み込めませんでした</h1>
    <p class="muted">{{ s.error.v.getOrElse("") }}</p>
    <button @click="load(s)">もう一度読み込む</button>
  </main>
  <main v-else style="max-width: 28rem; margin: 20vh auto; padding: 0 1rem">
    <h1>ようこそ</h1>
    <p>参加しているワークスペースがありません。最初のワークスペースを作成してください。</p>
    <form style="display: flex; gap: .5rem" @submit.prevent="create(s)">
      <input v-model="s.name" placeholder="ワークスペース名" style="flex: 1; padding: .3rem .6rem">
      <button type="submit">作成</button>
    </form>
  </main>
</template>
