import { test, expect } from '@playwright/test'
import { mockProduct } from './fixtures'

/**
 * 「临时需求」暴露同站点 BFS 递归抓取（11-24-adhoc-site-crawl SC1/SC2）页面级验证：
 * 1) 新建表单有「URL 按同站点递归抓取（BFS，≤200 页）」总开关，文案写清作用于本次提交的全部 URL 行，
 *    勾选/不勾选随创建请求提交 siteCrawl:true/false；
 * 2) 「📎 继续补充材料」面板同一开关，勾选后 append-sources 请求带 siteCrawl:true；
 * 3) 站点条目行如实显示「站点抓取中：已入 N 页 / 共发现 M 页」+「取消抓取」打到现成 cancelCrawl 端点，
 *    完成后显示总页数与产物目录；失败/跳过页列出前 3 条原因（共 5 页时明示总量，不静默丢页）。
 * 全部走 page.route 夹具，不打真实后端、不访问外网。
 */

const taskRow = { id: 2, name: '整站抓取任务', kbCode: 'adhoc-2', instanceId: 2, status: 'READY', wikiStatus: 'READY', error: '', running: false, blocked: false, createdAt: '2026-11-24T09:00:00', updatedAt: '2026-11-24T09:30:00' }

function detailWith(overrides) {
  return {
    ...taskRow, instanceName: '接口分析 · Research', docSources: 'http://127.0.0.1:9/docs/start',
    steps: [{ key: 'INGEST', status: 'DONE' }, { key: 'WIKI', status: 'DONE' }],
    wiki: { status: 'READY', revision: 77, sourceCount: 1, pageCount: 1, phase: '', error: '' },
    kbEntries: [], pendingQuestion: '', notifyError: '', pendingMaterialCount: 0, pendingMaterialTitles: [],
    ...overrides,
  }
}

// ===== 1) 新建表单（11-24-adhoc-manual-stages MS1）：创建 = 空任务，不再要求文档来源 =====

test('新建表单：只要任务名+实例即可创建（无文档来源输入），请求不带 docSources/siteCrawl（MS1/AC1）', async ({ page }) => {
  const writes = await mockProduct(page)

  await page.goto('/ad-hoc?view=create')
  // 创建表单不再有文档来源输入与站点开关——文档不是创建的前置条件
  const form = page.locator('.card', { has: page.locator('[data-create-submit]') })
  await expect(form.locator('textarea')).toHaveCount(0)
  await expect(page.locator('[data-site-crawl]')).toHaveCount(0)
  await expect(form).toContainText('创建后任务是草稿')
  await expect(form).toContainText('不抓任何页、不解析、不编译 Wiki')

  // 只选实例（任务名留空自动生成）→ 创建按钮可用
  await page.selectOption('select', '2')   // 1 号实例在 fixtures 里被员工独占（禁用项）
  await page.locator('[data-create-submit]').click()
  await page.waitForTimeout(600)
  const create = writes.find(w => w.path === '/api/ad-hoc-tasks' && w.method === 'POST')
  expect(create, '创建请求应已发出').toBeTruthy()
  const body = JSON.parse(create.body)
  expect(body.instanceId).toBe(2)
  expect(body.docSources, '创建请求不再携带文档来源').toBeUndefined()
  expect(body.siteCrawl, '站点开关不属于创建（挪到执行时）').toBeUndefined()
  console.log('[MS1-新建] 创建请求体 =', create.body)
})

// ===== 2) 追加只登记 + BFS 整站递归的选择挪到「解析 / 抓取所选材料」（MS2/MS3） =====

