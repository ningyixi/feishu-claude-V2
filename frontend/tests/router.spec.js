import { test, expect } from '@playwright/test'
import { mockProduct } from './fixtures.js'

async function mockRouter(page, overrides = {}) {
  const writes = await mockProduct(page)
  const state = {
    exists: true, feishuAppId: 'cli_router123', feishuAppSecret: 'abcd****',
    routerOwnerOpenId: 'ou_server_owner_value', routerAllChatIds: 'oc_small_team,oc_vip',
    routerTargets: '7: 采购助手',
    targetOptions: [
      { id: 7, name: '采购实例', enabled: true },
      { id: 8, name: 'Yoyo - 供应商开发', enabled: true },
      { id: 9, name: '暂停实例', enabled: false },
    ],
    workingDir: 'D:/dida/x', claudeModel: 'qwen3.8-flash-anthropic', sandboxLevel: 1, enabled: true,
    dmPoll: { running: true, processedTotal: 7, lastPollAt: '2026-12-09T15:00:00', lastError: 'lark-cli 用户身份未登录或已过期' },
    ...overrides,
  }
  const calls = { reads: 0, puts: [], writes }
  await page.route('**/api/router', route => {
    if (route.request().method() === 'PUT') {
      const body = route.request().postDataJSON()
      calls.puts.push(body)
      Object.assign(state, body, { feishuAppSecret: 'abcd****' })
      return route.fulfill({ json: { ok: true, id: 99 } })
    }
    calls.reads++
    return route.fulfill({ json: state })
  })
  await page.route('**/api/router/qa', route => route.fulfill({ json: [{
    id: 1, channel: 'group', sender: '测试用户', question: '采购进展如何？', answer: '已完成询价',
    answered: true, targetName: '采购实例', sendError: '消息无法送达', createdAt: '2026-12-12T10:00:00',
  }] }))
  return calls
}

test('默认展示拓扑，在配置中保存别名、白名单和已启用实例', async ({ page }) => {
  const { puts } = await mockRouter(page)
  await page.goto('/router')
  await expect(page.getByRole('button', { name: /Super Agent/ })).toContainText('A2A')
  await expect(page.locator('[data-router-node]')).toHaveCount(3)
  await expect(page.locator('[data-router-node="7"]')).toContainText('采购实例')
  await expect(page.locator('[data-router-node="7"]')).toContainText('已配置')
  await expect(page.locator('[data-router-node="8"]')).toContainText('未加入')
  await expect(page.locator('[data-router-node="9"]')).toContainText('实例已停用')
  await expect(page.locator('[data-router-appid]')).toBeHidden()
  await expect(page.locator('[data-router-simq]')).toBeHidden()
  await expect(page.locator('[data-qa-list]')).toBeHidden()

  await page.locator('[data-router-config]').click()
  await expect(page.locator('[data-router-appid]')).toHaveValue('cli_router123')
  await expect(page.locator('[data-router-owner]')).toHaveValue('ou_server_owner_value')
  await expect(page.locator('[data-router-allchats]')).toHaveValue('oc_small_team,oc_vip')
  await expect(page.getByRole('dialog')).toContainText(/已代答\D*7/)
  await expect(page.getByRole('dialog')).toContainText('lark-cli auth login')
  await expect(page.locator('[data-router-targets]')).toHaveValue('7: 采购助手')
  await page.locator('[data-router-targets]').fill('7: 采购助手, Buyer')
  await page.getByRole('button', { name: '将已启用的实例加入配置' }).click()
  await expect(page.locator('[data-router-targets]')).toHaveValue('7: 采购助手, Buyer\n8')
  await page.locator('[data-router-save]').click()
  await expect.poll(() => puts.length).toBe(1)
  expect(puts[0]).toMatchObject({
    routerAllChatIds: 'oc_small_team,oc_vip', routerTargets: '7: 采购助手, Buyer\n8', feishuAppSecret: '',
  })
  await expect.poll(() => page.evaluate(() => sessionStorage.getItem('router:draft'))).toBeNull()
})

