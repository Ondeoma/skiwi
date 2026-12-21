import { domNodeView } from './nodeView'
import { guestContext, guestHref, onLinksChange, pageHref } from '../lib'
import { host } from '../ui/host'
import { h, setChildren } from '../ui/dom'

interface Item { id: string; parentId: string | null; position: string; title: string; icon: string | null; href: string }

const byOrder = (a: Item, b: Item) => (a.position !== b.position ? (a.position < b.position ? -1 : 1) : a.id < b.id ? -1 : a.id > b.id ? 1 : 0)

/** 見られるページ（ゲスト向けの表示では公開範囲のページ、ログイン中は開いているワークスペースのページ） */
function visiblePages(): Item[] {
  const g = guestContext()
  if (g) return [...g.pages.values()].map((p) => ({ ...p, href: guestHref(g.token, p) }))
  return (host()?.pages() ?? []).map((p) => ({ ...p, href: pageHref(p.workspaceId, p.id) }))
}

/** 子ページの一覧: このページの子ページ（depth 階層下まで）をページの並び順で出す */
export const ChildPagesView = domNodeView((c) => {
  const depth = () => Math.min(3, Math.max(1, Number(c.node().attrs.depth) || 1))
  const pageId = (): string | null => (c.editor.storage as unknown as { childPages?: { pageId: string | null } }).childPages?.pageId ?? null
  const select = h('select', { title: '表示する階層', 'data-testid': 'child-pages-depth', onchange: () => c.updateAttributes({ depth: Number(select.value) }) },
    h('option', { value: '1' }, '直下の子だけ'), h('option', { value: '2' }, '2階層下まで'), h('option', { value: '3' }, '3階層下まで'))
  const head = h('div', { class: 'child-pages-head', contenteditable: 'false' }, h('span', null, '子ページ'))
  const body = h('div', { contenteditable: 'false' })
  const dom = h('div', { class: 'child-pages', 'data-testid': 'child-pages' }, head, body)
  let drawn = ''

  const open = (e: MouseEvent, href: string) => {
    if (e.metaKey || e.ctrlKey || e.shiftKey || e.button !== 0) return // 新しいタブ
    e.preventDefault()
    host()?.navigate(href)
  }

  const refresh = () => {
    const pid = pageId()
    const all = visiblePages()
    const kids = new Map<string, Item[]>()
    for (const p of all) if (p.parentId) kids.set(p.parentId, [...(kids.get(p.parentId) ?? []), p])
    const max = depth()
    const list = (parent: string, level: number): HTMLElement | null => {
      const items = (kids.get(parent) ?? []).sort(byOrder)
      if (!items.length) return null
      return h('ul', null, items.map((p) => h('li', null,
        h('a', { href: p.href, 'data-testid': 'child-page', onclick: (e: MouseEvent) => open(e, p.href) },
          h('span', { class: 'cp-icon' }, p.icon ?? '📄'), p.title || '無題'),
        level < max ? list(p.id, level + 1) : null)))
    }
    const tree = pid ? list(pid, 1) : null
    // 変わっていなければ描き直さない（ほかの人の編集のたびに DOM を作り直さない）
    const key = `${pid}|${max}|${tree?.outerHTML ?? ''}`
    if (key === drawn) return
    drawn = key
    setChildren(body, tree ?? h('p', { class: 'child-pages-empty' }, pid ? '子ページはまだありません。' : '子ページの一覧（このページの子ページが表示されます）'))
  }
  const render = () => {
    dom.classList.toggle('selected', c.selected())
    select.value = String(depth())
    if (c.editor.isEditable) { if (!select.parentNode) head.append(select) } else select.remove()
    refresh()
  }
  const stopPages = host()?.onPagesChange?.(refresh)
  const stopLinks = onLinksChange(refresh)
  return { dom, render, destroy: () => { stopPages?.(); stopLinks() } }
})
