import { test, expect } from '@playwright/test'
import { mockProduct, instances as baseInstances } from './fixtures'

/**
 * 「临时需求」归档与读取存档（12-23-adhoc-archive）页面级验证：
 * a) AC2 任务详情底部「📦 归档」→ 直接 POST /archive，提示并回到空闲页、刷新任务列表；
 * b) AC3 新建任务选中存在未归档需求的实例 → 弹窗逐个列出，可 × /「知道了，继续创建」关闭后继续创建；
 *    选中没有未归档需求的实例不弹窗；
 * c) AC5 读取存档成功：归档列表 → 选目标实例 → POST restore → 跳转 /ad-hoc?task=… 进入恢复后的详情；
 * d) AC6 磁盘无 session：restore 400 SESSION_MISSING → 弹窗内展示「读取不了存档…」，弹窗保留、URL 不跳转、任务不改；
 * e) 已归档详情只读：显示归档快照，隐藏补充材料/归档按钮，对话只读，编译按钮禁用。
 * 全部走 page.route 夹具，不打真实后端、不访问外网。
 */

test.describe.configure({ timeout: 90_000 })   // Z 盘冷启动首个用例可能超过默认 30s

const taskRow = {
  id: 2, name: '改历史接口字段', kbCode: 'adhoc-2', instanceId: 2, status: 'READY', wikiStatus: 'READY',
  error: '', running: false, blocked: false, archived: false, sessionId: 'sid-old-1',
  createdAt: '2026-12-22T09:00:00', updatedAt: '2026-12-22T09:30:00',
}

const CHATS = [
  { id: 1, taskId: 2, role: 'user', status: 'DONE', text: '给多酒店查价加上数量上限', createdAt: '2026-12-22T09:30:00' },
  { id: 2, taskId: 2, role: 'agent', status: 'DONE', text: '已按上限 20 家完成修改并通过校验。', createdAt: '2026-12-22T09:31:00' },
]

function detailWith(overrides = {}) {
  return {
    ...taskRow,
    instanceName: '接口分析 · Research',
    docSources: '',
    steps: [{ key: 'INGEST', status: 'DONE' }, { key: 'WIKI', status: 'DONE' }],
    wiki: { status: 'READY', revision: 3, sourceCount: 1, pageCount: 1, phase: '', error: '' },
    kbEntries: [],
    pendingQuestion: '', notifyError: '',
    pendingMaterialCount: 0, pendingMaterialTitles: [], pendingRemovalCount: 0,
    ...overrides,
  }
}

// ===== a) AC2：详情页底部归档 =====

test('AC2 任务详情底部有「📦 归档」：点击直接 POST /archive，成功提示并回到空闲页刷新列表', async ({ page }) => {
  const writes = await mockProduct(page)
  let listLoads = 0
  let archived = false
  await page.route('**/api/**', async route => {
    const req = route.request()
    const p = new URL(req.url()).pathname
    if (req.method() === 'POST' && p === '/api/ad-hoc-tasks/2/archive') {
      writes.push({ path: p, method: 'POST', body: req.postData() })
      archived = true
      return route.fulfill({
        json: detailWith({
          archived: true, archivedAt: '2026-12-23T10:00:00', archivedInstanceId: 2,
          archivedInstanceName: '接口分析 · Research', archivedSessionDir: '/workspace/research',
        }),
      })
    }
    if (req.method() !== 'GET') return route.fallback()
    if (p === '/api/ad-hoc-tasks') { listLoads += 1; return route.fulfill({ json: archived ? [] : [taskRow] }) }
    if (p === '/api/ad-hoc-tasks/2') return route.fulfill({ json: detailWith() })
    if (p === '/api/ad-hoc-tasks/2/chat') return route.fulfill({ json: CHATS })
    if (p.startsWith('/api/supplier-kb/')) return route.fulfill({ json: [] })
    return route.fallback()
  })

  await page.goto('/ad-hoc?task=2')
  // 头部归档按钮：未归档任务打开详情首屏即可见（无需滚动），文案含「归档」
  const topBtn = page.locator('[data-archive-button-top]')
  await expect(topBtn).toBeVisible({ timeout: 30_000 })
  await expect(topBtn).toContainText('归档')
  const topBox = await topBtn.boundingBox()
  const viewport = page.viewportSize()
  expect(topBox && topBox.y >= 0 && topBox.y < viewport.height, '头部归档按钮应在首屏视口内').toBe(true)

  const btn = page.locator('[data-archive-button]')
  await expect(btn).toBeVisible({ timeout: 30_000 })
  await expect(btn).toContainText('归档')

  // 归档区位于知识库面板（KbPanel）之后，即页面最下面
  const belowKb = await page.evaluate(() => {
    const kb = [...document.querySelectorAll('.card')].find(c => c.textContent.includes('📚 供应商知识库'))
    const archive = document.querySelector('[data-archive-panel]')
    if (!kb || !archive) return false
    return !!(kb.compareDocumentPosition(archive) & Node.DOCUMENT_POSITION_FOLLOWING)
  })
  expect(belowKb, '归档区域应在 KbPanel 之后（页面最下面）').toBe(true)

  const beforeLoads = listLoads
  await btn.click()
  await expect(page).toHaveURL(/\/ad-hoc$/)
  await expect(page.locator('.toast')).toContainText('已归档')
  const archiveReqs = writes.filter(w => w.path === '/api/ad-hoc-tasks/2/archive' && w.method === 'POST')
  expect(archiveReqs.length, '归档请求应只发一次').toBe(1)
  await expect.poll(() => listLoads).toBeGreaterThan(beforeLoads)
  await expect(page.locator('.task-row')).toHaveCount(0)
})

