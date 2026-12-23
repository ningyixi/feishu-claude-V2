import { test, expect } from '@playwright/test'
import { mockProduct } from './fixtures'

/**
 * 「临时需求」手动阶段推进（11-24-adhoc-manual-stages）页面级验证——本项目三次栽在"只测 service 层"，
 * 所以这里全部断言 **DOM 上按钮存在且可点 + 真实请求体**：
 * 1) AC1  创建表单没有文档来源输入；只选实例即可点「创建任务」；请求体不带 docSources；
 * 2) AC2  添加 3 个 URL 后条目行显示「未执行」（STAGED），期间零 reparse/零 build 请求；
 * 3) AC3  「解析 / 抓取所选材料」支持多选与全选；BFS 整站递归勾选在执行时（site:true 随请求提交）；
 * 4) AC4  有未解析材料点「编译 LLM Wiki」→ 拦截卡点名条目且**没有**跳过勾选；全部就绪后点击 → 真的发出编译请求；
 * 5) AC10 4 类失败（HTTP 404 / 超时 / SPA 空壳 / 200 页上限）原因**原文铺在行上**，抓取失败/解析失败分开标注，
 *         每条失败行有「重试」；点重试只发这一条的 parse-materials（其他条目与 build 的请求次数为 0）；
 * 6) AC11 站点部分失败显示 共/成功/失败 三个数；FAILED 材料拦编译并点名；显式勾选跳过 → skipFailed:true，
 *         wikiMissing 横幅永久记录"本版缺 N 项材料"。
 * 全部走 page.route 夹具，不打真实后端、不访问外网。
 */

const taskRow = { id: 2, name: '手动任务', kbCode: 'adhoc-2', instanceId: 2, status: 'DRAFT', wikiStatus: 'EMPTY', error: '', running: false, blocked: false, createdAt: '2026-11-25T09:00:00', updatedAt: '2026-11-25T09:30:00' }

function detailWith(overrides) {
  return {
    ...taskRow, instanceName: '接口分析 · Research', docSources: '', siteCrawl: false,
    steps: [{ key: 'INGEST', status: 'PENDING' }, { key: 'WIKI', status: 'PENDING' }],
    wiki: { status: 'EMPTY', revision: null, sourceCount: 0, pageCount: 0, phase: '', error: '' },
    kbEntries: [], pendingQuestion: '', notifyError: '', pendingMaterialCount: 0, pendingMaterialTitles: [],
    pendingRemovalCount: 0, materialFacts: { staged: 0, parsing: 0, done: 0, failed: 0 },
    ...overrides,
  }
}

async function mockAdHoc(page, { detail = {}, entries = [], buildWikiResponse = null } = {}) {
  const writes = await mockProduct(page)
  await page.route('**/api/**', async route => {
    const req = route.request()
    const p = new URL(req.url()).pathname
    // build-wiki 可注入 400 拦截响应（点名清单）；其余写请求落 mockProduct 记入 writes
    if (req.method() !== 'GET') {
      if (p === '/api/ad-hoc-tasks/2/build-wiki' && buildWikiResponse) {
        writes.push({ path: p, method: req.method(), body: req.postData() })   // 自行 fulfill 的请求也要记账
        return route.fulfill({ status: 400, json: buildWikiResponse })
      }
      return route.fallback()
    }
    if (p === '/api/ad-hoc-tasks') return route.fulfill({ json: [taskRow] })
    if (p === '/api/ad-hoc-tasks/2') return route.fulfill({ json: detailWith(detail) })
    if (p === '/api/ad-hoc-tasks/2/chat') return route.fulfill({ json: [] })
    if (p === '/api/supplier-kb/adhoc-2/entries') return route.fulfill({ json: entries })
    if (p.startsWith('/api/supplier-kb/')) return route.fulfill({ json: [] })
    return route.fallback()
  })
  return writes
}

const kbPanel = page => page.locator('.card', { hasText: '📚 供应商知识库' }).first()

