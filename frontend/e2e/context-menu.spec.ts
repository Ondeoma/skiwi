import { expect, test, type Locator, type Page } from '@playwright/test'
import { api, cleanup, editorRun, makeUser, open, type TestUser } from './helpers'

/** 右クリックで、その場所のパーツのメニューが出ること。ふつうの文章ではブラウザのメニューのままにすること */
let owner: TestUser
test.beforeAll(() => { owner = makeUser('右クリック 担当') })
test.afterAll(() => cleanup())

const PIXEL = 'data:image/svg+xml,%3Csvg xmlns=%22http://www.w3.org/2000/svg%22 width=%22200%22 height=%2280%22%3E%3Crect width=%22200%22 height=%2280%22 fill=%22teal%22/%3E%3C/svg%3E'
const BODY = {
  type: 'doc',
  content: [
    { type: 'paragraph', content: [{ type: 'text', text: 'ふつうの文章' }] },
    { type: 'table', content: ['A', 'B'].map((r) => ({ type: 'tableRow', content: [1, 2].map((c) => ({ type: 'tableCell', content: [{ type: 'paragraph', content: [{ type: 'text', text: `${r}${c}` }] }] })) })) },
    { type: 'panel', content: [{ type: 'paragraph', content: [{ type: 'text', text: 'パネルの文章' }] }] },
    { type: 'image', attrs: { src: PIXEL } },
    { type: 'toc' },
    { type: 'columns', content: [1, 2].map((n) => ({ type: 'column', content: [{ type: 'paragraph', content: [{ type: 'text', text: `段 ${n}` }] }] })) },
    { type: 'paragraph' },
  ],
}

/** 右クリックし、ブラウザのメニューを止めたか（自前のメニューを出したか）を返す */
async function rightClick(page: Page, at: Locator, modifiers: 'Shift'[] = []) {
  await page.evaluate(() => {
    ;(window as any).__ctx = null
    window.addEventListener('contextmenu', (e) => { (window as any).__ctx = e.defaultPrevented }, { once: true })
  })
  await at.click({ button: 'right', modifiers })
  return page.evaluate(() => (window as any).__ctx as boolean)
}

