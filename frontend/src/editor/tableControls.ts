import type { Editor } from '@tiptap/core'
import { CellSelection, selectedRect, type TableMap } from '@tiptap/pm/tables'
import type { Node as PMNode } from '@tiptap/pm/model'
import { confirmDialog } from '../ui/dialog'
import { COLORS, onDismiss, type ColorId } from '../lib'
import { h, setChildren } from '../ui/dom'

type Chain = ReturnType<Editor['chain']>

/** 操作の結果を表の絵で示す（色の付いた所が、増える・消える・対象になる所） */
const ICONS = {
  rowAbove: '<rect class="on" x="2" y="2" width="12" height="4"/><path d="M2 8.5h12v5H2zM8 8.5v5"/>',
  rowBelow: '<rect class="on" x="2" y="10" width="12" height="4"/><path d="M2 2.5h12v5H2zM8 2.5v5"/>',
  rowDelete: '<rect class="del" x="2" y="6" width="12" height="4"/><path d="M2 4V2.5h12V4M2 12v1.5h12V12"/>',
  colLeft: '<rect class="on" x="2" y="2" width="4" height="12"/><path d="M8.5 2h5v12h-5zM8.5 8h5"/>',
  colRight: '<rect class="on" x="10" y="2" width="4" height="12"/><path d="M2.5 2h5v12h-5zM2.5 8h5"/>',
  colDelete: '<rect class="del" x="6" y="2" width="4" height="12"/><path d="M4 2H2.5v12H4M12 2h1.5v12H12"/>',
  merge: '<rect class="on" x="2.5" y="5" width="11" height="6"/><path d="M2.5 2.5h11v11h-11z"/>',
  split: '<path d="M2.5 2.5h11v11h-11zM8 2.5v11M2.5 8h11"/>',
  headRow: '<rect class="on" x="2.5" y="2.5" width="11" height="4"/><path d="M2.5 2.5h11v11h-11zM8 6.5v7M2.5 10h11"/>',
  headCol: '<rect class="on" x="2.5" y="2.5" width="4" height="11"/><path d="M2.5 2.5h11v11h-11zM6.5 8h7M10 2.5v11"/>',
}
const icon = (name: keyof typeof ICONS) => h('span', { class: 'ti', innerHTML: `<svg viewBox="0 0 16 16" width="16" height="16" aria-hidden="true">${ICONS[name]}</svg>` })

/** 先頭の行・列が、すべて見出しのセルか */
function headers(table: PMNode, map: TableMap) {
  const head = (row: number, col: number) => table.nodeAt(map.map[row * map.width + col])?.type.name === 'tableHeader'
  return {
    row: Array.from({ length: map.width }, (_, c) => head(0, c)).every(Boolean),
    col: Array.from({ length: map.height }, (_, r) => head(r, 0)).every(Boolean),
  }
}

/**
 * 表の操作。カーソルが表の中にあるとき、表の左側の余白（本文と重ならない位置）に小さなボタンを出し、
 * クリックで操作メニューを開く。container は位置計算の基準（position: relative の要素）で、ボタンとメニューもここに置く。
 * openAt で、カーソルのある表のメニューを画面の位置に開く（右クリック）。stop で片付ける
 */