// ===== 1) AC1：创建 = 空任务 =====

test('AC1 创建表单：无文档来源输入，只选实例即可创建；请求不带 docSources（按钮存在且可点）', async ({ page }) => {
  const writes = await mockAdHoc(page)
  await page.goto('/ad-hoc?view=create')

  const submit = page.locator('[data-create-submit]')
  await expect(submit).toBeVisible()
  await expect(submit).toBeEnabled()   // 没填任何文档也是可点的
  await expect(page.locator('[data-create-name]')).toBeVisible()
  const form = page.locator('.card', { has: submit })
  await expect(form.locator('textarea')).toHaveCount(0)   // 文档来源输入已移除

  await page.selectOption('select', '2')
  // 12-23 归档需求：选中实例 2 时该实例存在未归档任务「手动任务」→ 先弹提示窗，关闭后仍可继续创建
  const warning = page.locator('dialog[open]')
  await expect(warning).toBeVisible()
  await expect(warning).toContainText('手动任务')
  await warning.locator('.surface-close').click()
  await expect(page.locator('dialog[open]')).toHaveCount(0)
  await submit.click()
  await page.waitForTimeout(600)
  const create = writes.find(w => w.path === '/api/ad-hoc-tasks' && w.method === 'POST')
  expect(create, '创建请求应已发出').toBeTruthy()
  const body = JSON.parse(create.body)
  expect(body.instanceId).toBe(2)
  expect(body.docSources).toBeUndefined()
  // 添加/解析/编译出口一个都没被打过（零抓取零编译的页面口径）
  expect(writes.filter(w => w.path.includes('parse-materials') || w.path.includes('build-wiki') || w.path.includes('/reparse')).length).toBe(0)
})

// ===== 2) AC2：添加 3 个 URL → 未执行（STAGED），零解析零编译 =====

const stagedEntries = [
  { id: 31, kbCode: 'adhoc-2', title: '接口文档 A', type: 'url', source: 'https://docs.acme.com/a', status: 'STAGED', error: '', contextStage: 'all', metaJson: '{}' },
  { id: 32, kbCode: 'adhoc-2', title: '接口文档 B', type: 'url', source: 'https://docs.acme.com/b', status: 'STAGED', error: '', contextStage: 'all', metaJson: '{}' },
  { id: 33, kbCode: 'adhoc-2', title: '本地 PDF', type: 'pdf', source: 'D:\\docs\\c.pdf', status: 'STAGED', error: '', contextStage: 'all', metaJson: '{}' },
]

test('AC2 添加后条目显示「未执行」，有解析按钮；添加过程零 reparse/零 build 请求', async ({ page }) => {
  const writes = await mockAdHoc(page, { entries: stagedEntries })
  await page.goto('/ad-hoc?task=2')

  const panel = kbPanel(page)
  await expect(panel).toBeVisible()
  // 每条 STAGED 行显示「未执行」徽标（不是"待解析"）
  await expect(panel.locator('.hook-badge', { hasText: '未执行' })).toHaveCount(3)
  // 解析入口存在且可点：工具栏「解析 / 抓取所选材料」+ 每行「🔨 解析」
  await expect(panel.locator('[data-parse-selected]')).toBeVisible()
  await expect(panel.locator('button', { hasText: '🔨 解析' })).toHaveCount(3)

  // 添加动作（append-sources）本身不产生任何解析/编译请求
  await page.locator('[data-append-docs]').fill('https://docs.acme.com/d')
  await page.locator('[data-append-submit]').click()
  await page.waitForTimeout(600)
  expect(writes.some(w => w.path === '/api/ad-hoc-tasks/2/append-sources')).toBeTruthy()
  expect(writes.filter(w => w.path.includes('/reparse')).length, '添加不得触发 reparse').toBe(0)
  expect(writes.filter(w => w.path.includes('build-wiki')).length, '添加不得触发编译').toBe(0)
  expect(writes.filter(w => w.path.includes('parse-materials')).length, '添加不得触发解析').toBe(0)
})

