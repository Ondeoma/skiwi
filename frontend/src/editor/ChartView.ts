import type { Node as PMNode } from '@tiptap/pm/model'
import { domNodeView } from './nodeView'
import { onThemeChange } from '../lib'
import { h, setChildren } from '../ui/dom'
import { CHART_TYPES, drawChart, isHexColor, parseList, toData, type ChartConfig } from './chartDraw'

const newId = () => (crypto.randomUUID ? crypto.randomUUID() : `${Date.now()}-${Math.random().toString(16).slice(2)}`)

/** 表の中身（行ごとのセルの文字） */
function tableRows(table: PMNode): string[][] {
  const rows: string[][] = []
  table.forEach((row) => {
    const cells: string[] = []
    row.forEach((cell) => {
      // 結合したセルは、結合した数だけ同じ文字を並べる（列の番号をずらさないため）
      const span = Math.max(1, Number(cell.attrs.colspan) || 1)
      for (let i = 0; i < span; i++) cells.push(cell.textContent.trim())
    })
    rows.push(cells)
  })
  return rows
}

interface Found { node: PMNode; pos: number }

/** ページの表（位置の順） */
function tables(doc: PMNode): Found[] {
  const out: Found[] = []
  doc.descendants((node, pos) => {
    if (node.type.name === 'table') { out.push({ node, pos }); return false }
    return true
  })
  return out
}

function config(a: Record<string, unknown>): ChartConfig {
  const type = CHART_TYPES.some((t) => t.id === a.type) ? (a.type as ChartConfig['type']) : 'pie'
  const legend = ['auto', 'top', 'bottom', 'left', 'right', 'none'].includes(String(a.legend)) ? (a.legend as ChartConfig['legend']) : 'auto'
  return {
    type,
    title: String(a.title ?? ''),
    xLabel: String(a.xLabel ?? ''),
    yLabel: String(a.yLabel ?? ''),
    height: Math.min(1200, Math.max(120, Number(a.height) || 350)),
    labelColumn: Math.max(0, Number(a.labelColumn) || 0),
    valueColumns: parseList(a.valueColumns).map(Number).filter((n) => Number.isInteger(n) && n >= 0),
    legend,
    orientation: a.orientation === 'horizontal' ? 'horizontal' : 'vertical',
    smooth: a.smooth === true,
    points: a.points !== false,
    aggregate: a.aggregate === true,
    stacked: a.stacked === true,
    colors: parseList(a.colors).filter(isHexColor),
    seriesColors: parseList(a.seriesColors).filter(isHexColor),
  }
}