export function tableControls(editor: Editor, container: HTMLElement): { openAt: (at: { x: number; y: number }) => void; stop: () => void } {
  let open = false
  /** メニューの位置（container から） */
  let at = { left: 0, top: 0 }
  let cellColor: string | null = null
  let pos: { left: number; top: number } | null = null

  const btn = h('button', {
    class: 'table-handle', title: '表の操作', 'data-testid': 'table-handle',
    onmousedown: (e: Event) => e.preventDefault(),
    onclick: () => {
      if (open) { open = false; draw(); return }
      const r = btn.getBoundingClientRect()
      openAt({ x: r.left, y: r.bottom + 4 })
    },
  }, '⋮')
  const menu = h('div', { class: 'menu-list table-menu', role: 'menu', 'data-testid': 'table-menu', onmousedown: (e: Event) => e.preventDefault() })

  /** 選択位置のセル（td/th）と表のDOM。表の外なら null。 */
  function current(): { cell: HTMLElement; table: HTMLElement; attrs: Record<string, unknown> } | null {
    const { state, view } = editor
    const $from = state.selection.$from
    for (let d = $from.depth; d > 0; d--) {
      const n = $from.node(d)
      if (n.type.name === 'tableCell' || n.type.name === 'tableHeader') {
        const cell = view.nodeDOM($from.before(d)) as HTMLElement | null
        const table = (cell?.closest('.tableWrapper') ?? cell?.closest('table')) as HTMLElement | null
        return cell && table ? { cell, table, attrs: n.attrs } : null
      }
    }
    return null
  }

  function update() {
    if (editor.isDestroyed) return
    const c = editor.isEditable ? current() : null
    if (!c) { pos = null; open = false; draw(); return }
    const base = container.getBoundingClientRect()
    const t = c.table.getBoundingClientRect()
    const r = c.cell.getBoundingClientRect()
    // 表の左外側・現在の行の高さに置く
    pos = { left: t.left - base.left - 28, top: r.top - base.top + Math.min(6, Math.max(0, r.height / 2 - 11)) }
    cellColor = (c.attrs.backgroundColor as string | null) ?? null
    draw()
  }

  function run(f: (c: Chain) => Chain) { f(editor.chain().focus()).run() }
  function setColor(c: ColorId | null) {
    run((ch) => ch.setCellAttribute('backgroundColor', c))
    cellColor = c
    draw()
  }
  async function deleteTable() {
    open = false
    draw()
    if (await confirmDialog('表を削除しますか？', { okLabel: '削除', danger: true })) editor.chain().focus().deleteTable().run()
  }

  const item = (ic: keyof typeof ICONS, label: string, testid: string, onclick: () => void, o: { danger?: boolean; checked?: boolean; disabled?: string } = {}) =>
    h('button', {
      class: o.danger ? 'danger' : undefined, role: o.checked === undefined ? 'menuitem' : 'menuitemcheckbox', 'data-testid': testid,
      'aria-checked': o.checked === undefined ? undefined : String(o.checked), disabled: !!o.disabled, title: o.disabled, onclick,
    }, icon(ic), label, o.checked && h('span', { class: 'arrow' }, '✓'))
  const sub = (label: string) => h('p', { class: 'sub' }, label)
  /** 消す・結合する操作のあとは、対象が変わるので閉じる（追加・色・見出しは続けて押せるよう開いたまま） */
  const last = (f: (c: Chain) => Chain) => () => { open = false; run(f); draw() }

  /** 前に描いたメニューの状態（変わったときだけ描き直す。描き直すとクリック中のボタンが消えるため） */
  let drawn = ''
  function drawMenu() {
    const rect = selectedRect(editor.state)
    const rows = rect.bottom - rect.top
    const cols = rect.right - rect.left
    const multi = editor.state.selection instanceof CellSelection && editor.state.selection.ranges.length > 1
    const head = headers(rect.table, rect.map)
    const canSplit = !multi && editor.can().splitCell()
    const canMerge = multi && editor.can().mergeCells()
    const sig = [cellColor, rows, cols, multi, head.row, head.col, canSplit, canMerge].join('|')
    if (sig === drawn && menu.childElementCount) return
    drawn = sig
    /** 複数の行・列にかかる選択では、いくつ消えるかを書く */
    const n = (count: number, unit: string) => (multi && count > 1 ? `選んだ${count}${unit}` : unit)
    setChildren(menu,
      sub('行'),
      item('rowAbove', '上に行を追加', 'table-row-above', () => run((c) => c.addRowBefore())),
      item('rowBelow', '下に行を追加', 'table-row-below', () => run((c) => c.addRowAfter())),
      item('rowDelete', `${n(rows, '行')}を削除`, 'table-row-delete', last((c) => c.deleteRow()), { danger: true }),
      h('hr'),
      sub('列'),
      item('colLeft', '左に列を追加', 'table-col-left', () => run((c) => c.addColumnBefore())),
      item('colRight', '右に列を追加', 'table-col-right', () => run((c) => c.addColumnAfter())),
      item('colDelete', `${n(cols, '列')}を削除`, 'table-col-delete', last((c) => c.deleteColumn()), { danger: true }),
      h('hr'),
      sub(multi ? '選んだセルの背景の色' : 'セルの背景の色'),
      h('div', { class: 'colors' },
        h('button', { class: `swatch none${!cellColor ? ' on' : ''}`, title: 'なし', 'data-testid': 'cell-color-none', onclick: () => setColor(null) }, '∅'),
        COLORS.map((c) => h('button', { class: `swatch${cellColor === c.id ? ' on' : ''}`, 'data-color': c.id, title: c.label, 'data-testid': `cell-color-${c.id}`, onclick: () => setColor(c.id) }))),
      canSplit
        ? item('split', 'セルの結合を解除', 'table-split', last((c) => c.splitCell()))
        : item('merge', '選んだセルを結合', 'table-merge', last((c) => c.mergeCells()), { disabled: canMerge ? undefined : '複数のセルをドラッグで選ぶと結合できます' }),
      h('hr'),
      sub('表'),
      item('headRow', '先頭の行を見出しにする', 'table-head-row', () => run((c) => c.toggleHeaderRow()), { checked: head.row }),
      item('headCol', '先頭の列を見出しにする', 'table-head-col', () => run((c) => c.toggleHeaderColumn()), { checked: head.col }),
      h('button', { class: 'danger', role: 'menuitem', 'data-testid': 'table-delete', onclick: () => void deleteTable() }, h('span', { class: 'ti' }, '🗑'), '表を削除…'))
  }

  function draw() {
    if (!pos) { btn.remove(); menu.remove(); return }
    btn.style.left = `${pos.left}px`
    btn.style.top = `${pos.top}px`
    btn.classList.toggle('on', open)
    if (!btn.parentNode) container.append(btn)
    if (open) {
      menu.style.left = `${at.left}px`
      menu.style.top = `${at.top}px`
      drawMenu()
      if (!menu.parentNode) container.append(menu)
    } else menu.remove()
  }

  function openAt(p: { x: number; y: number }) {
    update()
    if (!pos) return
    open = true
    const base = container.getBoundingClientRect()
    at = { left: p.x - base.left, top: p.y - base.top }
    draw()
    // 画面の右・下にはみ出すなら、収まる位置へずらす
    const r = menu.getBoundingClientRect()
    at.left -= Math.max(0, Math.min(r.right - window.innerWidth + 8, r.left - 8))
    at.top -= Math.max(0, Math.min(r.bottom - window.innerHeight + 8, r.top - 8))
    draw()
  }

  const stopDismiss = onDismiss((t) => !open || menu.contains(t) || btn.contains(t), () => { open = false; draw() }, {
    escape: () => { if (open) { open = false; draw(); editor.commands.focus() } },
  })
  editor.on('selectionUpdate', update)
  editor.on('update', update)
  editor.on('transaction', update)
  window.addEventListener('resize', update)
  update()
  const stop = () => {
    stopDismiss()
    editor.off('selectionUpdate', update)
    editor.off('update', update)
    editor.off('transaction', update)
    window.removeEventListener('resize', update)
    btn.remove()
    menu.remove()
  }
  return { openAt, stop }
}
