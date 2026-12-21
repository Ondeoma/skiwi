import { Node, mergeAttributes } from '@tiptap/core'
import { ChildPagesView } from './ChildPagesView'

declare module '@tiptap/core' {
  interface Commands<ReturnType> {
    childPages: { insertChildPages: () => ReturnType }
  }
}

export interface ChildPagesOptions {
  /** 本文を出しているページ（子ページの親）. 版のプレビューなど、分からないときは null */
  pageId: string | null
}

/**
 * 子ページの一覧マクロ. このページの子ページを並び順に出し、ページの追加・名前の変更・並べ替えをすぐに映す.
 * 子ページは本文に書き込まない（画面が持っているページの一覧から描く. ゲスト向けの表示では公開範囲のページだけ）.
 */
export const ChildPages = Node.create<ChildPagesOptions, { pageId: string | null }>({
  name: 'childPages',
  group: 'block',
  atom: true,
  draggable: true,
  selectable: true,
  addOptions() { return { pageId: null } },
  addStorage() { return { pageId: this.options.pageId } },
  addAttributes() {
    return {
      /** 何階層下まで出すか（1 は直下の子だけ） */
      depth: {
        default: 1,
        parseHTML: (el) => Number(el.getAttribute('data-depth')) || 1,
        renderHTML: (a) => ({ 'data-depth': a.depth }),
      },
    }
  },
  parseHTML() { return [{ tag: 'nav[data-child-pages]' }] },
  renderHTML({ HTMLAttributes }) { return ['nav', mergeAttributes(HTMLAttributes, { 'data-child-pages': '' })] },
  renderText() { return '' }, // 検索用の本文には含めない（子ページはそれぞれのページで見つかる）
  addNodeView() { return ChildPagesView },
  addCommands() {
    return { insertChildPages: () => ({ commands }) => commands.insertContent({ type: this.name }) }
  },
})
