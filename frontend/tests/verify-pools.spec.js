import { test, expect } from '@playwright/test'
import { mockProduct } from './fixtures'

/**
 * verify 工作池页面（12-23-verify-verify-pool）：
 * 全部 API 走 playright mock，不调真实后端 / 模型 / antcli。
 * 覆盖：侧边栏导航与两池切换、创建校验、GEN/TEST 创建请求体、轮询状态更新与详情渲染、
 * 创建失败展示后端 error、移动端不横向溢出。
 */

const instances = [
  { id: 1, name: '供应商联调 · Sandbox', enabled: true, claudeWorkingDir: '/workspace/supplier-v2' },
  { id: 2, name: '接口分析 · Research', enabled: true, claudeWorkingDir: '/workspace/research', shellWorkingDir: '/workspace/research' },
]

const genTask = {
  id: 12, kind: 'GEN', title: '生产接口字段核对',
  requirement: '查询生产环境供应商列表接口，确认字段变更并给出结论。',
  instanceId: 1, instanceName: '供应商联调 · Sandbox', status: 'DONE',
  result: '## 结论\n\n字段无变更。', tools: [], elapsedMs: 1200,
  createdAt: '2026-12-22T10:00:00', startedAt: '2026-12-22T10:00:01', finishedAt: '2026-12-22T10:00:02',
}

const testTask = {
  id: 21, kind: 'TEST', title: '取消接口端到端验证',
  requirement: '测试取消接口必须携带供应商订单号。',
  instanceId: 2, instanceName: '接口分析 · Research', status: 'PENDING',
  result: '', tools: [], elapsedMs: 0,
  createdAt: '2026-12-23T09:00:00', startedAt: null, finishedAt: null,
}

const failedTask = {
  id: 13, kind: 'GEN', title: '失败任务示例',
  requirement: '查询一个不存在的接口。',
  instanceId: 2, instanceName: '接口分析 · Research', status: 'FAILED',
  result: '❌ antcli 未登录，请先执行登录', tools: [], elapsedMs: 800,
  createdAt: '2026-12-23T08:00:00', startedAt: '2026-12-23T08:00:01', finishedAt: '2026-12-23T08:00:02',
}

async function mockVerify(page, options = {}) {
  await mockProduct(page)
  const writes = []
  const hits = { list: [], detail: [] }
  await page.route('**/api/**', async route => {
    const req = route.request()
    const url = new URL(req.url())
    const p = url.pathname
    const method = req.method()

    if (p === '/api/verify/tasks' && method === 'GET') {
      const kind = url.searchParams.get('kind') || ''
      hits.list.push(kind)
      if (typeof options.onList === 'function') {
        return route.fulfill({ json: options.onList(kind, hits.list.length) })
      }
      const source = options.tasksByKind || {}
      return route.fulfill({ json: Array.isArray(source) ? source : (source[kind] || []) })
    }

    if (p === '/api/verify/tasks' && method === 'POST') {
      const body = JSON.parse(req.postData() || '{}')
      writes.push(body)
      let result
      if (typeof options.onCreate === 'function') {
        result = options.onCreate(body, writes.length)
      } else {
        result = {
          id: 900 + writes.length, ...body,
          title: body.title || String(body.requirement || '').slice(0, 40),
          status: 'PENDING', result: '', tools: [], elapsedMs: 0,
          createdAt: '2026-12-23T21:00:00', startedAt: null, finishedAt: null,
        }
      }
      if (result && result.error) return route.fulfill({ status: 400, json: { error: result.error } })
      return route.fulfill({ json: result })
    }

    const detailMatch = p.match(/^\/api\/verify\/tasks\/(\d+)$/)
    if (detailMatch && method === 'GET') {
      const id = Number(detailMatch[1])
      hits.detail.push(id)
      let detail
      if (typeof options.onDetail === 'function') detail = options.onDetail(id, hits.detail.length)
      else if (options.details) detail = options.details[id]
      if (!detail) return route.fulfill({ status: 404, json: { error: '任务不存在' } })
      return route.fulfill({ json: detail })
    }

    return route.fallback()
  })
  return { writes, hits }
}

