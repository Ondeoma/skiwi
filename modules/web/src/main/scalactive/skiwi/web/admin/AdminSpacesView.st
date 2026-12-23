<script lang="scala">
import skiwi.shared.Titles
import skiwi.web.dialogs.{BackupDialog, ShareDialog}

// 管理者: すべてのワークスペースの名前と共有の設定（共有されていないものも. ページの中身は出さない）。
/** 共有の設定を開いている相手（kind: page / workspace） */
case class Target(kind: String, id: String, title: String)

case class State(rows: AsyncState[List[AdminWorkspace]],
                 q: RV[String] = RV(""),
                 hiddenOnly: RV[Boolean] = RV(false),
                 sharing: RV[Option[Target]] = RV(None),
                 backup: RV[Option[AdminWorkspace]] = RV(None),
                 // 個別の共有設定があるページを開いているワークスペース
                 open: RV[Option[String]] = RV(None),
                 pages: RV[Option[List[AdminPage]]] = RV(None),
                 error: RV[String] = RV(""),
                 latest: LatestFn = useLatest())

def initState() = State(useAsync(AdminApi.workspaces()))

def rows(s: State): List[AdminWorkspace] = {
  val q = s.q.v.trim.toLowerCase
  s.rows.getOrElse(Nil).filter(w =>
    (!s.hiddenOnly.v || !w.visible) && (q.isEmpty || w.name.toLowerCase.contains(q) || w.createdBy.exists(_.toLowerCase.contains(q)))
  )
}

def access(w: AdminWorkspace): String = {
  val all = w.defaultRole.map(r => if (r == "edit") "全員が編集" else "全員が閲覧")
  val some = List(Option.when(w.people > 0)(s"${w.people}人"), Option.when(w.groups > 0)(s"${w.groups}グループ")).flatten
  (all.toList ++ some).mkString("・")
}

def loadPages(s: State, id: String): Unit = {
  s.error := ""
  s.latest(AdminApi.restrictedPages(id)).onComplete {
    case scala.util.Success(ps) => s.pages := Some(ps)
    case scala.util.Failure(e) => s.error := e.getMessage
  }(scala.scalajs.concurrent.JSExecutionContext.queue)
}

def toggle(s: State, w: AdminWorkspace): Unit = {
  s.pages := None
  if (s.open.v.contains(w.id)) s.open := None
  else {
    s.open := Some(w.id)
    loadPages(s, w.id)
  }
}

def closed(s: State): Unit = {
  s.sharing := None
  s.rows.reload()
  s.open.v.foreach(loadPages(s, _))
}
</script>

<template>
  <main class="wrap">
    <AdminTabs current="/admin/workspaces" />
    <h1>ワークスペース</h1>
    <p class="muted">あなたに共有されていないものも含めた一覧です。ここでは名前と共有の設定だけを扱います。中身を見るには「共有の設定」で自分を加えてください（変更は監査ログに残ります）。</p>
    <div class="filter">
      <input v-model="s.q" type="search" placeholder="名前・作成者で絞り込み" aria-label="名前・作成者で絞り込み" data-testid="admin-ws-q">
      <label><input v-model="s.hiddenOnly" type="checkbox"> 自分に共有されていないものだけ</label>
    </div>
    <p v-if="s.rows.failed" class="error">{{ s.rows.errorMessage }}</p>
    <p v-if="s.error.v.nonEmpty" class="error">{{ s.error }}</p>
    <p v-if="!s.rows.ready.v && !s.rows.failed.v" class="muted">読み込み中…</p>
    <p v-else-if="rows(s).isEmpty" class="muted">当てはまるワークスペースはありません。</p>
    <ul v-else class="list" data-testid="admin-workspaces-list">
      <li v-for="w in rows(s)" :key="w.id" data-testid="admin-ws">
        <div class="row">
          <div class="info">
            <b>{{ w.name }}</b>
            <span v-if="!w.visible" class="badge">自分には見えない</span>
            <span v-if='w.editors == 0 && !w.defaultRole.contains("edit")' class="badge warn">編集できる人がいない</span>
            <div class="muted small">{{ if (access(w).isEmpty) "共有なし" else access(w) }}<template v-if="w.createdBy.isDefined"> ／ 作成: {{ w.createdBy.getOrElse("") }}</template></div>
          </div>
          <div class="acts">
            <button v-if="w.restrictedPages > 0" :aria-expanded="s.open.v.contains(w.id).toString" data-testid="admin-ws-pages" @click="toggle(s, w)">{{ if (s.open.v.contains(w.id)) "▾" else "▸" }} 個別設定のページ {{ w.restrictedPages }}</button>
            <button @click="s.backup := Some(w)">💾 バックアップ</button>
            <button data-testid="admin-ws-share" @click='s.sharing := Some(Target("workspace", w.id, w.name))'>👥 共有の設定</button>
          </div>
        </div>
        <div v-if="s.open.v.contains(w.id)" class="pages">
          <p v-if="s.pages.v.isEmpty" class="muted small">読み込み中…</p>
          <div v-for="p in s.pages.v.getOrElse(Nil)" :key="p.id" class="page">
            <span class="info">{{ p.icon.getOrElse("📄") }} {{ Titles.display(p.title) }} <span class="muted small">{{ if (p.inherit) "引き継いだ上で" else "引き継がず" }} {{ p.entries }} 件を設定</span></span>
            <button data-testid="admin-page-share" @click='s.sharing := Some(Target("page", p.id, p.title))'>共有の設定</button>
          </div>
        </div>
      </li>
    </ul>
    <ShareDialog v-if="s.sharing.v.isDefined" :kind='s.sharing.v.fold("workspace")(_.kind)' :targetId='s.sharing.v.fold("")(_.id)' :title='s.sharing.v.fold("")(_.title)' :admin="true" :onClose="_ => closed(s)" />
    <BackupDialog v-if="s.backup.v.isDefined" :wid='s.backup.v.fold("")(_.id)' :name='s.backup.v.fold("")(_.name)' :onClose="_ => s.backup := None" />
  </main>
</template>

<style scoped>
.wrap { max-width: 1100px; margin: 0 auto; padding: 1.5rem; }
h1 { font-size: 1.4rem; }
.filter { display: flex; flex-wrap: wrap; gap: .6rem 1rem; align-items: center; margin: 1rem 0; }
.filter input[type=search] { flex: 1 1 16rem; max-width: 24rem; padding: .4rem .6rem; border: 1px solid var(--line); border-radius: 6px; background: var(--bg); color: inherit; font: inherit; }
.list { list-style: none; margin: 0; padding: 0; border-top: 1px solid var(--line); }
.list li { border-bottom: 1px solid var(--line); padding: .6rem 0; }
.row, .page { display: flex; flex-wrap: wrap; gap: .4rem .8rem; align-items: center; }
.info { flex: 1 1 16rem; min-width: 0; overflow-wrap: anywhere; }
.acts { display: flex; flex-wrap: wrap; gap: .4rem; }
.pages { margin: .5rem 0 0 1rem; padding-left: .8rem; border-left: 2px solid var(--line); }
.page { padding: .3rem 0; }
.small { font-size: .82rem; }
.badge { margin-left: .4rem; font-size: .72rem; color: var(--muted); border: 1px solid var(--line); border-radius: 4px; padding: 0 5px; white-space: nowrap; }
.badge.warn { color: var(--danger); border-color: var(--danger); }
@media (max-width: 640px) { .wrap { padding: 1rem; } }
</style>