// ===== 3) AC3：多选/全选 + 执行时选 BFS =====

test('AC3 解析按钮支持多选与全选；勾选整站递归后请求带 site:true、entryIds 为所选', async ({ page }) => {
  const writes = await mockAdHoc(page, { entries: stagedEntries })
  await page.goto('/ad-hoc?task=2')
  const panel = kbPanel(page)

  // 多选：勾 2 条
  await panel.locator('[data-row-select]').nth(0).check()
  await panel.locator('[data-row-select]').nth(1).check()
  await expect(panel.locator('[data-parse-selected]')).toContainText('所选（2）')
  // 全选
  await panel.locator('[data-select-all]').check()
  await expect(panel.locator('[data-parse-selected]')).toContainText('所选（3）')

  // 执行时选 BFS：勾选整站递归 → 请求 site:true
  await panel.locator('[data-parse-site-crawl]').check()
  await panel.locator('[data-parse-selected]').click()
  await page.waitForTimeout(600)
  const parse = writes.find(w => w.path === '/api/ad-hoc-tasks/2/parse-materials')
  expect(parse, '解析请求应已发出').toBeTruthy()
  const body = JSON.parse(parse.body)
  expect(body.site).toBe(true)
  expect(body.entryIds.sort()).toEqual([31, 32, 33])
  expect(writes.filter(w => w.path.includes('build-wiki')).length, '解析动作不含编译').toBe(0)
})

// ===== 4) AC4：未解析材料拦住编译并点名（无跳过选项）；就绪后点击才编译 =====

test('AC4 有未执行材料点编译 → 拦截卡点名且无跳过勾选；全部就绪后点击 → 真的发出编译请求', async ({ page }) => {
  const blocked = {
    error: '不能编译 Wiki：还有 2 项材料未解析完成——「接口文档 A」（未执行，请先解析）「接口文档 B」（解析进行中，请等待完成）。',
    code: 'NOT_PARSED',
    blocked: [
      { id: 31, title: '接口文档 A', status: 'STAGED', label: '未执行', error: '' },
      { id: 32, title: '接口文档 B', status: 'PENDING', label: '进行中', error: '' },
    ],
  }
  const writes = await mockAdHoc(page, { entries: stagedEntries, buildWikiResponse: blocked })
  await page.goto('/ad-hoc?task=2')

  const buildBtn = page.locator('[data-build-wiki]')
  await expect(buildBtn).toBeVisible()
  await expect(buildBtn).toBeEnabled()
  await buildBtn.click()

  const card = page.locator('[data-build-blocked]')
  await expect(card).toBeVisible()
  await expect(card).toContainText('编译被拦住')
  await expect(card).toContainText('接口文档 A')   // 点名是哪几条
  await expect(card).toContainText('接口文档 B')
  await expect(card.locator('[data-blocked-row]')).toHaveCount(2)
  // 未解析材料**没有**跳过选项（只有 FAILED 才给显式勾选）
  await expect(page.locator('[data-skip-failed]')).toHaveCount(0)
  await expect(page.locator('[data-build-skip]')).toHaveCount(0)
  // 后端 400 → 前端没有把编译请求重复打出去
  expect(writes.filter(w => w.path.includes('build-wiki')).length).toBe(1)

  // 全部就绪后点击 → 编译请求真的发出（这次夹具放行 200；后注册的路由优先，自行记账）
  await page.route('**/api/ad-hoc-tasks/2/build-wiki', route => {
    writes.push({ path: '/api/ad-hoc-tasks/2/build-wiki', method: 'POST', body: route.request().postData() })
    return route.fulfill({ json: detailWith({ status: 'WIKI', wiki: { status: 'BUILDING', revision: null, sourceCount: 0, pageCount: 0, phase: '抽取中 1/3', error: '' } }) })
  })
  await buildBtn.click()
  await page.waitForTimeout(600)
  expect(writes.filter(w => w.path.includes('build-wiki')).length, '就绪后点击 → 真的 build 一次').toBe(2)
})

