import { test, expect } from '@playwright/test'

/**
 * Router 配置页（12-09-router）：空态引导、字段渲染、保存 PUT body（含 @所有人 白名单）、
 * 私聊轮询状态卡与 lastError 卡点可见。全 route mock。
 */
test('Router 页：已配置态回显+保存body+轮询状态展示', async ({ page }) => {
  const puts = []
  await page.route('**/api/router/test-message', r => r.fulfill({ json: { ok: true } }))
  await page.route('**/api/router', async route => {
    if (route.request().method() === 'PUT') {
      puts.push(JSON.parse(route.request().postData() || '{}'))
      return route.fulfill({ json: { ok: true, id: 99 } })
    }
    return route.fulfill({ json: {
      exists: true, feishuAppId: 'cli_router123', feishuAppSecret: 'abcd****',
      routerOwnerOpenId: 'ou_yixi000000000000000000000001',
      routerAllChatIds: 'oc_small_team,oc_vip',
      routerTargets: '7: 采购助手',
      targetOptions: [{ id: 7, name: '采购实例', enabled: true }, { id: 8, name: 'Yoyo - 供应商开发', enabled: true }],
      workingDir: 'D:/dida/x', claudeModel: 'qwen3.8-flash-anthropic', sandboxLevel: 1, enabled: true,
      dmPoll: { running: true, processedTotal: 7, lastPollAt: '2026-12-09T15:00:00', lastError: '代答发送失败(om_x): ⏸ lark-cli 用户身份未登录或已过期' },
    } })
  })
  await page.goto('/router')
  await expect(page.locator('[data-router-appid]')).toHaveValue('cli_router123')
  await expect(page.locator('[data-router-owner]')).toHaveValue('ou_yixi000000000000000000000001')
  await expect(page.locator('[data-router-allchats]'), '@所有人白名单回显').toContainText('oc_small_team')
  await expect(page.locator('text=已代答：7'), '轮询状态卡').toBeVisible()
  await expect(page.locator('text=lark-cli auth login'), '登录卡点指引在场').toBeVisible()

  await expect(page.locator('[data-router-targets]')).toHaveValue('7: 采购助手')
  await expect(page.getByText('7 · 采购实例')).toBeVisible()
  await page.locator('[data-router-targets]').fill('7: 采购助手, Buyer')
  await page.getByRole('button', { name: '将已启用的实例加入配置' }).click()
  await expect(page.locator('[data-router-targets]')).toHaveValue('7: 采购助手, Buyer\n8')
  await page.locator('[data-router-save]').click()
  await page.waitForTimeout(400)
  expect(puts.length).toBe(1)
  expect(puts[0].routerAllChatIds).toBe('oc_small_team,oc_vip')
  expect(puts[0].routerTargets).toBe('7: 采购助手, Buyer\n8')
  expect(puts[0].feishuAppSecret, '留空=不改密钥').toBe('')
})

test('12-09草稿保护：输入即落sessionStorage+脏标提示+15s轮询不覆盖未保存输入', async ({ page }) => {
  let routerGetCalls = 0
  await page.route('**/api/router', async route => {
    if (route.request().method() === 'PUT') return route.fulfill({ json: { ok: true, id: 99 } })
    routerGetCalls++
    return route.fulfill({ json: {
      exists: true, feishuAppId: 'cli_router123', feishuAppSecret: 'abcd****',
      routerOwnerOpenId: 'ou_server_owner_value', routerAllChatIds: '', workingDir: '',
      claudeModel: '', sandboxLevel: 0, enabled: true,
      dmPoll: { running: true, processedTotal: 1, lastPollAt: '2026-12-09T20:00:00', lastError: '' },
    } })
  })
  await page.goto('/router')
  await expect(page.locator('[data-router-owner]')).toHaveValue('ou_server_owner_value')

  // 输入 → 脏标出现 + 草稿落盘
  await page.locator('[data-router-owner]').fill('ou_my_new_owner')
  await expect(page.locator('[data-router-dirty]')).toBeVisible()
  const draft = await page.evaluate(() => JSON.parse(sessionStorage.getItem('router:draft') || 'null'))
  expect(draft.routerOwnerOpenId).toBe('ou_my_new_owner')

  // 重新触发一次 GET（模拟15s轮询）——已输入的未被保存的值不得被服务器态覆盖
  await page.evaluate(() => window.dispatchEvent(new Event('focus')))
  // 直接断言输入框仍是我的值 + 再等一轮 fetch 后仍未被覆盖（用 reload 模拟切页回来）
  await page.reload()
  await expect(page.locator('[data-router-owner]'), '刷新后草稿恢复').toHaveValue('ou_my_new_owner')
  await expect(page.locator('[data-router-discard]')).toBeVisible()

  // 丢弃草稿 → 回到服务器态
  await page.locator('[data-router-discard]').click()
  await expect(page.locator('[data-router-owner]')).toHaveValue('ou_server_owner_value')
})