/** グラフ: 表を探して描く。表の変更・幅の変更・テーマの変更で描き直す。編集できるときは、クリックで設定を開く */
export const ChartView = domNodeView((c) => {
  let last = ''
  const out = h('div', { class: 'chart-out' })
  const note = h('div', { class: 'chart-note' })
  const preview = h('div', { class: 'preview', onclick: () => openSettings() }, out, note)
  const pane = h('div', { class: 'chart-pane', onkeydown: (e: Event) => e.stopPropagation(), onclick: (e: Event) => e.stopPropagation() })
  const dom = h('div', { class: 'chart-block', 'data-testid': 'chart' }, preview)

  /** データにする表（source の表。なければグラフより前で一番近い表） */
  function findTable(): Found | null {
    const all = tables(c.editor.state.doc)
    const src = c.node().attrs.source
    if (src) return all.find((t) => t.node.attrs.blockId === src) ?? null
    const pos = c.getPos() ?? Infinity
    return all.filter((t) => t.pos < pos).pop() ?? null
  }

  function draw(force = false) {
    const cfg = config(c.node().attrs)
    const t = findTable()
    const rows = t ? tableRows(t.node) : []
    const width = Math.round(dom.clientWidth || 640)
    const key = JSON.stringify([cfg, rows, width, document.documentElement.dataset.theme])
    if (!force && key === last) return
    last = key
    if (!t) {
      out.replaceChildren()
      note.textContent = c.node().attrs.source ? 'データにする表が見つかりません（消されたかもしれません）' : 'グラフより前に表を置くと、その表をデータにして描きます'
      return
    }
    note.textContent = ''
    out.replaceChildren(drawChart(toData(rows, cfg), cfg, width))
  }

  // ---------------------------------------------------------------- 設定

  function openSettings() {
    if (!c.editor.isEditable || pane.parentNode) return
    const a = c.node().attrs
    const all = tables(c.editor.state.doc)
    const field = (label: string, el: HTMLElement) => h('label', null, h('span', null, label), el)
    const input = (v: unknown, attrs: Record<string, unknown> = {}) => h('input', { value: String(v ?? ''), ...attrs })
    const check = (v: unknown) => h('input', { type: 'checkbox', checked: v === true })
    const select = (v: unknown, opts: [string, string][]) => {
      const el = h('select', null, opts.map(([id, label]) => h('option', { value: id }, label)))
      el.value = String(v ?? opts[0][0])
      return el
    }
    const f = {
      type: select(a.type, CHART_TYPES.map((t) => [t.id, t.label])),
      source: select(a.source ?? '', [['', '直前の表'], ...all.map((t, i): [string, string] => [t.node.attrs.blockId ?? `#${i}`, `表 ${i + 1}: ${tableRows(t.node)[0]?.slice(0, 3).join(' / ').slice(0, 40) ?? ''}`])]),
      title: input(a.title),
      height: input(a.height, { type: 'number', min: '120', max: '1200', step: '10' }),
      labelColumn: input(Number(a.labelColumn) + 1, { type: 'number', min: '1' }),
      valueColumns: input(parseList(a.valueColumns).map((x) => Number(x) + 1).join(', '), { placeholder: '例: 2, 3' }),
      legend: select(a.legend, [['auto', '自動'], ['right', '右'], ['bottom', '下'], ['top', '上'], ['left', '左'], ['none', '出さない']]),
      orientation: select(a.orientation, [['vertical', '縦'], ['horizontal', '横']]),
      xLabel: input(a.xLabel),
      yLabel: input(a.yLabel),
      smooth: check(a.smooth),
      points: check(a.points !== false),
      stacked: check(a.stacked),
      aggregate: check(a.aggregate),
      colors: input(a.colors, { placeholder: '#4C78A8, #F58518, …' }),
      seriesColors: input(a.seriesColors, { placeholder: '#4C78A8, …' }),
    }
    const apply = () => {
      const num = (el: HTMLInputElement, d: number) => (Number.isFinite(Number(el.value)) && el.value !== '' ? Number(el.value) : d)
      let source: string | null = f.source.value || null
      // 選んだ表に ID がなければ付ける（表を動かしても、同じ表を指し続けるため）
      if (source?.startsWith('#')) {
        const t = all[Number(source.slice(1))]
        const id = newId()
        if (t && c.editor.state.doc.nodeAt(t.pos)?.type.name === 'table') {
          c.editor.view.dispatch(c.editor.state.tr.setNodeAttribute(t.pos, 'blockId', id))
          source = id
        } else source = null
      }
      c.updateAttributes({
        type: f.type.value,
        source,
        title: f.title.value.trim(),
        height: Math.min(1200, Math.max(120, num(f.height, 350))),
        labelColumn: Math.max(0, num(f.labelColumn, 1) - 1),
        valueColumns: parseList(f.valueColumns.value).map(Number).filter((n) => Number.isInteger(n) && n >= 1).map((n) => n - 1).join(',') || '1',
        legend: f.legend.value,
        orientation: f.orientation.value,
        xLabel: f.xLabel.value.trim(),
        yLabel: f.yLabel.value.trim(),
        smooth: f.smooth.checked,
        points: f.points.checked,
        stacked: f.stacked.checked,
        aggregate: f.aggregate.checked,
        colors: parseList(f.colors.value).filter(isHexColor).join(','),
        seriesColors: parseList(f.seriesColors.value).filter(isHexColor).join(','),
      })
      pane.remove()
    }
    setChildren(pane,
      h('div', { class: 'grid' },
        field('種類', f.type), field('データの表', f.source), field('題名', f.title), field('高さ（px）', f.height),
        field('ラベルの列', f.labelColumn), field('値の列', f.valueColumns), field('凡例', f.legend), field('棒の向き', f.orientation),
        field('横軸の名前', f.xLabel), field('縦軸の名前', f.yLabel), field('切れ目の色', f.colors), field('系列の色', f.seriesColors)),
      h('div', { class: 'checks' },
        h('label', null, f.smooth, ' なめらかな線'), h('label', null, f.points, ' 点を出す'),
        h('label', null, f.stacked, ' 積み上げ'), h('label', null, f.aggregate, ' 同じラベルを足し合わせる')),
      h('p', { class: 'hint' }, '列は左から 1, 2, … と数えます。表の 1 行目が数でなければ見出しとして扱い、系列の名前にします。'),
      h('div', { class: 'buttons' },
        h('button', { onclick: apply }, '反映'),
        h('button', { onclick: () => pane.remove() }, 'キャンセル')))
    dom.prepend(pane)
  }

  const render = () => {
    dom.classList.toggle('selected', c.selected())
    preview.title = c.editor.isEditable ? 'クリックで設定' : ''
    draw()
  }
  const onUpdate = () => draw()
  c.editor.on('update', onUpdate) // 表の変更（他の人の編集も含む）
  const ro = new ResizeObserver(() => draw())
  ro.observe(dom)
  const stopTheme = onThemeChange(() => draw(true))
  return { dom, render, destroy: () => { c.editor.off('update', onUpdate); ro.disconnect(); stopTheme() } }
})