test('追加面板只登记（无站点开关）；整站递归在材料清单点解析时才选（MS2/MS3）', async ({ page }) => {
  const writes = await mockProduct(page)
  await page.route('**/api/**', async route => {
    const req = route.request()
    if (req.method() !== 'GET') return route.fallback()   // 写请求落 mockProduct → writes
    const p = new URL(req.url()).pathname
    if (p === '/api/ad-hoc-tasks') return route.fulfill({ json: [taskRow] })
    if (p === '/api/ad-hoc-tasks/2') return route.fulfill({ json: detailWith({ siteCrawl: false }) })
    if (p === '/api/ad-hoc-tasks/2/chat') return route.fulfill({ json: [] })
    if (p === '/api/supplier-kb/adhoc-2/entries') return route.fulfill({ json: [
      { id: 21, kbCode: 'adhoc-2', title: '新登记的文档', type: 'url', source: 'http://127.0.0.1:9/docs/api-v2', status: 'STAGED', contextStage: 'all', metaJson: '{}' },
    ] })
    if (p.startsWith('/api/supplier-kb/')) return route.fulfill({ json: [] })
    return route.fallback()
  })

  await page.goto('/ad-hoc?task=2')
  const panel = page.locator('[data-append-sources]')
  await expect(panel).toBeVisible()
  // 追加面板不再有站点开关——加一个 URL ≠ 要爬全站（选择挪到执行时）
  await expect(page.locator('[data-append-site-crawl]')).toHaveCount(0)
  await expect(panel).toContainText('添加只登记，不抓取、不解析、不编译')

  await page.locator('[data-append-docs]').fill('http://127.0.0.1:9/docs/api-v2')
  await page.locator('[data-append-submit]').click()
  await page.waitForTimeout(600)
  const req = writes.find(w => w.path === '/api/ad-hoc-tasks/2/append-sources')
  expect(req, '追加请求应已发出').toBeTruthy()
  const body = JSON.parse(req.body)
  expect(body.siteCrawl, '追加请求不再携带 siteCrawl').toBeUndefined()
  expect(body.docSources).toContain('http://127.0.0.1:9/docs/api-v2')

  // 材料清单工具栏：BFS 整站递归在**执行时**选；勾选后点解析 → parse-materials 带 site:true
  const toolbar = page.locator('[data-parse-toolbar]')
  await expect(toolbar).toBeVisible()
  await expect(toolbar).toContainText('URL 整站递归抓取（BFS，≤200 页）')
  await toolbar.locator('[data-parse-site-crawl]').check()
  await toolbar.locator('[data-parse-selected]').click()
  await page.waitForTimeout(600)
  const parse = writes.find(w => w.path === '/api/ad-hoc-tasks/2/parse-materials')
  expect(parse, '解析请求应已发出').toBeTruthy()
  const pbody = JSON.parse(parse.body)
  expect(pbody.site, '执行时勾选 → site:true（BFS 整站递归）').toBe(true)
  // 添加动作本身零解析：parse-materials 之前没有任何 reparse/cancel 调用
  expect(writes.filter(w => w.path.includes('/reparse')).length, '添加不触发任何 reparse').toBe(0)
  console.log('[MS3-执行时BFS] parse-materials 请求体 =', parse.body)
})

// ===== 3) 站点条目行：进度 / 取消 / 完成总页数与产物目录 / 失败页前 3 条原因 =====

const failedPages = [
  { id: 31, url: 'http://127.0.0.1:9/docs/broken', title: 'b1', status: 'failed', error: 'HTTP 404: http://127.0.0.1:9/docs/broken' },
  { id: 32, url: 'http://127.0.0.1:9/docs/slow500', title: 'b2', status: 'failed', error: 'HTTP 500: http://127.0.0.1:9/docs/slow500' },
  { id: 33, url: 'http://127.0.0.1:9/docs/spa', title: 'b3', status: 'failed', error: '正文不可读取（疑似 JS 动态渲染页面，静态抓取只能拿到空壳）' },
  { id: 34, url: 'http://127.0.0.1:9/docs/b4', title: 'b4', status: 'failed', error: 'HTTP 404: b4' },
  { id: 35, url: 'http://127.0.0.1:9/docs/b5', title: 'b5', status: 'failed', error: 'HTTP 404: b5' },
  { id: 36, url: 'http://127.0.0.1:9/docs/ok1', title: 'ok', status: 'loaded', error: '' },
]