// ===== b) AC3：新建任务未归档提示弹窗（不阻塞） =====

test('AC3 新建选中实例存在未归档需求：弹窗列出并可关闭继续创建；无未归档实例不弹窗', async ({ page }) => {
  const writes = await mockProduct(page)
  const allInstances = [...baseInstances, { id: 3, name: '空闲测试实例', enabled: true, claudeWorkingDir: '/workspace/three', claudeModel: '' }]
  const unarchived = [
    { ...taskRow, id: 2, name: '未归档任务甲', instanceId: 2 },
    { ...taskRow, id: 3, name: '未归档任务乙', instanceId: 2, status: 'DRAFT' },
  ]
  await page.route('**/api/**', async route => {
    const req = route.request()
    if (req.method() !== 'GET') return route.fallback()
    const u = new URL(req.url()), p = u.pathname
    if (p === '/api/instances') return route.fulfill({ json: allInstances })
    if (p === '/api/ad-hoc-tasks') {
      const inst = u.searchParams.get('instanceId')
      return route.fulfill({ json: inst === '2' ? unarchived : [] })
    }
    if (p === '/api/ad-hoc-tasks/archived') return route.fulfill({ json: [] })
    return route.fallback()
  })

  await page.goto('/ad-hoc?view=create')
  const select = page.locator('select')
  await expect(select).toBeVisible({ timeout: 30_000 })

  await select.selectOption('2')
  const dialog = page.locator('dialog[open]')
  const warning = page.locator('[data-unarchived-warning]')
  await expect(dialog).toBeVisible()
  await expect(warning).toContainText('未归档任务甲')
  await expect(warning).toContainText('未归档任务乙')
  await expect(warning).toContainText('全新')
  await expect(warning.locator('[data-unarchived-row]')).toHaveCount(2)

  // × 关闭后不阻塞、不清空已选实例
  await dialog.locator('.surface-close').click()
  await expect(page.locator('dialog[open]')).toHaveCount(0)
  await expect(select).toHaveValue('2')

  // 选择没有未归档需求的实例 → 不弹窗
  await select.selectOption('3')
  await page.waitForTimeout(400)
  await expect(page.locator('[data-unarchived-warning]')).toHaveCount(0)

  // 切回有未归档的实例 → 再次弹出，用「知道了，继续创建」关闭
  await select.selectOption('2')
  await expect(page.locator('[data-unarchived-warning]')).toBeVisible()
  await page.locator('[data-unarchived-continue]').click()
  await expect(page.locator('dialog[open]')).toHaveCount(0)

  // 关闭后提交按钮照常可用并发出创建请求
  const submit = page.locator('[data-create-submit]')
  await expect(submit).toBeEnabled()
  await submit.click()
  await expect.poll(() => writes.filter(w => w.path === '/api/ad-hoc-tasks' && w.method === 'POST').length).toBe(1)
  const create = writes.find(w => w.path === '/api/ad-hoc-tasks' && w.method === 'POST')
  expect(JSON.parse(create.body).instanceId).toBe(2)
})

