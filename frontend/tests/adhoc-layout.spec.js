import { test, expect } from '@playwright/test'
import { mockProduct } from './fixtures'

/**
 * 「临时需求」布局优化（12-22-adhoc-layout-compact）页面级验证：
 * 1) 详情页去掉全局 .main 居中留白（宽屏内容紧贴侧边栏），左列任务目录不常驻；
 * 2) 工具栏「任务目录」按钮打开靠左的原生 dialog 抽屉（Surface kind="drawer"），
 *    点任务切换路由并关闭抽屉，Esc 关闭并把焦点还给触发按钮；
 * 3) 空闲页（未选任务）仍内联展示任务目录；
 * 4) 对话框正文最大高度随视口放大（不再固定 360px），宽屏下占满右侧；
 * 5) 窄屏无横向溢出。
 */

const rows = [
  { id: 2, name: '任务二 · 改历史接口字段', kbCode: 'adhoc-2', instanceId: 1, status: 'READY', wikiStatus: 'READY', error: '', running: false, blocked: false, createdAt: '2026-11-17T09:00:00', updatedAt: '2026-11-17T09:30:00' },
  { id: 3, name: '任务三 · 多酒店查价上限', kbCode: 'adhoc-3', instanceId: 1, status: 'READY', wikiStatus: 'READY', error: '', running: false, blocked: false, createdAt: '2026-11-17T10:00:00', updatedAt: '2026-11-17T10:30:00' },
]

const detailOf = row => ({
  ...row,
  instanceName: '供应商联调 · Sandbox',
  docSources: 'https://example.com/docs/api',
  steps: [{ key: 'INGEST', status: 'DONE' }, { key: 'WIKI', status: 'DONE' }],
  wiki: { status: 'READY', revision: 77, sourceCount: 1, pageCount: 1, phase: '', error: '' },
  kbEntries: [],
  pendingQuestion: '', notifyError: '', notifiedAt: null,
})

const chats = [
  { id: 1, taskId: 2, role: 'user', status: 'DONE', text: '给多酒店查价加上数量上限', createdAt: '2026-11-17T09:30:00' },
  { id: 2, taskId: 2, role: 'agent', status: 'DONE', text: '已按上限 20 家完成修改并通过校验。', createdAt: '2026-11-17T09:31:00' },
]

async function mockAdHoc(page) {
  await mockProduct(page)
  await page.route('**/api/**', async route => {
    const p = new URL(route.request().url()).pathname
    if (p === '/api/ad-hoc-tasks') return route.fulfill({ json: rows })
    const m = p.match(/^\/api\/ad-hoc-tasks\/(\d+)$/)
    if (m) {
      const row = rows.find(r => String(r.id) === m[1])
      if (row) return route.fulfill({ json: detailOf(row) })
      return route.fulfill({ status: 404, json: { error: 'not found' } })
    }
    if (/^\/api\/ad-hoc-tasks\/\d+\/chat$/.test(p)) return route.fulfill({ json: chats })
    if (p.startsWith('/api/supplier-kb/')) return route.fulfill({ json: [] })
    return route.fallback()
  })
}

