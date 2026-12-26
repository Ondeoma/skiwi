import type { Editor } from '@tiptap/core'
import type { Node as PMNode } from '@tiptap/pm/model'
import { CellSelection } from '@tiptap/pm/tables'

export interface ContextMenus {
  /** 表のメニューを開く（カーソルはセルの中に移してある） */
  table: (at: { x: number; y: number }) => void
  /** ブロックのメニューを開く */
  block: (node: PMNode, pos: number, at: { x: number; y: number }) => void
}

/** 中に自分の操作（入力欄・右クリックのメニューなど）を持つブロック。中では横取りしない */
const OWN_MENU = ['databaseBlock', 'whiteboard']

/**
 * 右クリックで、その場所のパーツのメニューを開く（表・パネル・画像・図など）。
 * ふつうの文章・リンク・入力欄の上、Shift を押しながら、指での長押しでは、ブラウザのメニューのままにする。
 * 戻り値で片付ける
 */
export function contextMenus(editor: Editor, area: HTMLElement, menus: ContextMenus): () => void {
  const { view } = editor

  /** el を含むセル（td/th）。本文の外・ノードビューの中だけの表（同期ブロックなど）は除く */
  function cellAt(el: Element): { el: HTMLElement; pos: number } | null {
    const cell = el.closest<HTMLElement>('td, th')
    if (!cell || !view.dom.contains(cell)) return null
    const pos = view.posAtDOM(cell, 0) - 1
    const node = pos >= 0 ? editor.state.doc.nodeAt(pos) : null
    return node && ['tableCell', 'tableHeader'].includes(node.type.name) && view.nodeDOM(pos) === cell ? { el: cell, pos } : null
  }

  /** メニューを持つブロック: 中に文章を持たないもの（画像・図など）、パネル、段組みなどの操作の帯 */
  function blockAt(el: Element): { node: PMNode; pos: number } | null {
    for (let e: Element | null = el; e && e !== view.dom; e = e.parentElement) {
      const desc: { node?: PMNode; posBefore: number; dom: Node } | undefined = (e as { pmViewDesc?: { node?: PMNode; posBefore: number; dom: Node } }).pmViewDesc
      const node = desc?.node
      if (!desc || !node || desc.dom !== e || node.isText || node.isInline) continue
      if (OWN_MENU.includes(node.type.name)) return null
      if (node.isAtom || node.type.name === 'panel') return { node, pos: desc.posBefore }
      // 文章を持つブロックは、文章の外（操作の帯）だけ
      const inBar = el.closest('[contenteditable="false"]')
      if (inBar && e.contains(inBar) && e.hasAttribute('data-node-view-wrapper')) return { node, pos: desc.posBefore }
    }
    return null
  }

  /** ブラウザのメニューのままにするか */
  const native = (e: MouseEvent, el: Element) =>
    !editor.isEditable || e.defaultPrevented || e.shiftKey || (e as PointerEvent).pointerType === 'touch' ||
    !view.dom.contains(el) || !!el.closest('input, textarea, select')

  /** 右ボタンで押したとき、選んである複数のセルや文字の選択が変わらないようにする */
  function onDown(e: MouseEvent) {
    const el = e.target as Element
    if ((e.button === 2 || (e.button === 0 && e.ctrlKey)) && !native(e, el) && cellAt(el)) e.preventDefault()
  }

  function onMenu(e: MouseEvent) {
    const el = e.target as Element
    if (native(e, el)) return
    const at = { x: e.clientX, y: e.clientY }
    const cell = cellAt(el)
    if (cell) {
      e.preventDefault()
      const sel = editor.state.selection
      let selected = false
      if (sel instanceof CellSelection) sel.forEachCell((_, pos) => { if (pos === cell.pos) selected = true })
      // 選んであるセルの上なら、その選択のまま（まとめて色を付ける・結合する）
      if (!selected) {
        const size = editor.state.doc.nodeAt(cell.pos)!.nodeSize
        const p = view.posAtCoords({ left: at.x, top: at.y })?.pos ?? cell.pos + 1
        editor.commands.setTextSelection(Math.max(cell.pos + 1, Math.min(p, cell.pos + size - 1)))
      }
      view.focus()
      menus.table(at)
      return
    }
    if (el.closest('a[href]')) return
    const b = blockAt(el)
    if (!b) return
    e.preventDefault()
    menus.block(b.node, b.pos, at)
  }

  area.addEventListener('mousedown', onDown, true)
  area.addEventListener('contextmenu', onMenu)
  return () => {
    area.removeEventListener('mousedown', onDown, true)
    area.removeEventListener('contextmenu', onMenu)
  }
}
