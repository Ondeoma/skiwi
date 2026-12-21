/**
 * グラフの計算と描画（SVG. ライブラリを使わない）。データはページの表（行ごとの文字の配列）から作る。
 * 種類: pie（円）・donut（ドーナツ）・bar（棒）・line（折れ線）・area（面）。
 */

export type ChartType = 'pie' | 'donut' | 'bar' | 'line' | 'area'
export const CHART_TYPES: { id: ChartType; label: string }[] = [
  { id: 'pie', label: '円グラフ' }, { id: 'donut', label: 'ドーナツ' }, { id: 'bar', label: '棒グラフ' },
  { id: 'line', label: '折れ線' }, { id: 'area', label: '面グラフ' },
]
export type LegendPos = 'auto' | 'top' | 'bottom' | 'left' | 'right' | 'none'

export interface ChartConfig {
  type: ChartType
  title: string
  xLabel: string
  yLabel: string
  height: number
  /** ラベルの列（0 から） */
  labelColumn: number
  /** 値の列（0 から） */
  valueColumns: number[]
  legend: LegendPos
  /** horizontal なら棒を横に伸ばす */
  orientation: 'vertical' | 'horizontal'
  smooth: boolean
  points: boolean
  /** 同じラベルの行を足し合わせる */
  aggregate: boolean
  stacked: boolean
  /** 円の切れ目ごとの色 */
  colors: string[]
  /** 系列ごとの色 */
  seriesColors: string[]
}

export interface ChartData { labels: string[]; series: { name: string; values: number[] }[] }

/** 色の既定（見分けやすい順）。指定の色は #rgb・#rrggbb だけを使う */
const PALETTE = ['#4C78A8', '#F58518', '#54A24B', '#E45756', '#72B7B2', '#EECA3B', '#B279A2', '#FF9DA6', '#9D755D', '#BAB0AC',
  '#1F77B4', '#AEC7E8', '#FFBB78', '#98DF8A', '#FF9896', '#C5B0D5', '#C49C94', '#F7B6D2', '#DBDB8D', '#9EDAE5']
export const isHexColor = (s: string) => /^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6})$/.test(s)
export const parseList = (s: unknown) => String(s ?? '').split(',').map((x) => x.trim()).filter(Boolean)
const pick = (given: string[], i: number) => (given[i] && isHexColor(given[i]) ? given[i] : PALETTE[i % PALETTE.length])

/** 「1,234」「¥1,234」「12.5%」「(30)」なども数として読む。読めなければ null */
export function toNumber(s: string): number | null {
  const t = s.replace(/[\s,，円¥￥$€%％]/g, '').replace(/^\((.*)\)$/, '-$1').replace(/[−ー‐]/g, '-')
  if (!t || !/^[-+]?(\d+\.?\d*|\.\d+)(e[-+]?\d+)?$/i.test(t)) return null
  const n = Number(t)
  return Number.isFinite(n) ? n : null
}

/** 表の行から、グラフのデータを作る。1 行目の値の列が数でなければ見出しの行とみなす */
export function toData(rows: string[][], cfg: ChartConfig): ChartData {
  const vcs = cfg.valueColumns.length ? cfg.valueColumns : [1]
  const header = rows.length > 1 && vcs.every((c) => toNumber(rows[0][c] ?? '') === null) ? rows[0] : null
  const body = (header ? rows.slice(1) : rows).filter((r) => r.some((c) => c.trim()))
  const labels: string[] = []
  const sums: number[][] = vcs.map(() => [])
  const index = new Map<string, number>()
  for (const r of body) {
    const label = (r[cfg.labelColumn] ?? '').trim()
    const vals = vcs.map((c) => toNumber(r[c] ?? '') ?? 0)
    const at = cfg.aggregate ? index.get(label) : undefined
    if (at === undefined) {
      if (cfg.aggregate) index.set(label, labels.length)
      labels.push(label)
      vals.forEach((v, i) => sums[i].push(v))
    } else vals.forEach((v, i) => { sums[i][at] += v })
  }
  return { labels, series: vcs.map((c, i) => ({ name: header?.[c]?.trim() || `系列${i + 1}`, values: sums[i] })) }
}

// ---------------------------------------------------------------- SVG