test('详情页：左侧无居中留白、任务目录不常驻，抽屉可切换任务并归还焦点', async ({ page }) => {
  await page.setViewportSize({ width: 1920, height: 1080 })
  await mockAdHoc(page)
  await page.goto('/ad-hoc?task=2')

  await expect(page.locator('.adhoc-page')).toBeVisible({ timeout: 30_000 })
  await expect(page.locator('.task-columns .task-index')).toHaveCount(0)

  const layout = await page.evaluate(() => {
    const main = document.querySelector('.main'), sidebar = document.querySelector('.sidebar')
    const cs = getComputedStyle(main), mr = main.getBoundingClientRect(), sr = sidebar.getBoundingClientRect()
    const detail = document.querySelector('.adhoc-page > div').getBoundingClientRect()
    return { mainLeft: Math.round(mr.left), sidebarRight: Math.round(sr.right), maxWidth: cs.maxWidth, padLeft: cs.paddingLeft, detailLeft: Math.round(detail.left), detailWidth: Math.round(detail.width) }
  })
  expect(layout.maxWidth, '.main 在临时需求页不再限宽居中').toBe('none')
  expect(layout.mainLeft, '内容紧贴侧边栏（无居中留白）').toBe(layout.sidebarRight)
  expect(layout.padLeft).toBe('20px')
  expect(layout.detailLeft - layout.sidebarRight).toBeLessThanOrEqual(24)
  expect(layout.detailWidth).toBeGreaterThan(1500)

  const toggle = page.locator('[data-task-dir-toggle]')
  await expect(toggle).toContainText('任务目录')
  await expect(toggle.locator('.task-dir-count')).toHaveText('2')

  // 打开抽屉：靠左、窄面板、列出全部任务
  await toggle.click()
  const dialog = page.locator('dialog[open]')
  await expect(dialog).toBeVisible()
  await expect(dialog.locator('.task-row')).toHaveCount(2)
  // 等滑入动画结束（初始 translateX(-28px)）
  await expect.poll(async () => {
    const box = await dialog.locator('.modal-box').boundingBox()
    return box ? Math.round(box.x) : null
  }).toBe(0)
  const drawer = await dialog.evaluate(d => {
    const box = d.querySelector('.modal-box'), r = box.getBoundingClientRect()
    return { left: Math.round(r.left), width: Math.round(r.width), height: Math.round(r.height) }
  })
  expect(drawer.left).toBe(0)
  expect(drawer.width).toBeLessThanOrEqual(360)

  // 点另一个任务：URL 切换、抽屉关闭、详情换成新任务
  await dialog.locator('.task-row', { hasText: '任务三' }).click()
  await expect(page).toHaveURL(/\/ad-hoc\?task=3$/)
  await expect(dialog).toHaveCount(0)
  await expect(page.locator('.adhoc-page')).toContainText('任务三 · 多酒店查价上限')

  // Esc 关闭并把焦点还给触发按钮
  await toggle.click()
  await expect(page.locator('dialog[open]')).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(page.locator('dialog[open]')).toHaveCount(0)
  await expect(toggle).toBeFocused()
})

test('空闲页（未选任务）仍内联展示任务目录，点选即进入任务', async ({ page }) => {
  await page.setViewportSize({ width: 1920, height: 1080 })
  await mockAdHoc(page)
  await page.goto('/ad-hoc')

  const inlineIndex = page.locator('.adhoc-page > .task-columns .task-index')
  await expect(inlineIndex).toBeVisible({ timeout: 30_000 })
  await expect(inlineIndex.locator('.task-row')).toHaveCount(2)
  await expect(page.locator('.task-idle')).toBeVisible()
  await expect(page.locator('[data-task-dir-toggle]')).toHaveCount(0)

  await inlineIndex.locator('.task-row', { hasText: '任务三' }).click()
  await expect(page).toHaveURL(/\/ad-hoc\?task=3$/)
  await expect(page.locator('[data-task-dir-toggle]')).toBeVisible()
  await expect(page.locator('.task-columns .task-index')).toHaveCount(0)
})

test('对话框正文高度随视口放大（不再固定 360px）且占满右侧宽度', async ({ page }) => {
  await page.setViewportSize({ width: 1920, height: 1080 })
  await mockAdHoc(page)
  await page.goto('/ad-hoc?task=2')

  const body = page.locator('[data-chat-body]')
  await expect(body).toBeVisible({ timeout: 30_000 })
  await expect(body).toContainText('已按上限 20 家完成修改并通过校验')
  const metrics = await body.evaluate(el => {
    const cs = getComputedStyle(el), r = el.getBoundingClientRect()
    return { maxHeight: parseFloat(cs.maxHeight), width: Math.round(r.width) }
  })
  expect(metrics.maxHeight, 'max-height 应为 min(58vh,720px) 档位而非旧 360px').toBeGreaterThanOrEqual(600)
  expect(metrics.width).toBeGreaterThan(1500)
})

test('窄屏（390px）临时需求详情页无横向溢出', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await mockAdHoc(page)
  await page.goto('/ad-hoc?task=2')

  await expect(page.locator('.adhoc-page')).toBeVisible({ timeout: 30_000 })
  const overflow = await page.evaluate(() => ({ scrollW: document.documentElement.scrollWidth, innerW: window.innerWidth }))
  expect(overflow.scrollW).toBeLessThanOrEqual(overflow.innerW)

  await page.locator('[data-task-dir-toggle]').click()
  await expect.poll(async () => {
    const box = await page.locator('dialog[open] .modal-box').boundingBox().catch(() => null)
    return box ? Math.round(box.x) : null
  }).toBe(0)
  const drawer = await page.locator('dialog[open] .modal-box').evaluate(box => {
    const r = box.getBoundingClientRect()
    return { left: Math.round(r.left), width: Math.round(r.width) }
  })
  expect(drawer.left).toBe(0)
  expect(drawer.width).toBeLessThanOrEqual(390)
})