test('侧边栏 verify 入口进入 /verify，生成池子/测试池子可切换并分别加载列表', async ({ page }) => {
  const mock = await mockVerify(page, {
    tasksByKind: { GEN: [genTask, failedTask], TEST: [testTask] },
    details: { 12: genTask, 13: failedTask, 21: testTask },
  })
  await page.goto('/')
  const navLink = page.getByRole('link', { name: 'verify' })
  await expect(navLink).toBeVisible({ timeout: 30_000 })
  await navLink.click()

  await expect(page).toHaveURL(/\/verify$/)
  await expect(page.getByRole('heading', { level: 1, name: 'verify' })).toBeVisible()
  await expect(page).toHaveTitle('verify · 协作工作台')

  // 默认生成池子
  const genRow = page.locator('[data-task-id="12"]')
  await expect(genRow).toBeVisible({ timeout: 30_000 })
  await expect(genRow).toContainText('生产接口字段核对')
  await expect(genRow).toContainText('已完成')
  await expect(genRow).toContainText('供应商联调 · Sandbox')
  await expect(genRow).toContainText('创建：2026-12-22 10:00')
  await expect(genRow).toContainText('耗时：1.2s')
  const failedRow = page.locator('[data-task-id="13"]')
  await expect(failedRow).toContainText('失败任务示例')
  await expect(failedRow).toContainText('失败')
  expect(mock.hits.list).toContain('GEN')

  // 切到测试池子
  await page.locator('[data-pool="TEST"]').click()
  const testRow = page.locator('[data-task-id="21"]')
  await expect(testRow).toBeVisible()
  await expect(testRow).toContainText('取消接口端到端验证')
  await expect(testRow).toContainText('排队中')
  await expect(testRow).toContainText('接口分析 · Research')
  await expect(page.locator('[data-task-id="12"]')).toHaveCount(0)
  expect(mock.hits.list).toContain('TEST')
  await expect(page.locator('[data-verify-idle]')).toBeVisible()

  // 点击任务查看详情（PENDING + 空回复占位）
  await testRow.click()
  const detail = page.locator('[data-verify-detail]')
  await expect(detail).toBeVisible()
  await expect(detail.locator('[data-verify-detail-title]')).toHaveText('取消接口端到端验证')
  await expect(detail.locator('[data-verify-kind]')).toHaveText('测试池子')
  await expect(detail.locator('[data-verify-instance-name]')).toHaveText('接口分析 · Research')
  await expect(detail.locator('[data-verify-status]')).toHaveText('排队中')
  await expect(detail.locator('[data-verify-requirement-text]')).toHaveText('测试取消接口必须携带供应商订单号。')
  await expect(detail.locator('[data-verify-created]')).toHaveText('2026-12-23 09:00:00')
  await expect(detail.locator('[data-verify-started]')).toHaveText('—')
  await expect(detail.locator('[data-verify-finished]')).toHaveText('—')
  await expect(detail.locator('[data-verify-result-empty]')).toContainText('排队')
  await expect(detail.locator('[data-verify-tools-empty]')).toBeVisible()

  // 切回生成池子：选中态清空，列表加载生成任务；刷新按钮重新拉取
  await page.locator('[data-pool="GEN"]').click()
  await expect(page.locator('[data-task-id="12"]')).toBeVisible()
  await expect(page.locator('[data-verify-idle]')).toBeVisible()
  const listHitsBefore = mock.hits.list.length
  await page.locator('[data-verify-refresh]').click()
  await expect.poll(() => mock.hits.list.length).toBeGreaterThan(listHitsBefore)
})

test('创建校验：空需求或未选实例时不发请求并提示', async ({ page }) => {
  const mock = await mockVerify(page, { tasksByKind: { GEN: [], TEST: [] } })
  await page.goto('/verify')

  // 全部为空：先提示需求必填
  await page.locator('[data-verify-submit]').click()
  await expect(page.locator('.toast-error')).toContainText('请填写自然语言需求')
  expect(mock.writes).toHaveLength(0)

  // 只填需求、不选实例：提示绑定实例必选
  await page.locator('[data-verify-requirement]').fill('查询生产环境供应商列表')
  await page.locator('[data-verify-submit]').click()
  await expect(page.locator('.toast-error')).toContainText('请选择绑定实例')
  expect(mock.writes).toHaveLength(0)

  // 只选实例、需求为空：仍被拦住
  await page.locator('[data-verify-requirement]').fill('')
  await page.locator('[data-verify-instance]').selectOption('1')
  await page.locator('[data-verify-submit]').click()
  await expect(page.locator('.toast-error')).toContainText('请填写自然语言需求')
  expect(mock.writes).toHaveLength(0)
})