test('点选节点只修改草稿，轮询和刷新保留草稿，密钥不落盘', async ({ page }) => {
  await page.clock.install()
  const calls = await mockRouter(page)
  await page.goto('/router')
  await page.locator('[data-router-node="8"]').click()
  await expect(page.locator('[data-router-targets]')).toHaveValue('7: 采购助手\n8')
  await page.locator('[data-router-secret]').fill('never-persist-this')
  await page.locator('[data-router-owner]').fill('ou_my_new_owner')
  await expect(page.locator('[data-router-dirty]').first()).toBeVisible()
  const draft = await page.evaluate(() => JSON.parse(sessionStorage.getItem('router:draft')))
  expect(draft.routerOwnerOpenId).toBe('ou_my_new_owner')
  expect(draft).not.toHaveProperty('feishuAppSecret')

  const reads = calls.reads
  await page.clock.fastForward(16000)
  await expect.poll(() => calls.reads).toBeGreaterThan(reads)
  await expect(page.locator('[data-router-owner]')).toHaveValue('ou_my_new_owner')
  await page.reload()
  await page.locator('[data-router-config]').click()
  await expect(page.locator('[data-router-owner]')).toHaveValue('ou_my_new_owner')
  await expect(page.locator('[data-router-secret]')).toHaveValue('')
  await expect(page.locator('[data-router-targets]')).toHaveValue('7: 采购助手\n8')
  await page.keyboard.press('Escape')
  await page.getByRole('button', { name: '继续编辑' }).click()
  await expect(page.locator('[data-router-owner]')).toHaveValue('ou_my_new_owner')
  await page.locator('[data-router-discard]').click()
  await expect(page.locator('[data-router-owner]')).toHaveValue('ou_server_owner_value')
  await expect(page.locator('[data-router-targets]')).toHaveValue('7: 采购助手')
  expect(calls.puts).toEqual([])
})

test('停用实例可单独自检 A2A，切换目标清除旧结果，不触发模拟和私聊', async ({ page }) => {
  const calls = await mockRouter(page, { enabled: false, routerTargets: '' })
  const probes = []
  await page.route('**/api/router/a2a-check', route => {
    const req = route.request()
    probes.push([req.method(), req.postDataJSON()])
    return route.fulfill({ json: { ok: true, brief: '本地 A2A 协议往返成功' } })
  })
  await page.goto('/router')
  await page.locator('[data-router-test]').click()
  await page.locator('[data-router-check-id]').selectOption('9')
  await page.locator('[data-router-check]').click()
  await expect(page.locator('[data-router-check-result]')).toContainText('本地 A2A 协议往返成功')
  expect(probes).toEqual([['POST', { targetId: 9 }]])
  await page.locator('[data-router-check-id]').selectOption('7')
  await expect(page.locator('[data-router-check-result]')).toBeHidden()
  expect(calls.puts).toEqual([])
  expect(calls.writes.filter(w => w.path.startsWith('/api/router'))).toEqual([])
})

test('模拟测试与问答记录分开打开，展示模拟结果和送达错误', async ({ page }) => {
  await mockRouter(page)
  const questions = []
  await page.route('**/api/router/simulate', route => {
    questions.push(route.request().postDataJSON().text)
    return route.fulfill({ json: { ok: true, answer: '模拟结果' } })
  })
  await page.goto('/router')
  await page.locator('[data-router-test]').click()
  await expect(page.locator('[data-qa-list]')).toBeHidden()
  await page.locator('[data-router-simq]').fill('[采购助手] 当前进度')
  await page.locator('[data-router-sim]').click()
  await expect(page.locator('[data-router-simout]')).toContainText('模拟结果')
  expect(questions).toEqual(['[采购助手] 当前进度'])
  await page.keyboard.press('Escape')
  await expect(page.locator('[data-router-test]')).toBeFocused()
  await page.locator('[data-router-history]').click()
  await expect(page.locator('[data-router-simq]')).toBeHidden()
  await expect(page.locator('[data-qa-row]')).toContainText('采购进展如何？')
  await expect(page.locator('[data-qa-row]')).toContainText('已完成询价')
  await expect(page.locator('[data-qa-senderr]')).toContainText('消息无法送达')
})

test('手机窄屏可查看 18 个暂停实例和配置抽屉', async ({ page }) => {
  await page.setViewportSize({ width: 375, height: 812 })
  const targetOptions = Array.from({ length: 18 }, (_, index) => ({
    id: index + 1, name: '长名称供应商实例-' + 'Integration'.repeat(5) + index, enabled: false,
  }))
  const calls = await mockRouter(page, { enabled: false, routerTargets: '', targetOptions })
  await page.goto('/router')
  const nodes = page.locator('[data-router-node]')
  await expect(nodes).toHaveCount(18)
  await nodes.last().scrollIntoViewIfNeeded()
  await expect(nodes.last()).toBeInViewport()
  expect(await nodes.evaluateAll(items => items.every(item => {
    const rect = item.getBoundingClientRect()
    return rect.left >= -1 && rect.right <= window.innerWidth + 1
  }))).toBe(true)
  await page.locator('[data-router-config]').click()
  await expect(page.locator('[data-router-targets]')).toHaveValue('')
  await expect(page.getByRole('dialog')).toBeVisible()
  // The shared drawer translates in from the right. Measure once it reaches its final position.
  await expect.poll(() => page.getByRole('dialog').evaluate(d => d.scrollWidth <= d.clientWidth + 1)).toBe(true)
  expect(calls.puts).toEqual([])
  expect(calls.writes.filter(w => w.path.startsWith('/api/router'))).toEqual([])
})
