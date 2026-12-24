<script lang="scala">
import skiwi.web.{Nav, Store}
import org.scalajs.dom
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// 管理画面の上のタブ（current は今の画面のパス）
case class Props(current: String)

case class Tab(path: String, label: String, testid: String)

val tabs: List[Tab] = List(
  Tab("/admin/workspaces", "🗂 ワークスペース", "admin-workspaces"),
  Tab("/admin/shares", "🌐 公開中のページ", "admin-shares-tab"),
  Tab("/admin/integrations", "🔗 外部連携", "admin-integrations"),
  Tab("/admin/agents", "🤖 エージェント", "admin-agents"),
  Tab("/admin/audit", "📋 監査ログ", "admin-audit"),
)

case class State(nav: ElementRef[dom.HTMLElement] = ElementRef())

def initState() = State()

def mounted(s: State, props: Props): Unit = {
  // 管理画面を直接開いたときも、ログインしている人を読んでおく（「自分を加える」に要る）
  if (Store.me.v.isEmpty) Store.init()
  // 狭い画面でも、今のタブが見えるところまで横に動かす
  nextTick().foreach(_ =>
    for { n <- s.nav; a <- Option(n.querySelector("a.on").asInstanceOf[dom.HTMLElement]) }
      n.scrollLeft = a.offsetLeft - (n.clientWidth - a.offsetWidth) / 2.0
  )
}
</script>

<template>
  <div class="admin-head">
    <p class="crumb"><a href="/" @click='Nav.link(event, "/")'>← 戻る</a> <b>🛠 管理</b></p>
    <nav ref="s.nav" aria-label="管理">
      <a v-for="t in tabs" :key="t.path" :href="t.path" :data-testid="t.testid" :class='if (t.path == props.current) "on" else ""'
        :aria-current='if (t.path == props.current) "page" else "false"' @click="Nav.link(event, t.path)">{{ t.label }}</a>
    </nav>
  </div>
</template>

<style scoped>
.crumb { margin: 0 0 .6rem; }
.crumb a { margin-right: .8rem; }
nav { position: relative; display: flex; gap: .2rem; overflow-x: auto; border-bottom: 1px solid var(--line); margin-bottom: 1rem; }
nav a { flex: none; padding: .45rem .8rem; color: var(--muted); text-decoration: none; border-bottom: 2px solid transparent; white-space: nowrap; font-size: .9rem; }
nav a:hover { background: var(--hover); }
nav a.on { color: var(--accent); border-bottom-color: var(--accent); font-weight: 600; }
</style>