const NS = 'http://www.w3.org/2000/svg'
function s<K extends keyof SVGElementTagNameMap>(tag: K, attrs: Record<string, string | number> = {}, ...kids: (Node | string)[]): SVGElementTagNameMap[K] {
  const el = document.createElementNS(NS, tag)
  for (const [k, v] of Object.entries(attrs)) el.setAttribute(k, String(v))
  for (const c of kids) el.append(c)
  return el
}
const tip = (text: string) => s('title', {}, text)
const fmt = (n: number) => (Math.abs(n) >= 1000 ? n.toLocaleString('ja-JP', { maximumFractionDigits: 2 }) : String(Math.round(n * 100) / 100))

/** 目盛り（0 を含む、きりのよい間隔） */
function ticks(min: number, max: number, count = 5): number[] {
  const lo = Math.min(0, min), hi = Math.max(0, max)
  if (lo === hi) return [0, 1]
  const raw = (hi - lo) / count
  const mag = 10 ** Math.floor(Math.log10(raw))
  const step = [1, 2, 2.5, 5, 10].map((m) => m * mag).find((m) => m >= raw) ?? raw
  const out: number[] = []
  for (let v = Math.floor(lo / step) * step; v <= hi + step * 1e-9; v += step) out.push(Math.round(v / step) * step)
  if (out[out.length - 1] < hi) out.push(out[out.length - 1] + step)
  return out
}

/** 文字の幅のおおよそ（全角は 1、半角は 0.55 文字分） */
const textWidth = (t: string, size: number) => [...t].reduce((w, ch) => w + (ch.charCodeAt(0) > 0xff ? 1 : 0.58), 0) * size
const clip = (t: string, max: number, size: number) => {
  if (textWidth(t, size) <= max) return t
  let out = ''
  for (const ch of t) { if (textWidth(out + ch + '…', size) > max) break; out += ch }
  return out + '…'
}

interface Item { label: string; color: string }

/** 凡例。位置に合わせて縦か横に並べる。戻り値: 使った大きさ */
function legend(g: SVGGElement, items: Item[], pos: Exclude<LegendPos, 'auto' | 'none'>, x: number, y: number, maxW: number, maxH: number): { w: number; h: number } {
  const size = 12, row = 18
  if (pos === 'left' || pos === 'right') {
    const w = Math.min(maxW, Math.max(...items.map((i) => textWidth(i.label, size))) + 22)
    const shown = Math.max(1, Math.floor(maxH / row))
    items.slice(0, shown).forEach((it, i) => {
      const yy = y + i * row
      g.append(s('rect', { x, y: yy, width: 11, height: 11, rx: 2, fill: it.color }),
        s('text', { x: x + 16, y: yy + 10, 'font-size': size, fill: 'currentColor' }, clip(i === shown - 1 && items.length > shown ? `ほか ${items.length - i} 件` : it.label, w - 18, size)))
    })
    return { w: w + 8, h: Math.min(items.length, shown) * row }
  }
  let cx = x, cy = y
  for (const it of items) {
    const w = Math.min(textWidth(it.label, size), 160) + 24
    if (cx + w > x + maxW && cx > x) { cx = x; cy += row }
    g.append(s('rect', { x: cx, y: cy, width: 11, height: 11, rx: 2, fill: it.color }),
      s('text', { x: cx + 16, y: cy + 10, 'font-size': size, fill: 'currentColor' }, clip(it.label, 160, size)))
    cx += w
  }
  return { w: maxW, h: cy - y + row }
}