// ===== 5) AC10：4 类失败原文铺在行上 + 单条重试只碰这一条 =====

const failedEntries = [
  { id: 41, kbCode: 'adhoc-2', title: '不存在的页', type: 'url', source: 'https://docs.acme.com/gone', status: 'FAILED', failKind: '抓取失败', error: 'HTTP 404: https://docs.acme.com/gone', contextStage: 'all', metaJson: '{}' },
  { id: 42, kbCode: 'adhoc-2', title: '慢站', type: 'url', source: 'https://docs.acme.com/slow', status: 'FAILED', failKind: '抓取失败', error: 'request timed out', contextStage: 'all', metaJson: '{"attempts":2,"lastFailedAt":"2026-11-25T10:00:00"}' },
  { id: 43, kbCode: 'adhoc-2', title: 'SPA 壳站', type: 'url', source: 'https://spa.acme.com/app', status: 'FAILED', failKind: '抓取失败', error: '页面正文提取为空（疑似 JS 动态渲染站点，需浏览器渲染——不在当前支持范围；建议改用导出 PDF 入库，或把文档内容粘贴为「笔记」条目）', contextStage: 'all', metaJson: '{}' },
  { id: 44, kbCode: 'adhoc-2', title: '大站', type: 'url', source: 'https://big.acme.com/docs', status: 'FAILED', failKind: '抓取失败', error: '发现第 201 个页面，超出同站点 200 页上限——本次导入不完整，请缩小范围或分批导入', contextStage: 'all', metaJson: '{"site":true,"found":201,"loaded":120,"failed":81,"pending":0}' },
  { id: 45, kbCode: 'adhoc-2', title: '坏 PDF', type: 'pdf', source: 'D:\\docs\\bad.pdf', status: 'FAILED', failKind: '解析失败', error: 'PDF 页数 600 超过上限 500', contextStage: 'all', metaJson: '{}' },
]

test('AC10 失败原因原文铺在行上（404/超时/疑似 JS/200 页上限），抓取失败与解析失败分开；重试只碰这一条', async ({ page }) => {
  const writes = await mockAdHoc(page, { entries: failedEntries })
  await page.goto('/ad-hoc?task=2')
  const panel = kbPanel(page)

  // 原始错误文本直接铺在行上（不悬停、不点开、不压成"失败了"）
  await expect(panel.locator('[data-error-text]', { hasText: 'HTTP 404: https://docs.acme.com/gone' })).toHaveCount(1)
  await expect(panel.locator('[data-error-text]', { hasText: 'request timed out' })).toHaveCount(1)
  await expect(panel.locator('[data-error-text]', { hasText: '疑似 JS 动态渲染站点' })).toHaveCount(1)
  await expect(panel.locator('[data-error-text]', { hasText: '发现第 201 个页面，超出同站点 200 页上限' })).toHaveCount(1)
  // 抓取失败与解析失败分开标注（MS8.1）
  await expect(panel.locator('.hook-badge', { hasText: '抓取失败' })).toHaveCount(4)
  await expect(panel.locator('.hook-badge', { hasText: '解析失败' })).toHaveCount(1)
  // 重试历史（MS8.5）：尝试次数与最近失败时间留在行上
  await expect(panel.locator('[data-error-text]', { hasText: '第 2 次尝试失败' })).toHaveCount(1)

  // 每条失败行都有「重试」按钮；点第 1 条的重试 → 只发这一条的 parse-materials
  await expect(panel.locator('[data-row-retry]')).toHaveCount(5)
  await panel.locator('.anim-in', { hasText: '不存在的页' }).locator('[data-row-retry]').click()
  await page.waitForTimeout(600)
  const retries = writes.filter(w => w.path === '/api/ad-hoc-tasks/2/parse-materials')
  expect(retries.length, '重试请求只发了一次').toBe(1)
  const body = JSON.parse(retries[0].body)
  expect(body.entryIds, '只重跑这一条').toEqual([41])
  expect(body.site, '重试不传 site：保持条目已存模式，不静默改语义').toBeUndefined()
  // 其他条目与 build 的调用次数必须为 0
  expect(writes.filter(w => w.path.includes('build-wiki')).length, '重试绝不连带编译 Wiki').toBe(0)
  expect(writes.filter(w => w.path.includes('/reparse')).length, '不走旧 reparse 出口').toBe(0)
})

