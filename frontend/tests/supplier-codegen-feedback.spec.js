import { test, expect } from '@playwright/test'
import { job as baseJob, mockProduct } from './fixtures'

/**
 * 12-24 供应商「📝 用公司 Skill 生成提示词」生成中反馈页面级验证：
 * a) AC1/AC2/AC3 正常路径：点击后立刻出现生成中状态（按钮文案变化 + disabled + data-codegen-generating 反馈区），
 *    已用时秒数每秒递增；同一 tick 快速连点 / 生成中再点只发 1 次 POST generate；
 *    延迟返回后显示提示词、生成中反馈消失、按钮恢复可点击。
 * b) AC3 失败路径：400 与网络异常（route.abort）都恢复 busy/generating、按钮可再点，并显示错误 toast；
 *    再次点击重试成功后正常显示提示词。
 * 全部走 page.route 夹具（mockProduct + 本文件更具体的路由），不打真实后端、不访问外网。
 */

test.describe.configure({ timeout: 90_000 })   // Z 盘冷启动首个用例可能超过默认 30s

const JOB_ID = 41
const GENERATE_PATH = `/api/supplier-jobs/${JOB_ID}/codegen-prompt/generate`

const codegenJob = {
  ...baseJob,
  id: JOB_ID,
  currentNodeId: 'n4',
  meetingDocUrl: 'https://example.feishu.cn/docx/meeting',
  specDocPath: '/workspace/supplier-v2/spec.md',
  promptSkillPath: '/workspace/.claude/skills/generate-supplier-prompts',
  configJson: JSON.stringify([{ key: 'redis.switch', value: 'on' }]),
  prepReady: true,
  nodes: [
    {
      nodeId: 'n1', seq: 1, title: '接口文档分析', type: 'agent',
      description: '梳理完整接口文档，确认取消与退款规则。', status: 'DONE',
      artifact: '分析完成', pendingQuestion: '', contextStage: 'analysis',
    },
    {
      nodeId: 'n4', seq: 4, title: '写代码', type: 'manual',
      description: '按提示词实现供应商对接代码', status: 'PENDING',
      artifact: '', pendingQuestion: '', codegenPrep: true, contextStage: 'codegen',
    },
  ],
}

async function openCodegenPage(page, onGenerate) {
  const writes = await mockProduct(page)
  const generateRequests = []
  // 后注册的 route 先匹配；仅接管 job 详情与 generate，其余 /api/** 回落到 mockProduct
  await page.route('**/api/**', async route => {
    const req = route.request()
    const p = new URL(req.url()).pathname
    if (req.method() === 'GET' && p === `/api/supplier-jobs/${JOB_ID}`) {
      return route.fulfill({ json: codegenJob })
    }
    if (req.method() === 'POST' && p === GENERATE_PATH) {
      generateRequests.push({ body: req.postData() })
      return onGenerate(route, generateRequests.length)
    }
    return route.fallback()
  })
  await page.goto(`/supplier?job=${JOB_ID}`)
  const btn = page.getByRole('button', { name: /用公司 Skill 生成提示词/ })
  await expect(btn).toBeVisible({ timeout: 30_000 })
  await expect(btn).toBeEnabled()
  return { btn, writes, generateRequests }
}