/** グラフの SVG を作る。width は描く幅（px） */
export function drawChart(data: ChartData, cfg: ChartConfig, width: number): SVGSVGElement {
  const W = Math.max(240, width), H = Math.max(120, cfg.height)
  const svg = s('svg', { viewBox: `0 0 ${W} ${H}`, width: W, height: H, role: 'img', 'aria-label': cfg.title || 'グラフ', class: 'chart-svg' })
  const root = s('g')
  svg.append(root)
  let top = 8
  if (cfg.title) { root.append(s('text', { x: W / 2, y: 22, 'text-anchor': 'middle', 'font-size': 15, 'font-weight': 600, fill: 'currentColor' }, cfg.title)); top = 34 }
  if (!data.labels.length || !data.series.length) {
    root.append(s('text', { x: W / 2, y: H / 2, 'text-anchor': 'middle', 'font-size': 13, fill: 'currentColor', opacity: 0.6 }, '表にデータがありません'))
    return svg
  }
  const pie = cfg.type === 'pie' || cfg.type === 'donut'
  const items: Item[] = pie
    ? data.labels.map((l, i) => ({ label: l || '（なし）', color: pick(cfg.colors, i) }))
    : data.series.map((se, i) => ({ label: se.name, color: pick(cfg.seriesColors, i) }))
  const pos = cfg.legend === 'none' || (!pie && data.series.length < 2 && cfg.legend === 'auto')
    ? 'none' : cfg.legend === 'auto' ? (pie && W >= 520 ? 'right' : 'bottom') : cfg.legend
  // 凡例の場所を先に取る
  let area = { x: 8, y: top, w: W - 16, h: H - top - 8 }
  if (pos !== 'none') {
    const lg = s('g', { class: 'legend' })
    root.append(lg)
    if (pos === 'right' || pos === 'left') {
      const maxW = Math.min(220, W * 0.35)
      const used = legend(lg, items, pos, 0, 0, maxW, area.h)
      const lx = pos === 'right' ? W - used.w : 8
      lg.setAttribute('transform', `translate(${lx}, ${area.y + Math.max(0, (area.h - used.h) / 2)})`)
      area = { ...area, x: pos === 'left' ? area.x + used.w : area.x, w: area.w - used.w }
    } else {
      const used = legend(lg, items, pos, 0, 0, area.w, area.h / 3)
      lg.setAttribute('transform', `translate(${area.x}, ${pos === 'top' ? area.y : H - 8 - used.h})`)
      area = { ...area, y: pos === 'top' ? area.y + used.h + 6 : area.y, h: area.h - used.h - 6 }
    }
  }
  if (pie) drawPies(root, data, cfg, area, items)
  else drawAxes(root, data, cfg, area, items)
  return svg
}

type Area = { x: number; y: number; w: number; h: number }

/** 円・ドーナツ。値の列が複数なら、系列ごとに円を並べる（系列の名前を下に書く） */
function drawPies(root: SVGGElement, data: ChartData, cfg: ChartConfig, a: Area, items: Item[]) {
  const n = data.series.length
  const cell = a.w / n
  const caption = n > 1 ? 18 : 0
  const r = Math.max(10, Math.min(cell / 2, (a.h - caption) / 2) - 6)
  data.series.forEach((se, k) => {
    const cx = a.x + cell * k + cell / 2, cy = a.y + (a.h - caption - 2 * r) / 2 + r
    const vals = se.values.map((v) => Math.max(0, v))
    const total = vals.reduce((x, y) => x + y, 0)
    const g = s('g')
    root.append(g)
    if (total <= 0) {
      g.append(s('circle', { cx, cy, r, fill: 'none', stroke: 'currentColor', opacity: 0.3 }))
    } else {
      let ang = -Math.PI / 2
      vals.forEach((v, i) => {
        if (v <= 0) return
        const sweep = (v / total) * Math.PI * 2
        const pct = `${Math.round((v / total) * 1000) / 10}%`
        const label = `${items[i].label}: ${fmt(v)}（${pct}）`
        if (sweep >= Math.PI * 2 - 1e-9) {
          g.append(s('circle', { cx, cy, r, fill: items[i].color }, tip(label)))
        } else {
          const x1 = cx + r * Math.cos(ang), y1 = cy + r * Math.sin(ang)
          const x2 = cx + r * Math.cos(ang + sweep), y2 = cy + r * Math.sin(ang + sweep)
          const d = `M${cx},${cy} L${x1},${y1} A${r},${r} 0 ${sweep > Math.PI ? 1 : 0} 1 ${x2},${y2} Z`
          g.append(s('path', { d, fill: items[i].color, stroke: 'var(--bg, #fff)', 'stroke-width': 1 }, tip(label)))
        }
        // 大きい切れ目には割合を書く
        if (sweep > 0.35 && r > 50) {
          const mid = ang + sweep / 2, rr = cfg.type === 'donut' ? r * 0.78 : r * 0.62
          g.append(s('text', { x: cx + rr * Math.cos(mid), y: cy + rr * Math.sin(mid) + 4, 'text-anchor': 'middle', 'font-size': 11, fill: '#fff', 'pointer-events': 'none' }, pct))
        }
        ang += sweep
      })
      if (cfg.type === 'donut') g.append(s('circle', { cx, cy, r: r * 0.55, fill: 'var(--bg, #fff)' }))
    }
    if (n > 1) g.append(s('text', { x: cx, y: cy + r + 16, 'text-anchor': 'middle', 'font-size': 12, fill: 'currentColor' }, clip(se.name, cell - 8, 12)))
  })
}