test('在生成池子与测试池子分别创建任务，POST body 正确且成功后清空表单并选中新任务', async ({ page }) => {
  const tasksByKind = { GEN: [], TEST: [] }
  const details = {}
  const mock = await mockVerify(page, {
    tasksByKind,
    details,
    onCreate: (body) => {
      const id = 100 + mock.writes.length
      const task = {
        id, kind: body.kind,
        title: body.title || String(body.requirement || '').slice(0, 40),
        requirement: body.requirement, instanceId: body.instanceId,
        instanceName: body.instanceId === 1 ? '供应商联调 · Sandbox' : '接口分析 · Research',
        status: 'PENDING', result: '', tools: [], elapsedMs: 0,
        createdAt: '2026-12-23T21:00:00', startedAt: null, finishedAt: null,
      }
      tasksByKind[body.kind].unshift(task)
      details[id] = task
      return task
    },
  })
  await page.goto('/verify')
  await expect(page.locator('[data-verify-empty]')).toBeVisible({ timeout: 30_000 })

  // ===== 生成池子：带标题创建 =====
  await page.locator('[data-verify-title]').fill('核对供应商列表')
  await page.locator('[data-verify-requirement]').fill('查询生产环境供应商列表并汇总字段变更')
  await expect(page.locator('[data-verify-instance] option')).toHaveCount(3) // （请选择） + 2 个启用实例
  await page.locator('[data-verify-instance]').selectOption('1')
  await page.locator('[data-verify-submit]').click()

  await expect.poll(() => mock.writes.length).toBe(1)
  expect(mock.writes[0]).toEqual({
    kind: 'GEN',
    title: '核对供应商列表',
    requirement: '查询生产环境供应商列表并汇总字段变更',
    instanceId: 1,
  })
  await expect(page.locator('.toast-success')).toContainText('任务已创建')
  await expect(page.locator('[data-verify-title]')).toHaveValue('')
  await expect(page.locator('[data-verify-requirement]')).toHaveValue('')
  await expect(page.locator('[data-verify-instance]')).toHaveValue('')

  const genRow = page.locator('[data-task-id="101"]')
  await expect(genRow).toBeVisible()
  await expect(genRow).toHaveAttribute('aria-current', 'true')
  await expect(genRow).toContainText('核对供应商列表')
  await expect(genRow).toContainText('排队中')
  const genDetail = page.locator('[data-verify-detail]')
  await expect(genDetail.locator('[data-verify-detail-title]')).toHaveText('核对供应商列表')
  await expect(genDetail.locator('[data-verify-kind]')).toHaveText('生成池子')
  await expect(genDetail.locator('[data-verify-instance-name]')).toHaveText('供应商联调 · Sandbox')

  // ===== 测试池子：标题留空创建 =====
  await page.locator('[data-pool="TEST"]').click()
  await expect(page.locator('[data-verify-empty]')).toBeVisible()
  await page.locator('[data-verify-requirement]').fill('本地启动 SupplierV2 验证取消接口携带订单号')
  await page.locator('[data-verify-instance]').selectOption('2')
  await page.locator('[data-verify-submit]').click()

  await expect.poll(() => mock.writes.length).toBe(2)
  expect(mock.writes[1]).toEqual({
    kind: 'TEST',
    title: null,
    requirement: '本地启动 SupplierV2 验证取消接口携带订单号',
    instanceId: 2,
  })
  await expect(page.locator('[data-verify-title]')).toHaveValue('')
  await expect(page.locator('[data-verify-requirement]')).toHaveValue('')
  await expect(page.locator('[data-verify-instance]')).toHaveValue('')

  const testRow = page.locator('[data-task-id="102"]')
  await expect(testRow).toBeVisible()
  await expect(testRow).toHaveAttribute('aria-current', 'true')
  const testDetail = page.locator('[data-verify-detail]')
  await expect(testDetail.locator('[data-verify-kind]')).toHaveText('测试池子')
  await expect(testDetail.locator('[data-verify-requirement-text]')).toHaveText('本地启动 SupplierV2 验证取消接口携带订单号')

  // 切回生成池子：任务仍在且表单保持已清空
  await page.locator('[data-pool="GEN"]').click()
  await expect(page.locator('[data-task-id="101"]')).toBeVisible()
  await expect(page.locator('[data-task-id="102"]')).toHaveCount(0)
  await expect(page.locator('[data-verify-title]')).toHaveValue('')
})

