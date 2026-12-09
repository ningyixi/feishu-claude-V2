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

  await page.locator('[data-router-save]').click()
  await page.waitForTimeout(400)
  expect(puts.length).toBe(1)
  expect(puts[0].routerAllChatIds).toBe('oc_small_team,oc_vip')
  expect(puts[0].feishuAppSecret, '留空=不改密钥').toBe('')
})