test('右クリック: 表・パネル・画像・目次・段組みはそのメニュー、文章はブラウザのメニュー', async ({ browser }) => {
  const ws = await api(owner, 'POST', '/api/workspaces', { name: '右クリックの確認' })
  const p = await api(owner, 'POST', `/api/workspaces/${ws.id}/pages`, { title: '右クリック' })
  const page = await open(browser, owner, `/w/${ws.id}/p/${p.id}?edit=1`)
  await editorRun(page, 'editor.commands.setContent(arg)', BODY)
  const pm = page.locator('.ProseMirror')
  const table = page.getByTestId('table-menu')
  const block = page.getByTestId('block-menu')
  const cell = (t: string) => pm.locator('td', { hasText: t })

  // 文章: ブラウザのメニュー
  expect(await rightClick(page, pm.getByText('ふつうの文章'))).toBe(false)
  await expect(table).toHaveCount(0)
  await expect(block).toHaveCount(0)

  // 表: カーソルが外にあっても、右クリックしたセルのメニューがその場に出る
  expect(await rightClick(page, cell('B1'))).toBe(true)
  await expect(table).toBeVisible()
  const c = (await cell('B1').boundingBox())!
  const m = (await table.boundingBox())!
  expect(Math.abs(m.x - (c.x + c.width / 2))).toBeLessThan(3)
  // 下にはみ出すときは、画面に収まる位置へずれる
  expect(m.y).toBeLessThanOrEqual(c.y + c.height / 2 + 1)
  expect(m.y).toBeGreaterThanOrEqual(0)
  expect(m.y + m.height).toBeLessThanOrEqual(page.viewportSize()!.height)
  await page.getByTestId('cell-color-red').click()
  await expect(cell('B1')).toHaveAttribute('data-bg', 'red')
  await expect(cell('A1')).not.toHaveAttribute('data-bg', 'red')
  await page.keyboard.press('Escape')
  await expect(table).toHaveCount(0)
  // Shift を押しながらならブラウザのメニュー
  expect(await rightClick(page, cell('A1'), ['Shift'])).toBe(false)
  await expect(table).toHaveCount(0)

  // 複数のセルを選んでいれば、その選択のまま
  await cell('A1').click()
  await cell('A1').hover()
  await page.mouse.down()
  await cell('A2').hover()
  await page.mouse.up()
  await expect(pm.locator('.selectedCell')).toHaveCount(2)
  expect(await rightClick(page, cell('A2'))).toBe(true)
  await expect(pm.locator('.selectedCell')).toHaveCount(2)
  await page.getByTestId('cell-color-blue').click()
  await expect(pm.locator('td[data-bg="blue"]')).toHaveCount(2)
  // 結合と解除: できる方だけが出る
  await expect(page.getByTestId('table-col-delete')).toHaveText('選んだ2列を削除')
  await page.getByTestId('table-merge').click()
  await expect(table).toHaveCount(0)
  await expect(pm.locator('td[colspan="2"]')).toHaveCount(1)
  await rightClick(page, cell('A1'))
  await page.getByTestId('table-split').click()
  await expect(pm.locator('td')).toHaveCount(4)
  // 見出し: 今の状態に印が付く。選んでいないときは結合できない
  await rightClick(page, cell('B1'))
  await expect(page.getByTestId('table-merge')).toBeDisabled()
  await expect(page.getByTestId('table-head-row')).toHaveAttribute('aria-checked', 'false')
  await page.getByTestId('table-head-row').click()
  await expect(page.getByTestId('table-head-row')).toHaveAttribute('aria-checked', 'true')
  await expect(page.getByTestId('table-head-col')).toHaveAttribute('aria-checked', 'false')
  await expect(pm.locator('th')).toHaveCount(2)
  await page.getByTestId('table-head-row').click()
  // 追加は続けて押せて、削除で閉じる
  await page.getByTestId('table-row-below').click()
  await page.getByTestId('table-row-below').click()
  await expect(pm.locator('tr')).toHaveCount(4)
  await page.getByTestId('table-row-delete').click()
  await expect(pm.locator('tr')).toHaveCount(3)
  await rightClick(page, pm.locator('td').first())
  await page.keyboard.press('Escape')

  // 画像: 配置を含むブロックのメニュー
  expect(await rightClick(page, pm.locator('img').first())).toBe(true)
  await page.getByTestId('block-align-center').click()
  await expect(pm.locator('[data-align="center"]').first()).toBeVisible()
  await expect(block).toHaveCount(0)

  // パネル: アイコンと色の選択を開ける
  expect(await rightClick(page, pm.getByText('パネルの文章'))).toBe(true)
  await page.getByTestId('block-panel').click()
  await expect(page.locator('.panel-colors')).toBeVisible()
  await page.keyboard.press('Escape')

  // 段組み: 帯はブロックのメニュー、中の文章はブラウザのメニュー
  expect(await rightClick(page, pm.locator('.cb-handle'))).toBe(true)
  await expect(block).toBeVisible()
  await page.keyboard.press('Escape')
  expect(await rightClick(page, pm.getByText('段 1'))).toBe(false)

  // 目次: 複製・削除など
  expect(await rightClick(page, pm.locator('.toc-head span'))).toBe(true)
  await page.getByTestId('block-delete').click()
  await expect(pm.locator('.toc')).toHaveCount(0)

  // 表示モードでは横取りしない
  await page.goto(`/w/${ws.id}/p/${p.id}`)
  await expect(pm.locator('td').first()).toBeVisible()
  expect(await rightClick(page, pm.locator('td').first())).toBe(false)
  await page.context().close()
})