test('轮询：列表与详情从 RUNNING 更新为 DONE，详情展示需求、工具摘要与最终 Markdown，终态后停止轮询', async ({ page }) => {
  test.setTimeout(60_000)
  const running = {
    id: 201, kind: 'GEN', title: '查询供应商列表',
    requirement: '查询生产环境供应商列表接口并输出关键字段。',
    instanceId: 1, instanceName: '供应商联调 · Sandbox', status: 'RUNNING',
    result: '',
    tools: [{ name: 'Bash', detail: 'antcli supplier list --json', status: 'RUNNING', elapsedMs: 0 }],
    elapsedMs: 0,
    createdAt: '2026-12-23T20:00:00', startedAt: '2026-12-23T20:00:02', finishedAt: null,
  }
  const done = {
    ...running,
    status: 'DONE',
    result: '## 结论\n\n- 执行命令：`antcli supplier list --json`\n- 结果：**成功**\n\n| 项 | 值 |\n| --- | --- |\n| 数量 | 3 |',
    tools: [
      { name: 'Bash', detail: 'antcli supplier list --json', status: 'SUCCESS', elapsedMs: 4200 },
      { name: 'Read', detail: 'logs/supplier.log', status: 'ERROR', elapsedMs: 120 },
    ],
    elapsedMs: 5320,
    startedAt: '2026-12-23T20:00:02', finishedAt: '2026-12-23T20:00:07',
  }
  let firstHitAt = null
  const noteHit = () => { if (firstHitAt == null) firstHitAt = Date.now() }
  const current = () => {
    noteHit()
    return firstHitAt != null && Date.now() - firstHitAt > 2000 ? done : running
  }
  const mock = await mockVerify(page, {
    onList: () => [current()],
    onDetail: id => (id === 201 ? current() : null),
  })

  await page.goto('/verify')
  const row = page.locator('[data-task-id="201"]')
  await expect(row).toBeVisible({ timeout: 30_000 })
  await expect(row.locator('[data-verify-status]')).toContainText('执行中')
  await expect(page.locator('[data-verify-polling]')).toBeVisible()

  await row.click()
  const detail = page.locator('[data-verify-detail]')
  await expect(detail).toBeVisible()
  await expect(detail.locator('[data-verify-status]')).toContainText('执行中')
  await expect(detail.locator('[data-verify-requirement-text]')).toHaveText('查询生产环境供应商列表接口并输出关键字段。')
  await expect(detail.locator('[data-verify-result-empty]')).toContainText('执行中')

  // 2.5s 轮询后变 DONE
  await expect(row.locator('[data-verify-status]')).toHaveText('已完成', { timeout: 10_000 })
  await expect(detail.locator('[data-verify-status]')).toHaveText('已完成', { timeout: 10_000 })
  await expect(page.locator('[data-verify-polling]')).toHaveCount(0)

  // 详情：时间、耗时、工具摘要、Markdown
  await expect(detail.locator('[data-verify-created]')).toHaveText('2026-12-23 20:00:00')
  await expect(detail.locator('[data-verify-started]')).toHaveText('2026-12-23 20:00:02')
  await expect(detail.locator('[data-verify-finished]')).toHaveText('2026-12-23 20:00:07')
  await expect(detail.locator('[data-verify-elapsed]')).toHaveText('5.3s')
  await expect(detail.locator('[data-verify-tools-count]')).toHaveText('2')
  const tools = detail.locator('[data-verify-tool]')
  await expect(tools).toHaveCount(2)
  await expect(tools.nth(0)).toContainText('Bash')
  await expect(tools.nth(0)).toContainText('antcli supplier list --json')
  await expect(tools.nth(0)).toContainText('成功')
  await expect(tools.nth(0)).toContainText('4.2s')
  await expect(tools.nth(1)).toContainText('Read')
  await expect(tools.nth(1)).toContainText('失败')

  const result = detail.locator('[data-verify-result]')
  await expect(result.locator('h2')).toHaveText('结论')
  await expect(result.locator('code').first()).toContainText('antcli supplier list --json')
  await expect(result.locator('strong')).toHaveText('成功')
  await expect(result.locator('table')).toBeVisible()
  await expect(result.locator('td')).toContainText(['数量', '3'])
  await expect(detail.locator('[data-verify-result-empty]')).toHaveCount(0)

  // 终态后详情停止轮询：静置 3 秒不再产生新的详情请求
  const detailHitsAtDone = mock.hits.detail.filter(id => id === 201).length
  await page.waitForTimeout(3200)
  expect(mock.hits.detail.filter(id => id === 201).length).toBe(detailHitsAtDone)
})