/** 棒・折れ線・面（軸つき） */
function drawAxes(root: SVGGElement, data: ChartData, cfg: ChartConfig, a: Area, items: Item[]) {
  const horizontal = cfg.type === 'bar' && cfg.orientation === 'horizontal'
  const stacked = cfg.stacked && (cfg.type === 'bar' || cfg.type === 'area')
  const n = data.labels.length
  const all = stacked
    ? data.labels.flatMap((_, i) => {
      const pos = data.series.reduce((t, se) => t + Math.max(0, se.values[i]), 0)
      const neg = data.series.reduce((t, se) => t + Math.min(0, se.values[i]), 0)
      return [pos, neg]
    })
    : data.series.flatMap((se) => se.values)
  const tk = ticks(Math.min(...all), Math.max(...all))
  const lo = tk[0], hi = tk[tk.length - 1]
  const size = 11
  const valueW = Math.max(...tk.map((t) => textWidth(fmt(t), size))) + 8
  const catW = Math.min(a.w * 0.3, Math.max(...data.labels.map((l) => textWidth(l, size))) + 8)
  const rotate = !horizontal && data.labels.some((l) => textWidth(l, size) > a.w / n - 4)
  const catH = rotate ? Math.min(90, Math.max(...data.labels.map((l) => textWidth(l, size))) * 0.7 + 12) : 18
  const yLab = cfg.yLabel ? 16 : 0, xLab = cfg.xLabel ? 16 : 0
  const left = a.x + yLab + (horizontal ? catW : valueW)
  const bottom = a.y + a.h - xLab - (horizontal ? 18 : catH)
  const plot = { x: left, y: a.y + 4, w: a.x + a.w - left - 8, h: bottom - a.y - 4 }
  const g = s('g', { 'font-size': size, fill: 'currentColor' })
  root.append(g)
  // 値の位置
  const vpos = (v: number) => horizontal
    ? plot.x + ((v - lo) / (hi - lo)) * plot.w
    : plot.y + plot.h - ((v - lo) / (hi - lo)) * plot.h
  // 目盛りと格子
  for (const t of tk) {
    const p = vpos(t)
    if (horizontal) {
      g.append(s('line', { x1: p, x2: p, y1: plot.y, y2: plot.y + plot.h, stroke: 'currentColor', opacity: t === 0 ? 0.5 : 0.12 }),
        s('text', { x: p, y: plot.y + plot.h + 14, 'text-anchor': 'middle', opacity: 0.8 }, fmt(t)))
    } else {
      g.append(s('line', { x1: plot.x, x2: plot.x + plot.w, y1: p, y2: p, stroke: 'currentColor', opacity: t === 0 ? 0.5 : 0.12 }),
        s('text', { x: plot.x - 6, y: p + 4, 'text-anchor': 'end', opacity: 0.8 }, fmt(t)))
    }
  }
  // 分類の位置（帯の真ん中）
  const band = (horizontal ? plot.h : plot.w) / n
  const cpos = (i: number) => (horizontal ? plot.y : plot.x) + band * i + band / 2
  data.labels.forEach((l, i) => {
    const c = cpos(i)
    if (horizontal) g.append(s('text', { x: plot.x - 6, y: c + 4, 'text-anchor': 'end' }, clip(l, catW - 8, size)))
    else if (rotate) g.append(s('text', { x: c, y: plot.y + plot.h + 12, 'text-anchor': 'end', transform: `rotate(-40 ${c} ${plot.y + plot.h + 12})` }, clip(l, 120, size)))
    else if (n <= 40 || i % Math.ceil(n / 40) === 0) g.append(s('text', { x: c, y: plot.y + plot.h + 14, 'text-anchor': 'middle' }, clip(l, band - 2, size)))
  })
  // 軸の名前
  if (cfg.xLabel) g.append(s('text', { x: plot.x + plot.w / 2, y: a.y + a.h - 2, 'text-anchor': 'middle', 'font-size': 12 }, horizontal ? cfg.yLabel || cfg.xLabel : cfg.xLabel))
  if (cfg.yLabel) {
    const yy = plot.y + plot.h / 2
    g.append(s('text', { x: a.x + 12, y: yy, 'text-anchor': 'middle', 'font-size': 12, transform: `rotate(-90 ${a.x + 12} ${yy})` }, horizontal ? cfg.xLabel || cfg.yLabel : cfg.yLabel))
  }
  const zero = vpos(Math.max(lo, Math.min(0, hi)))
  if (cfg.type === 'bar') {
    const m = data.series.length
    const inner = band * 0.8
    const bw = stacked ? inner : inner / m
    const posAcc = new Array(n).fill(0), negAcc = new Array(n).fill(0)
    data.series.forEach((se, k) => {
      se.values.forEach((v, i) => {
        let from = 0, to = v
        if (stacked) { const acc = v >= 0 ? posAcc : negAcc; from = acc[i]; to = acc[i] + v; acc[i] = to }
        const p1 = stacked ? vpos(from) : zero, p2 = vpos(to)
        const off = cpos(i) - inner / 2 + (stacked ? 0 : bw * k)
        const rect = horizontal
          ? { x: Math.min(p1, p2), y: off, width: Math.abs(p2 - p1), height: Math.max(1, bw - 1) }
          : { x: off, y: Math.min(p1, p2), width: Math.max(1, bw - 1), height: Math.abs(p2 - p1) }
        g.append(s('rect', { ...rect, fill: items[k].color }, tip(`${data.labels[i]}・${se.name}: ${fmt(v)}`)))
      })
    })
    return
  }
  // 折れ線・面
  const base = new Array(n).fill(0)
  data.series.forEach((se, k) => {
    const ys = se.values.map((v, i) => (stacked ? base[i] + v : v))
    const pts = ys.map((v, i) => [cpos(i), vpos(v)] as const)
    const d = path(pts, cfg.smooth)
    if (cfg.type === 'area') {
      const lower = stacked ? base.map((v, i) => [cpos(i), vpos(v)] as const).reverse() : [[pts[pts.length - 1][0], zero], [pts[0][0], zero]] as const
      const back = stacked ? path(lower, cfg.smooth).replace(/^M/, 'L') : `L${lower[0][0]},${lower[0][1]} L${lower[1][0]},${lower[1][1]}`
      g.append(s('path', { d: `${d} ${back} Z`, fill: items[k].color, opacity: 0.35, stroke: 'none' }))
    }
    g.append(s('path', { d, fill: 'none', stroke: items[k].color, 'stroke-width': 2 }))
    if (cfg.points) pts.forEach(([x, y], i) => g.append(s('circle', { cx: x, cy: y, r: 3, fill: items[k].color }, tip(`${data.labels[i]}・${se.name}: ${fmt(se.values[i])}`))))
    if (stacked) ys.forEach((v, i) => { base[i] = v })
  })
}

/** 点を結ぶ線（smooth なら、行き過ぎない滑らかな曲線: 単調な 3 次エルミート） */
function path(pts: readonly (readonly [number, number])[], smooth: boolean): string {
  if (!pts.length) return ''
  if (!smooth || pts.length < 3) return pts.map(([x, y], i) => `${i ? 'L' : 'M'}${x},${y}`).join(' ')
  const n = pts.length
  const dx = (i: number) => pts[i + 1][0] - pts[i][0]
  const sl = (i: number) => (pts[i + 1][1] - pts[i][1]) / (dx(i) || 1)
  const m = pts.map((_, i) => {
    if (i === 0) return sl(0)
    if (i === n - 1) return sl(n - 2)
    const a = sl(i - 1), b = sl(i)
    return a * b <= 0 ? 0 : (a + b) / 2
  })
  let d = `M${pts[0][0]},${pts[0][1]}`
  for (let i = 0; i < n - 1; i++) {
    const h = dx(i) / 3
    d += ` C${pts[i][0] + h},${pts[i][1] + m[i] * h} ${pts[i + 1][0] - h},${pts[i + 1][1] - m[i + 1] * h} ${pts[i + 1][0]},${pts[i + 1][1]}`
  }
  return d
}