// ===== c) AC5：读取存档成功 =====

test('AC5 读取存档成功：选择归档记录与目标实例 → POST restore → 跳转 /ad-hoc?task=2 并显示恢复后的详情', async ({ page }) => {
  const writes = await mockProduct(page)
  const archivedRow = {
    id: 2, taskId: 2, name: '已归档任务', instanceId: 2, instanceName: '接口分析 · Research',
    sessionId: 'sid-old-1', workingDir: '/workspace/research', status: 'READY', wikiStatus: 'READY',
    archivedAt: '2026-12-23T10:00:00', createdAt: '2026-12-22T09:00:00', updatedAt: '2026-12-22T09:30:00', chatCount: 3,
  }
  let restored = false
  await page.route('**/api/**', async route => {
    const req = route.request(), p = new URL(req.url()).pathname
    if (req.method() === 'POST' && p === '/api/ad-hoc-tasks/2/restore') {
      writes.push({ path: p, method: 'POST', body: req.postData() })
      restored = true
      return route.fulfill({ json: detailWith({ archived: false, sessionId: 'sid-old-1', instanceId: 2, instanceName: '接口分析 · Research' }) })
    }
    if (req.method() !== 'GET') return route.fallback()
    if (p === '/api/ad-hoc-tasks/archived') return route.fulfill({ json: restored ? [] : [archivedRow] })
    if (p === '/api/ad-hoc-tasks') return route.fulfill({ json: restored ? [taskRow] : [] })
    if (p === '/api/ad-hoc-tasks/2') return route.fulfill({ json: detailWith({ archived: false, sessionId: 'sid-old-1', instanceId: 2, instanceName: '接口分析 · Research' }) })
    if (p === '/api/ad-hoc-tasks/2/chat') return route.fulfill({ json: CHATS })
    if (p.startsWith('/api/supplier-kb/')) return route.fulfill({ json: [] })
    return route.fallback()
  })

  await page.goto('/ad-hoc')
  const openBtn = page.locator('[data-archives-button]')
  await expect(openBtn).toBeVisible({ timeout: 30_000 })
  await openBtn.click()

  const dialog = page.locator('[data-archive-dialog]')
  await expect(dialog).toBeVisible()
  const row = dialog.locator('[data-archive-row="2"]')
  await expect(row).toBeVisible()
  await expect(row).toContainText('已归档任务')
  await expect(row).toContainText('sid-old-1')
  await expect(row).toContainText('接口分析 · Research')
  // 默认选中第一条 → 详情展示 sessionId 与原工作目录
  await expect(row).toHaveClass(/selected/)
  await expect(dialog.locator('[data-archive-session]')).toContainText('sid-old-1')
  await expect(dialog.locator('[data-archive-workdir]')).toContainText('/workspace/research')

  const restoreSubmit = dialog.locator('[data-restore-submit]')
  await expect(restoreSubmit).toBeDisabled()
  await dialog.locator('[data-restore-instance]').selectOption('2')
  await expect(restoreSubmit).toBeEnabled()
  await restoreSubmit.click()

  await expect(page).toHaveURL(/\/ad-hoc\?task=2$/)
  await expect(page.locator('dialog[open]')).toHaveCount(0)
  const restores = writes.filter(w => w.path === '/api/ad-hoc-tasks/2/restore' && w.method === 'POST')
  expect(restores.length).toBe(1)
  expect(JSON.parse(restores[0].body)).toEqual({ instanceId: 2 })

  await expect(page.locator('.adhoc-page')).toContainText('改历史接口字段')
  await expect(page.locator('[data-archive-button]')).toBeVisible()   // 恢复后重新回到未归档态
  await expect(page.locator('[data-chat-body]')).toContainText('已按上限 20 家完成修改并通过校验')
})

// ===== d) AC6：磁盘无 session 失败 =====