test('创建失败时用 Toast 展示后端 error，保留表单内容', async ({ page }) => {
  const mock = await mockVerify(page, {
    tasksByKind: { GEN: [], TEST: [] },
    onCreate: () => ({ error: '执行实例已停用，请选择可用实例' }),
  })
  await page.goto('/verify')
  await page.locator('[data-verify-title]').fill('会被拒绝的任务')
  await page.locator('[data-verify-requirement]').fill('查询生产环境接口')
  await page.locator('[data-verify-instance]').selectOption('1')
  await page.locator('[data-verify-submit]').click()

  await expect.poll(() => mock.writes.length).toBe(1)
  await expect(page.locator('.toast-error')).toContainText('执行实例已停用，请选择可用实例')
  await expect(page.locator('.toast-success')).toHaveCount(0)
  await expect(page.locator('[data-verify-title]')).toHaveValue('会被拒绝的任务')
  await expect(page.locator('[data-verify-requirement]')).toHaveValue('查询生产环境接口')
  await expect(page.locator('[data-verify-instance]')).toHaveValue('1')
  await expect(page.locator('[data-verify-idle]')).toBeVisible()
  await expect(page.locator('[data-verify-empty]')).toBeVisible()
})

test('移动端 375px 下列表与详情不横向溢出（长需求/工具摘要/Markdown）', async ({ page }) => {
  test.setTimeout(60_000)
  await page.setViewportSize({ width: 375, height: 812 })
  const longText = 'https://example.com/' + 'very-long-unbroken-path-segment-'.repeat(10)
  const mobileTask = {
    id: 301, kind: 'TEST', title: '移动端长内容任务标题'.repeat(3),
    requirement: `请验证：${longText}`,
    instanceId: 1, instanceName: '供应商联调 · Sandbox', status: 'DONE',
    result: '## 结果\n\n```bash\n' + longText + '\n```\n\n| 列一 | 列二 | 列三 | 列四 |\n| --- | --- | --- | --- |\n| ' + '很长内容'.repeat(8) + ' | b | c | d |',
    tools: [{ name: 'Bash', detail: longText, status: 'SUCCESS', elapsedMs: 4200 }],
    elapsedMs: 5320,
    createdAt: '2026-12-23T20:00:00', startedAt: '2026-12-23T20:00:02', finishedAt: '2026-12-23T20:00:07',
  }
  await mockVerify(page, { tasksByKind: { GEN: [], TEST: [mobileTask] }, details: { 301: mobileTask } })
  await page.goto('/verify')
  await page.locator('[data-pool="TEST"]').click()
  const row = page.locator('[data-task-id="301"]')
  await expect(row).toBeVisible({ timeout: 30_000 })
  await row.click()
  await expect(page.locator('[data-verify-detail]')).toBeVisible()
  await expect(page.locator('[data-verify-result]')).toBeVisible()
  const overflow = await page.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    innerWidth: window.innerWidth,
  }))
  expect(overflow.scrollWidth).toBeLessThanOrEqual(overflow.innerWidth + 1)
})
