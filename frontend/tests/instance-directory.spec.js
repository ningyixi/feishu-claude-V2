import { test, expect } from '@playwright/test'
import { instances, mockProduct } from './fixtures'

test('实例清单按状态和名称组合筛选，展开查看配置不会调用模型', async ({ page }) => {
  const writes = await mockProduct(page)
  await page.route('**/api/instances', route => route.fulfill({ json: [instances[0], { ...instances[1], enabled: false }] }))
  await page.goto('/')
  const rows = page.locator('.inst-card')
  await expect(rows).toHaveCount(2)
  await page.getByRole('button', { name: /已停用/ }).click()
  await expect(rows).toHaveCount(1)
  await expect(rows).toContainText('Research')
  await page.getByRole('searchbox', { name: '搜索实例' }).fill('sandbox')
  await expect(rows).toHaveCount(0)
  await page.getByRole('button', { name: '清除筛选' }).click()
  await expect(rows).toHaveCount(2)
  await page.getByRole('button', { name: /Research/ }).click()
  await expect(rows.last().getByText('cli_research')).toBeVisible()
  await expect(rows.last().getByRole('button', { name: '测试飞书连接' })).toBeVisible()
  expect(writes).toEqual([])
})
