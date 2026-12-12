import { test, expect } from '@playwright/test'

/**
 * 知识库列表页 + 实例绑定 LLM Wiki（12-08-kb-catalog / 12-08-llm-wiki）。
 * 全 route mock 零后端：卡片派生、详情磁盘目录、搜索、编辑面板多选与 PUT body。
 */
const catalogs = [
  { kbCode: 'Mews', title: 'Mews Hotel', kind: 'SUPPLIER', revisionId: 48, status: 'READY', directory: 'D:/kb/.wiki/aaa/revisions/48', sourceCount: 36, completedSources: 36, rawChars: 200000, pageCount: 63, model: 'qwen3.8-flash-anthropic', builderInstanceId: 104, updatedAt: '2026-12-01T10:00', boundInstances: [] },
  { kbCode: 'adhoc-9', title: 'Mews 临时需求', kind: 'ADHOC', revisionId: 41, status: 'READY', directory: 'D:/kb/.wiki/bbb/revisions/41', sourceCount: 4, completedSources: 4, rawChars: 40000, pageCount: 12, boundInstances: ['feishu-Mews'] },
  { kbCode: 'LegacyVendor', title: 'LegacyVendor', kind: 'OTHER', revisionId: null, status: 'DISK_ONLY', directory: 'D:/kb/.wiki/ccc/revisions/…', boundInstances: [] },
]

async function mockAll(page, instances) {
  const puts = []
  await page.route('**/api/**', async route => {
    const req = route.request()
    const p = new URL(req.url()).pathname
    if (req.method() === 'PUT' && p.startsWith('/api/instances/')) {
      puts.push({ path: p, body: JSON.parse(req.postData() || '{}') })
      return route.fulfill({ json: {} })
    }
    if (p === '/api/instances') return route.fulfill({ json: instances })
    if (p === '/api/kb-catalogs') return route.fulfill({ json: catalogs })
    if (p.startsWith('/api/kb-catalogs/')) return route.fulfill({ json: { ...catalogs.find(c => c.kbCode === decodeURIComponent(p.split('/').pop())) || catalogs[0], pages: [{ id: 'api-overview', title: '接口总览', kind: 'api', summary: '鉴权与主链路' }], warnings: ['缺价格字段'] } })
    return route.fulfill({ json: [] })
  })
  return puts
}

test('知识库列表：目录三态+搜索+类型筛选+详情抽屉磁盘目录', async ({ page }) => {
  await mockAll(page, [])
  await page.goto('/kb-catalogs')
  await expect(page.locator('[data-kb-card="Mews"]')).toBeVisible()
  await expect(page.locator('[data-kb-card="adhoc-9"]')).toContainText('临时需求')
  await expect(page.locator('[data-kb-card="LegacyVendor"]')).toContainText('仅磁盘')
  await expect(page.locator('[data-kb-card="Mews"]')).toContainText('63 页')

  await page.fill('input[placeholder*="搜索"]', 'mews 临时')
  await expect(page.locator('[data-kb-card="adhoc-9"]')).toBeVisible()
  await expect(page.locator('[data-kb-card="LegacyVendor"]')).toHaveCount(0)
  await page.fill('input[placeholder*="搜索"]', '')

  const filters = page.getByRole('group', { name: '知识库类型' })
  await filters.getByRole('button', { name: '临时需求' }).click()
  await expect(page.locator('[data-kb-card]')).toHaveCount(1)
  await expect(page.locator('[data-kb-card="adhoc-9"]')).toBeVisible()
  await filters.getByRole('button', { name: /全部/ }).click()
  await expect(page.locator('[data-kb-card]')).toHaveCount(3)
  await page.locator('[data-kb-card="Mews"]').click()
  const modal = page.locator('[data-kb-detail]')
  await expect(modal).toBeVisible()
  await expect(modal).toContainText('D:/kb/.wiki/aaa/revisions/48')   // 磁盘目录在场
  await expect(modal).toContainText('接口总览')                          // 页清单
  await expect(modal).toContainText('缺价格字段')                         // warnings 如实展示
})

test('实例编辑：绑定 LLM Wiki 多选下拉，保存 PUT body 带 wikiCodes 数组', async ({ page }) => {
  const puts = await mockAll(page, [
    { id: 3, name: '实例3', enabled: true, sandboxLevel: 0, claudeModel: '', wikiCodes: ['adhoc-9'] },
  ])
  await page.goto('/')
  await page.getByRole('button', { name: /编辑/ }).first().click()

  const btn = page.locator('[data-wiki-bind]')
  await expect(btn, '已绑定的实例应回显选择').toContainText('已绑定 1 个：Mews 临时需求')
  await btn.click()
  await page.locator('[data-wiki-option="Mews"]').check()
  await page.locator('[data-wiki-option="LegacyVendor"]').check()
  await expect(page.locator('[data-wiki-bind]')).toContainText('已绑定 3 个')

  await page.getByRole('button', { name: /保存/ }).first().click()
  await page.waitForTimeout(500)
  const put = puts.find(u => u.path === '/api/instances/3')
  expect(put, '应发出保存请求').toBeTruthy()
  expect(put.body.wikiCodes.sort()).toEqual(['Mews', 'LegacyVendor', 'adhoc-9'].sort())
})