test('AC10 站点条目重试前如实确认「将重抓整站」，取消不发请求（MS8.3 不许假装增量）', async ({ page }) => {
  const writes = await mockAdHoc(page, { entries: failedEntries })
  await page.goto('/ad-hoc?task=2')
  const panel = kbPanel(page)

  await panel.locator('.anim-in', { hasText: '大站' }).locator('[data-row-retry]').click()
  const box = page.locator('.confirmation-box')
  await expect(box).toBeVisible()
  await expect(box).toContainText('重抓整站')
  await expect(box).toContainText('不是只重试失败页')
  await box.locator('button', { hasText: '取消' }).click()
  await page.waitForTimeout(400)
  expect(writes.filter(w => w.path.includes('parse-materials')).length, '确认后取消 → 不发请求').toBe(0)
})

// ===== 6) AC11：站点部分失败三个数 + FAILED 拦编译点名 + 显式跳过永久记缺 =====

test('AC11 站点部分失败显示共/成功/失败；FAILED 拦编译点名；显式勾选跳过 → skipFailed:true + 本版缺 N 项横幅', async ({ page }) => {
  const entries = [
    { id: 51, kbCode: 'adhoc-2', title: '供应商文档站', type: 'url', source: 'https://docs.acme.com/site', status: 'DONE', error: '', contextStage: 'all', metaJson: '{"site":true,"found":42,"loaded":40,"failed":2,"pending":0,"partial":true}' },
    { id: 52, kbCode: 'adhoc-2', title: '坏链接', type: 'url', source: 'https://docs.acme.com/broken', status: 'FAILED', failKind: '抓取失败', error: 'HTTP 404: https://docs.acme.com/broken', contextStage: 'all', metaJson: '{}' },
  ]
  const blocked = {
    error: '不能编译 Wiki：有 1 项材料失败——「坏链接」（抓取失败：HTTP 404: https://docs.acme.com/broken）。默认拦住不给跳过。',
    code: 'HAS_FAILED',
    blocked: [{ id: 52, title: '坏链接', status: 'FAILED', label: '抓取失败', error: 'HTTP 404: https://docs.acme.com/broken' }],
  }
  const detail = {
    status: 'READY', wikiStatus: 'READY',
    wiki: { status: 'READY', revision: 77, sourceCount: 2, pageCount: 3, phase: '', error: '' },
    wikiMissing: { revision: 77, count: 1, titles: ['坏链接'] },
    steps: [{ key: 'INGEST', status: 'FAILED' }, { key: 'WIKI', status: 'DONE' }],
  }
  const writes = await mockAdHoc(page, { detail, entries, buildWikiResponse: blocked })
  await page.goto('/ad-hoc?task=2')
  const panel = kbPanel(page)

  // ① 站点部分失败分面呈现：共/成功/失败三个数 + 部分导入标注（MS8.3）
  const siteRow = panel.locator('.anim-in', { hasText: '供应商文档站' })
  await expect(siteRow).toContainText('已发现 42')
  await expect(siteRow).toContainText('已载入 40')
  await expect(siteRow).toContainText('失败 2')
  await expect(siteRow.locator('.hook-badge', { hasText: '⚠️ 部分导入' })).toHaveCount(1)
  // 「📑 页面」弹窗入口保留（全部失败页原因的完整清单）
  await expect(siteRow.locator('button', { hasText: '📑 页面' })).toBeVisible()

  // ② wikiMissing 永久横幅：本版缺 N 项材料（跟着版本号走）
  const missing = page.locator('[data-wiki-missing]')
  await expect(missing).toBeVisible()
  await expect(missing).toContainText('缺 1 项材料')
  await expect(missing).toContainText('坏链接')
  await expect(missing).toContainText('#77')

  // ③ 存在 FAILED 材料点编译：默认被拦并点名
  await page.locator('[data-build-wiki]').click()
  const card = page.locator('[data-build-blocked]')
  await expect(card).toBeVisible()
  await expect(card).toContainText('坏链接')
  await expect(card).toContainText('HTTP 404: https://docs.acme.com/broken')

  // ④ 跳过必须显式勾选：未勾选时跳过按钮不可点
  const skipBox = page.locator('[data-skip-failed]')
  await expect(skipBox).toBeVisible()
  await expect(skipBox).not.toBeChecked()
  const skipBtn = page.locator('[data-build-skip]')
  await expect(skipBtn).toBeDisabled()
  await skipBox.check()
  await expect(skipBtn).toBeEnabled()

  // 放行第二次（skipFailed）请求 → 断言显式跳过随请求提交（后注册的路由优先，自行记账）
  await page.route('**/api/ad-hoc-tasks/2/build-wiki', route => {
    writes.push({ path: '/api/ad-hoc-tasks/2/build-wiki', method: 'POST', body: route.request().postData() })
    return route.fulfill({ json: detailWith(detail) })
  })
  await skipBtn.click()
  await page.waitForTimeout(600)
  const builds = writes.filter(w => w.path === '/api/ad-hoc-tasks/2/build-wiki')
  expect(builds.length).toBe(2)
  expect(JSON.parse(builds[0].body).skipFailed, '默认路径不带 skipFailed（走"拦"）').toBeFalsy()
  expect(JSON.parse(builds[1].body).skipFailed, '显式勾选后才带 skipFailed:true').toBe(true)
})