test('站点条目行：抓取中显示已入/共发现页数并可取消；完成显示总页数与产物目录；失败页列前 3 条原因', async ({ page }) => {
  const writes = await mockProduct(page)
  const crawling = detailWith({
    status: 'INGEST', wikiStatus: 'EMPTY', running: true, siteCrawl: true,
    steps: [{ key: 'INGEST', status: 'RUNNING' }, { key: 'WIKI', status: 'PENDING' }],
    wiki: { status: 'EMPTY', revision: null, sourceCount: 0, pageCount: 0, phase: '', error: '' },
    kbEntries: [
      { id: 9, title: '供应商文档站', type: 'url', status: 'PARSING', source: 'http://127.0.0.1:9/docs/start', error: '', mdPath: '', site: true, found: 8, loaded: 2, failed: 5, pending: 1 },
      { id: 10, title: '已抓完的站', type: 'url', status: 'DONE', source: 'http://127.0.0.1:9/done', error: '', mdPath: 'D:\\kb\\adhoc-2\\site-10\\index.md', site: true, found: 42, loaded: 40, failed: 2, pending: 0, partial: true },
    ],
  })
  await page.route('**/api/**', async route => {
    const p = new URL(route.request().url()).pathname
    if (p === '/api/ad-hoc-tasks') return route.fulfill({ json: [{ ...taskRow, status: 'INGEST', running: true }] })
    if (p === '/api/ad-hoc-tasks/2') return route.fulfill({ json: crawling })
    if (p === '/api/ad-hoc-tasks/2/chat') return route.fulfill({ json: [] })
    if (p === '/api/supplier-kb/adhoc-2/entries/9/pages') return route.fulfill({ json: failedPages })
    // 只拦 GET 查询；取消抓取等写操作放给 mockProduct（落入 writes 供断言"复用现成端点"）
    if (p.startsWith('/api/supplier-kb/') && route.request().method() === 'GET') return route.fulfill({ json: [] })
    return route.fallback()
  })

  await page.goto('/ad-hoc?task=2')
  const panel = page.locator('[data-site-crawl-panel]')
  await expect(panel).toBeVisible({ timeout: 30_000 })

  // 抓取中：已入 N 页 / 共发现 M 页（SC2 指定文案）+ 取消按钮
  const rows = panel.locator('[data-site-progress]')
  await expect(rows).toHaveCount(2)
  await expect(rows.nth(0).locator('[data-site-progress-text]')).toContainText('站点抓取中：已入 2 页 / 共发现 8 页')
  await expect(rows.nth(0).locator('[data-site-cancel]')).toBeVisible()

  // 失败/跳过页前 3 条原因（共 5 页 → 明示总量，不静默丢页）
  const reasons = rows.nth(0).locator('[data-site-fail-reasons]')
  await expect(reasons).toBeVisible()
  await expect(reasons).toContainText('共 5 页')
  await expect(reasons).toContainText('HTTP 404')
  await expect(reasons).toContainText('JS 动态渲染')
  const items = reasons.locator('div')
  await expect(items, '只列前 3 条原因').toHaveCount(3)

  // 取消 → 打到现成 cancelCrawl 端点（不新造后端）
  await rows.nth(0).locator('[data-site-cancel]').click()
  await page.waitForTimeout(500)
  const cancel = writes.find(w => w.path === '/api/supplier-kb/entries/9/cancel' && w.method === 'POST')
  expect(cancel, '取消抓取必须复用现成 /api/supplier-kb/entries/{id}/cancel').toBeTruthy()

  // 完成的站点条目：总页数 + 产物目录 + 部分导入如实标注
  await expect(rows.nth(1).locator('[data-site-progress-text]')).toContainText('共 42 页（载入 40，失败 2）')
  await expect(rows.nth(1).locator('[data-site-progress-text]')).toContainText('D:\\kb\\adhoc-2\\site-10')
  await expect(rows.nth(1).locator('[data-site-progress-text]')).toContainText('部分导入')
  console.log('[SC2-页面] 抓取中文案 =', (await rows.nth(0).locator('[data-site-progress-text]').textContent()).trim())
  console.log('[SC2-页面] 完成文案 =', (await rows.nth(1).locator('[data-site-progress-text]').textContent()).trim())
})
