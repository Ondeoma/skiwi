import { Node, mergeAttributes } from '@tiptap/core'
import { ChartView } from './ChartView'

declare module '@tiptap/core' {
  interface Commands<ReturnType> {
    chart: { insertChart: (attrs?: Record<string, unknown>) => ReturnType }
  }
}

/**
 * 属性の既定. source はデータにする表の blockId（null なら、グラフより前で一番近い表）。
 * valueColumns・colors・seriesColors は「,」区切り（列は 0 から数える）。
 */
export const CHART_DEFAULTS = {
  type: 'pie',
  source: null as string | null,
  title: '',
  xLabel: '',
  yLabel: '',
  height: 350,
  labelColumn: 0,
  valueColumns: '1',
  legend: 'auto',
  orientation: 'vertical',
  smooth: false,
  points: true,
  aggregate: false,
  stacked: false,
  colors: '',
  seriesColors: '',
}

/** グラフ。ページの表をデータにして描く（表を直すと、グラフもすぐに変わる）。 */
export const Chart = Node.create({
  name: 'chart',
  group: 'block',
  atom: true,
  draggable: true,
  addAttributes() {
    return Object.fromEntries(Object.entries(CHART_DEFAULTS).map(([k, v]) => [k, { default: v, rendered: false }]))
  },
  parseHTML() {
    return [{
      tag: 'div[data-chart]',
      getAttrs: (el) => {
        try {
          const j = JSON.parse((el as HTMLElement).getAttribute('data-chart') || '{}')
          return Object.fromEntries(Object.keys(CHART_DEFAULTS).filter((k) => k in j).map((k) => [k, j[k]]))
        } catch { return {} }
      },
    }]
  },
  renderHTML({ node, HTMLAttributes }) {
    const cfg = Object.fromEntries(Object.keys(CHART_DEFAULTS).map((k) => [k, node.attrs[k]]))
    return ['div', mergeAttributes(HTMLAttributes, { 'data-chart': JSON.stringify(cfg) }), node.attrs.title || 'グラフ']
  },
  renderText({ node }) { return node.attrs.title ? `[グラフ: ${node.attrs.title}]` : '' },
  addNodeView() { return ChartView },
  addCommands() {
    return { insertChart: (attrs) => ({ commands }) => commands.insertContent({ type: this.name, attrs: attrs ?? {} }) }
  },
})
