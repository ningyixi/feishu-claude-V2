import { test, expect } from '@playwright/test'
import { mockProduct } from './fixtures'

/**
 * 「临时需求」对话面板：用户上滚看历史时，PENDING 轮询/新消息不得把 scrollTop 拉回底部。
 * 只有用户本来粘底（距底部 <= 阈值）才自动跟随；滚回底部后恢复粘底；自己发送消息后恢复粘底。
 * 全部走真实浏览器滚动 + 真实 2.5s 轮询，不调用真实模型/Feishu。
 */

const taskRow = {
  id: 2, name: '改历史接口字段', kbCode: 'adhoc-2', instanceId: 1, status: 'READY', wikiStatus: 'READY',
  error: '', running: false, blocked: false, createdAt: '2026-11-17T09:00:00', updatedAt: '2026-11-17T09:30:00',
}

const detail = {
  ...taskRow,
  instanceName: '供应商联调 · Sandbox', docSources: 'https://example.com/docs/api',
  steps: [{ key: 'INGEST', status: 'DONE' }, { key: 'WIKI', status: 'DONE' }],
  wiki: { status: 'READY', revision: 77, sourceCount: 1, pageCount: 1, phase: '', error: '' },
  kbEntries: [], pendingQuestion: '', notifyError: '', notifiedAt: null,
}

const HISTORY = Array.from({ length: 20 }, (_, i) => ({
  id: i + 1,
  taskId: 2,
  role: i % 2 ? 'agent' : 'user',
  status: 'DONE',
  text: i % 2
    ? `第 ${i + 1} 轮回复：取消接口必须携带供应商订单号，字段 orderNo 为字符串且最长 64 位；退款接口还要带原支付流水号。`
    : `第 ${i} 条追问：请确认第 ${i} 轮接口的字段约束和错误码。`,
  createdAt: '2026-11-17T09:30:00',
}))

function appendMessage(id, text) {
  return { id, taskId: 2, role: 'agent', status: 'DONE', text, createdAt: '2026-11-17T09:33:00' }
}

/** 真实轮询 mock：PENDING 行进度文字每轮变化；POST 发送会真实追加到 GET 结果中 */
async function mockAdHocScroll(page) {
  await mockProduct(page)
  let chatRows = HISTORY.slice()
  let polls = 0
  let posts = 0
  let postSeq = 0

  await page.route('**/api/**', async route => {
    const req = route.request()
    const p = new URL(req.url()).pathname
    if (p === '/api/ad-hoc-tasks') return route.fulfill({ json: [taskRow] })
    if (p === '/api/ad-hoc-tasks/2') return route.fulfill({ json: detail })
    if (p === '/api/ad-hoc-tasks/2/chat') {
      if (req.method() === 'POST') {
        posts += 1
        postSeq += 1
        const body = req.postDataJSON()
        chatRows = [...chatRows, {
          id: 100 + postSeq, taskId: 2, role: 'user', status: 'DONE', text: body.question, createdAt: '2026-11-17T09:40:00',
        }]
        return route.fulfill({ json: { ok: true } })
      }
      polls += 1
      return route.fulfill({
        json: [
          ...chatRows,
          { id: 9999, taskId: 2, role: 'agent', status: 'PENDING', text: `⏳ 思考中（已 ${polls * 2} 秒）`, createdAt: '2026-11-17T09:32:00' },
        ],
      })
    }
    if (p.startsWith('/api/supplier-kb/')) return route.fulfill({ json: [] })
    return route.fallback()
  })

  return {
    polls: () => polls,
    posts: () => posts,
    append: msg => { chatRows = [...chatRows, msg] },
  }
}

const bodyMetrics = page => page.locator('[data-chat-body]').evaluate(el => ({
  scrollTop: el.scrollTop,
  maxTop: el.scrollHeight - el.clientHeight,
  distance: el.scrollHeight - el.scrollTop - el.clientHeight,
}))

const pendingText = page => page.locator('[data-chat-body]').innerText()
  .then(t => (t.match(/思考中（已 \d+ 秒）/) || [''])[0])

async function openChatAtBottom(page, counter) {
  await page.setViewportSize({ width: 1280, height: 900 })
  await page.goto('/ad-hoc?task=2')
  const body = page.locator('[data-chat-body]')
  await expect(body).toContainText('思考中', { timeout: 30_000 })
  await expect.poll(async () => (await bodyMetrics(page)).maxTop, { timeout: 30_000 }).toBeGreaterThan(300)
  await expect.poll(async () => (await bodyMetrics(page)).distance, { timeout: 30_000 }).toBeLessThanOrEqual(2)
  return body
}