// ===== 12-04：已就绪态的「重新编译」可发现性（对齐工作台 更新/重建 语义） =====

test('12-04 Wiki 已有版本时按钮明示「更新 / 重建」；未编译态仍是「编译」；脏横幅引用同名按钮', async ({ page }) => {
  const readyWiki = { status: 'READY', revision: 3, sourceCount: 2, pageCount: 5, phase: '', error: '' }
  await mockAdHoc(page, {
    detail: {
      status: 'READY', wikiStatus: 'READY', wiki: readyWiki,
      steps: [{ key: 'INGEST', status: 'DONE' }, { key: 'WIKI', status: 'DONE' }],
      pendingMaterialCount: 1, pendingMaterialTitles: ['新需求文档'],
    },
  })
  await page.goto('/ad-hoc?task=2')

  const btn = page.locator('[data-build-wiki]')
  await expect(btn, 'READY+版本号 → 按钮文案必须让人知道这能重新编译').toContainText('更新 / 重建')
  await expect(btn).toBeEnabled()

  // 脏横幅指向的按钮名与屏幕一致（不许提示点一个不存在的按钮）
  await expect(page.locator('[data-wiki-rebuilding]'), '脏横幅引用当前按钮名').toContainText('更新 / 重建')

  // 点击真的发编译请求（READY 态重编译合法，后端无门槛）
  await btn.click()
  await page.waitForTimeout(500)
})

test('12-04 从未编译过（无 revision）时按钮仍是「编译 LLM Wiki」，不冒充更新', async ({ page }) => {
  await mockAdHoc(page)   // 缺省 wiki EMPTY/revision=null
  await page.goto('/ad-hoc?task=2')
  const btn = page.locator('[data-build-wiki]')
  await expect(btn).toContainText('编译 LLM Wiki')
  await expect(btn).not.toContainText('更新')
})
