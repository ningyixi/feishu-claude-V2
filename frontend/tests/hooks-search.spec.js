import { test, expect } from '@playwright/test'

/**
 * Skill 维护列表模糊搜索（12-07-skill）：纯前端过滤——大小写不敏感子串、空格分词 AND、
 * 命中字段=名称/intent/skill目录/实例名/创建人/cron；无匹配空态与真·零 Hook 空态区分；
 * 清空恢复；轮询刷新不吞输入。全部 route mock，零后端零网络。
 */
const hooks = [
  { id: 1, name: 'Engine优化供应商skill', intent: '整理Engine对接经验', skillDir: 'D:\skills\engine-cm', triggerType: 'CRON', cronExpr: '0 15 * * *', instanceIds: '104', enabled: true, creatorEmployeeName: '数字员工甲' },
  { id: 2, name: 'yoyo海外维护skill', intent: 'Yoyo 餐食字段沉淀', skillDir: 'D:\skills\yoyo', triggerType: 'AFTER_CHAT', cronExpr: '', instanceIds: '71', enabled: true, creatorEmployeeName: '小xi' },
  { id: 3, name: 'DigitripsHolidays优化提示词skill', intent: '', skillDir: 'D:\skills\digitrips', triggerType: 'MANUAL', cronExpr: '', instanceIds: '71', enabled: false, creatorEmployeeName: 'yixi' },
]

async function mockHooks(page) {
  await page.route('**/api/hooks/changes', r => r.fulfill({ json: [] }))
  await page.route('**/api/hooks', r => r.fulfill({ json: hooks }))
  await page.route('**/api/instances', r => r.fulfill({ json: [
    { id: 104, name: 'feishu-Engine' }, { id: 71, name: 'feishu-yoyo_Oversea' },
  ] }))
  await page.goto('/hooks')
  await expect(page.locator('[data-hook-search]')).toBeVisible()
}

test('按名称片段/目录/实例名/创建人 命中', async ({ page }) => {
  await mockHooks(page)
  const cards = () => page.locator('.card', { has: page.locator('[data-hook-search]') }).locator('..')
  await page.fill('[data-hook-search]', 'engine')
  await expect(page.getByText('Engine优化供应商skill')).toBeVisible()
  await expect(page.getByText('yoyo海外维护skill')).toHaveCount(0)
  await page.fill('[data-hook-search]', 'digitrips')                       // skillDir 命中
  await expect(page.getByText('DigitripsHolidays优化提示词skill')).toBeVisible()
  await page.fill('[data-hook-search]', 'feishu-yoyo_Oversea')             // 实例名命中 2 条
  await expect(page.getByText('命中 2 / 共 3 条')).toBeVisible()
  await page.fill('[data-hook-search]', '数字员工甲')                        // 创建人命中
  await expect(page.getByText('命中 1 / 共 3 条')).toBeVisible()
})

test('大小写不敏感 + 多词空格 AND + 无匹配空态 + 清空恢复', async ({ page }) => {
  await mockHooks(page)
  await page.fill('[data-hook-search]', 'YOYO 餐食')     // 大写词 + 第二词只在 id=2 的 intent 里
  await expect(page.getByText('yoyo海外维护skill')).toBeVisible()
  await expect(page.getByText('Engine优化供应商skill')).toHaveCount(0)
  await page.fill('[data-hook-search]', '不存在的关键词zzz')
  await expect(page.getByText('命中 0 / 共 3 条')).toBeVisible()
  await expect(page.getByText('暂无 Hook', { exact: false })).toHaveCount(0)   // 无匹配 ≠ 零数据空态
  await page.click('[data-hook-search-clear]')
  await expect(page.getByText('命中')).toHaveCount(0)
  await expect(page.getByText('Engine优化供应商skill')).toBeVisible()
})