async function wheelUntil(page, body, deltaY, predicate) {
  await body.hover()
  await page.mouse.wheel(0, deltaY)
  await expect.poll(async () => predicate(await bodyMetrics(page)), { timeout: 5_000 }).toBeTruthy()
}

test('AC1 PENDING 轮询与新消息不会把上滚查看历史的用户拉回底部', async ({ page }) => {
  test.setTimeout(90_000)
  const counter = await mockAdHocScroll(page)
  const body = await openChatAtBottom(page, counter)

  // 用户从底部上滚离开（真实滚轮）
  await wheelUntil(page, body, -5000, m => m.distance > 200)
  const left = await bodyMetrics(page)
  const stayTop = left.scrollTop

  const startPolls = counter.polls()
  const beforePending = await pendingText(page)
  // 轮询期间同时新增一条历史消息，验证这两种更新都不会改变用户当前滚动位置
  counter.append(appendMessage(500, '补充：取消接口新增 traceId 字段，需要原样回传。'))

  await expect.poll(() => counter.polls(), { timeout: 25_000, message: '应至少经历两轮真实轮询' }).toBeGreaterThanOrEqual(startPolls + 2)
  await expect.poll(() => pendingText(page), { timeout: 10_000, message: 'PENDING 思考中文字应随轮询更新' }).not.toBe(beforePending)
  await expect(body).toContainText('traceId')

  const after = await bodyMetrics(page)
  expect(Math.abs(after.scrollTop - stayTop), '上滚后 scrollTop 必须保持在用户位置').toBeLessThanOrEqual(1)
  expect(after.distance, '不得被拉回底部').toBeGreaterThan(200)
})

test('AC2 用户滚回底部附近后恢复粘底，后续新增消息自动跟随到底部', async ({ page }) => {
  test.setTimeout(90_000)
  const counter = await mockAdHocScroll(page)
  const body = await openChatAtBottom(page, counter)

  // 先上滚离开底部，验证随后滚回底部能重新粘底
  await wheelUntil(page, body, -5000, m => m.distance > 200)
  await wheelUntil(page, body, 5000, m => m.distance <= 2)

  // 回到“底部附近”（距底 20px，在粘底阈值内），后续更新应重新自动滚到底
  await body.evaluate(el => { el.scrollTop = el.scrollHeight - el.clientHeight - 20 })
  await expect.poll(async () => (await bodyMetrics(page)).distance, { timeout: 5_000 }).toBeLessThanOrEqual(32)
  const nearBottom = await bodyMetrics(page)

  const startPolls = counter.polls()
  counter.append(appendMessage(501, '补充：退款接口新增 refundNo 字段，需原样回传。'))
  await expect.poll(() => counter.polls(), { timeout: 25_000 }).toBeGreaterThanOrEqual(startPolls + 1)
  await expect(body).toContainText('refundNo')

  await expect.poll(async () => (await bodyMetrics(page)).distance, { timeout: 10_000, message: '恢复粘底后应自动滚到新底部' }).toBeLessThanOrEqual(2)
  const after = await bodyMetrics(page)
  expect(after.scrollTop, '新消息到来后应跟随到新的底部').toBeGreaterThan(nearBottom.scrollTop)
})

test('AC3 用户上滚后自己发送消息，自动回到底部', async ({ page }) => {
  test.setTimeout(90_000)
  const counter = await mockAdHocScroll(page)
  const body = await openChatAtBottom(page, counter)

  await wheelUntil(page, body, -5000, m => m.distance > 200)
  const beforeSend = await bodyMetrics(page)

  const input = page.locator('textarea[data-chat-input]')
  await input.click()
  await input.pressSequentially('请按最新回复继续')
  await input.press('Enter')

  await expect.poll(() => counter.posts(), { timeout: 10_000 }).toBe(1)
  await expect(body).toContainText('请按最新回复继续')
  await expect(input).toHaveValue('')
  await expect.poll(async () => (await bodyMetrics(page)).distance, { timeout: 10_000, message: '自己发送消息后应自动回到底部' }).toBeLessThanOrEqual(2)
  const after = await bodyMetrics(page)
  expect(after.scrollTop).toBeGreaterThan(beforeSend.scrollTop)
})