test('AC6 读取存档磁盘无 session：弹窗内展示「读取不了存档」错误，弹窗保留、不跳转、任务不改', async ({ page }) => {
  const writes = await mockProduct(page)
  const archivedRow = {
    id: 2, taskId: 2, name: '已归档任务', instanceId: 2, instanceName: '接口分析 · Research',
    sessionId: 'sid-x', workingDir: '/workspace/research', status: 'READY', wikiStatus: 'READY',
    archivedAt: '2026-12-23T10:00:00', createdAt: '2026-12-22T09:00:00', updatedAt: '2026-12-22T09:30:00', chatCount: 1,
  }
  await page.route('**/api/**', async route => {
    const req = route.request(), p = new URL(req.url()).pathname
    if (req.method() === 'POST' && p === '/api/ad-hoc-tasks/2/restore') {
      writes.push({ path: p, method: 'POST', body: req.postData() })
      return route.fulfill({
        status: 400,
        json: { error: '读取不了存档：磁盘中已找不到该 session 文件（sessionId=sid-x）', code: 'SESSION_MISSING' },
      })
    }
    if (req.method() !== 'GET') return route.fallback()
    if (p === '/api/ad-hoc-tasks/archived') return route.fulfill({ json: [archivedRow] })
    if (p === '/api/ad-hoc-tasks') return route.fulfill({ json: [] })
    if (p.startsWith('/api/supplier-kb/')) return route.fulfill({ json: [] })
    return route.fallback()
  })

  await page.goto('/ad-hoc')
  await page.locator('[data-archives-button]').click()
  const dialog = page.locator('[data-archive-dialog]')
  await expect(dialog).toBeVisible()
  await dialog.locator('[data-restore-instance]').selectOption('2')
  await dialog.locator('[data-restore-submit]').click()

  const err = dialog.locator('[data-restore-error]')
  await expect(err).toBeVisible()
  await expect(err).toContainText('读取不了存档')
  await expect(err).toContainText('sid-x')
  // 弹窗保持打开、记录仍选中，允许换实例重试；URL 不跳转
  await expect(dialog).toBeVisible()
  await expect(dialog.locator('[data-archive-row="2"]')).toHaveClass(/selected/)
  await expect(page).toHaveURL(/\/ad-hoc$/)
  await expect(page.locator('.toast')).toContainText('读取不了存档')
  const restores = writes.filter(w => w.path === '/api/ad-hoc-tasks/2/restore' && w.method === 'POST')
  expect(restores.length).toBe(1)
})

// ===== e) 已归档详情只读 =====

test('已归档详情只读：展示归档快照，隐藏补充材料与归档按钮，对话只读，编译按钮禁用', async ({ page }) => {
  await mockProduct(page)
  const archivedDetail = detailWith({
    archived: true, archivedAt: '2026-12-23T10:00:00', archivedInstanceId: 2,
    archivedInstanceName: '接口分析 · Research', archivedSessionDir: '/workspace/research', sessionId: 'sid-old-1',
  })
  await page.route('**/api/**', async route => {
    const req = route.request()
    if (req.method() !== 'GET') return route.fallback()
    const p = new URL(req.url()).pathname
    if (p === '/api/ad-hoc-tasks') return route.fulfill({ json: [] })
    if (p === '/api/ad-hoc-tasks/2') return route.fulfill({ json: archivedDetail })
    if (p === '/api/ad-hoc-tasks/2/chat') return route.fulfill({ json: CHATS })
    if (p.startsWith('/api/supplier-kb/')) return route.fulfill({ json: [] })
    return route.fallback()
  })

  await page.goto('/ad-hoc?task=2')
  const info = page.locator('[data-archived-info]')
  await expect(info).toBeVisible({ timeout: 30_000 })
  await expect(info).toContainText('#2')
  await expect(info).toContainText('接口分析 · Research')
  await expect(info).toContainText('sid-old-1')
  await expect(info).toContainText('/workspace/research')
  await expect(info).toContainText('2026-12-23 10:00:00')

  await expect(page.locator('[data-archive-button]')).toHaveCount(0)
  await expect(page.locator('[data-archive-button-top]')).toHaveCount(0)
  await expect(page.locator('[data-append-sources]')).toHaveCount(0)
  await expect(page.locator('[data-build-wiki]')).toBeDisabled()

  // 归档对话只读：历史仍可查看，但无输入框与发送按钮
  await expect(page.locator('[data-chat-archived]')).toBeVisible()
  await expect(page.locator('[data-chat-archived]')).toContainText('已归档，对话只读')
  await expect(page.locator('[data-chat-input]')).toHaveCount(0)
  await expect(page.locator('[data-chat-body]')).toContainText('已按上限 20 家完成修改并通过校验')
  await expect(page.locator('.adhoc-page')).toContainText('📦 已归档')
})