test('AC1/AC2/AC3 生成中反馈与已用时递增、连点只发 1 次 POST、延迟成功后显示提示词并恢复按钮', async ({ page }) => {
  let releaseGenerate
  const gate = new Promise(resolve => { releaseGenerate = resolve })
  const { btn, writes, generateRequests } = await openCodegenPage(page, async (route) => {
    await gate
    return route.fulfill({ json: { prompt: '## 开发提示词\n请实现订单取消接口，请求必须携带供应商订单号。' } })
  })

  // 同一 tick 连点两次：模拟状态尚未刷新时的快速双击
  await btn.evaluate(el => { el.click(); el.click() })

  const generatingBtn = page.getByRole('button', { name: /正在生成提示词/ })
  await expect(generatingBtn).toBeVisible()
  await expect(generatingBtn).toBeDisabled()

  const indicator = page.locator('[data-codegen-generating]')
  await expect(indicator).toBeVisible()
  await expect(indicator).toContainText('正在调用实例生成提示词')
  await expect(indicator).toContainText('通常需要 1–5 分钟')
  await expect(indicator).toContainText('请勿重复点击')
  await expect(indicator.locator('.spinner')).toBeVisible()
  await expect(indicator).toContainText(/已用时 \d+ 秒/)

  // 已用时每秒递增
  const elapsed = async () => Number((await indicator.innerText()).match(/已用时 (\d+) 秒/)[1])
  await expect.poll(elapsed, { timeout: 6_000 }).toBeGreaterThanOrEqual(1)
  const first = await elapsed()
  await expect.poll(elapsed, { timeout: 6_000 }).toBeGreaterThan(first)

  // 生成中再次强制点击（点击 + 派发 click 事件）也不得发出第二个请求
  await generatingBtn.evaluate(el => {
    el.click()
    el.dispatchEvent(new MouseEvent('click', { bubbles: true }))
  })
  expect(generateRequests.length, '生成中连点只应发 1 次 POST generate').toBe(1)
  expect(writes.filter(w => w.path === GENERATE_PATH), 'mockProduct 不应收到重复 generate').toHaveLength(0)

  releaseGenerate()

  const promptBox = page.locator('textarea[rows="16"]')
  await expect(promptBox).toBeVisible()
  await expect(promptBox).toHaveValue(/请实现订单取消接口/)
  await expect(page.locator('[data-codegen-prompt-length]')).toContainText(/共 \d+ 字（上限 20000）/)
  await expect(page.locator('[data-codegen-generating]')).toHaveCount(0)
  await expect(page.getByRole('button', { name: /正在生成提示词/ })).toHaveCount(0)
  await expect(page.getByRole('button', { name: /用公司 Skill 生成提示词/ })).toBeEnabled()
  expect(generateRequests.length, '全程只应发 1 次 POST generate').toBe(1)
})

test('AC3 失败路径：400 与网络异常都恢复可点击并显示错误 toast，重试成功后显示提示词', async ({ page }) => {
  const { btn, generateRequests } = await openCodegenPage(page, async (route, n) => {
    if (n === 1) {
      return route.fulfill({ status: 400, json: { error: '请先完成带真实 Postman 工具证据的实测节点' } })
    }
    if (n === 2) return route.abort('failed')
    return route.fulfill({ json: { prompt: '重试成功后的提示词正文' } })
  })

  // 1) HTTP 400：错误 toast + 恢复可点击
  await btn.click()
  await expect(page.locator('.toast')).toContainText('请先完成带真实 Postman 工具证据的实测节点')
  await expect(page.locator('[data-codegen-generating]')).toHaveCount(0)
  await expect(page.getByRole('button', { name: /用公司 Skill 生成提示词/ })).toBeEnabled()
  expect(generateRequests.length).toBe(1)

  // 2) 网络异常（fetch reject）：同样恢复状态并给出错误反馈
  await page.getByRole('button', { name: /用公司 Skill 生成提示词/ }).click()
  await expect(page.locator('.toast')).toContainText('网络异常')
  await expect(page.locator('[data-codegen-generating]')).toHaveCount(0)
  await expect(page.getByRole('button', { name: /用公司 Skill 生成提示词/ })).toBeEnabled()
  expect(generateRequests.length).toBe(2)

  // 3) 再次点击重试成功
  await page.getByRole('button', { name: /用公司 Skill 生成提示词/ }).click()
  await expect(page.locator('textarea[rows="16"]')).toHaveValue('重试成功后的提示词正文')
  await expect(page.locator('[data-codegen-generating]')).toHaveCount(0)
  await expect(page.getByRole('button', { name: /用公司 Skill 生成提示词/ })).toBeEnabled()
  expect(generateRequests.length).toBe(3)
})
