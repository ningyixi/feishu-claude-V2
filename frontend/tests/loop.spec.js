import { test, expect } from '@playwright/test'
import { mockProduct } from './fixtures'

/**
 * Loop 关系白板（12-22-loop-topology）页面级验证：
 * 1) 左侧导航 Loop + 白板渲染：长方形节点、带流动虚线与目标箭头的曲线（源→目的）；
 * 2) 节点选中：关联网高亮/其余压暗，右侧详情列出关联并可切换、链接到功能页；
 * 3) 拖拽节点、滚轮/按钮缩放、空白平移、适应画布、重置布局；
 * 4) 搜索压暗、类型图例显隐、刷新失败保留旧数据并可重试；
 * 5) 390 宽无横向溢出。
 */

const SKILL = 'skill:D:/skills/create-supplier'
const graph = {
  nodes: [
    { id: 'instance:1', type: 'instance', label: '实例甲', sub: '启用 · model-a', meta: { instanceId: 1, enabled: true, claudeModel: 'model-a', workingDir: 'D:/repo' } },
    { id: 'instance:2', type: 'instance', label: '实例乙', sub: '已停用 · 默认模型', meta: { instanceId: 2, enabled: false, claudeModel: '', workingDir: '' } },
    { id: 'kb:K1', type: 'kb', label: '供应商K', sub: '供应商 · 就绪 · 3 页', meta: { kbCode: 'K1', title: '供应商K', kind: 'SUPPLIER', status: 'READY', revisionId: 7, pageCount: 3, sourceCount: 1, builderInstanceId: 1 } },
    { id: 'kb:K2', type: 'kb', label: '临时需求X', sub: '临时需求 · 就绪 · 2 页', meta: { kbCode: 'K2', title: '临时需求X', kind: 'ADHOC', status: 'READY', revisionId: 8, pageCount: 2, sourceCount: 1, builderInstanceId: 2 } },
    { id: SKILL, type: 'skill', label: 'create-supplier', sub: '2 个实例维护 · 2 个 Hook', meta: { skillDir: 'D:/skills/create-supplier', maintainers: [1, 2], monitored: [1, 2], hooks: [{ id: 1, name: 'hookA', enabled: true }], enabled: true } },
  ],
  edges: [
    { id: 'ik:1:K1', source: 'kb:K1', target: 'instance:1', kind: 'kb', label: '绑定知识库 · 供应商任务', relations: ['绑定知识库', '供应商任务'] },
    { id: 'ik:2:K2', source: 'kb:K2', target: 'instance:2', kind: 'kb', label: '临时需求', relations: ['临时需求'] },
    { id: `is:1:${SKILL}`, source: 'instance:1', target: SKILL, kind: 'skill', label: '维护 · 监控', relations: ['维护', '监控'], hooks: ['hookA'], enabled: true },
    { id: `is:2:${SKILL}`, source: 'instance:2', target: SKILL, kind: 'skill', label: '维护 · 监控', relations: ['维护', '监控'], hooks: ['hookA'], enabled: true },
  ],
}

/** failInitial=true 加载持续失败（重试按钮把开关关掉后恢复）；failRefresh=true 时下一次刷新失败 */
async function mockLoop(page, { failInitial = false } = {}) {
  const writes = await mockProduct(page)
  const state = { calls: 0, failInitial, failRefresh: false }
  await page.route('**/api/loop/graph', route => {
    state.calls += 1
    if (state.failInitial || state.failRefresh) return route.fulfill({ status: 500, json: { error: 'boom' } })
    return route.fulfill({ json: graph })
  })
  return { state, writes }
}

test('白板渲染：Loop 导航、长方形节点、源→目的流动连线与目标箭头', async ({ page }) => {
  await page.setViewportSize({ width: 1600, height: 1000 })
  const { state } = await mockLoop(page)
  await page.goto('/loop')

  await expect(page.locator('.workspace-nav .nav-item.active')).toContainText('Loop')
  await expect(page.locator('[data-loop-stats]')).toContainText('实例 2 · 知识库 2 · Skill 1 · 连线 4')
  expect(state.calls).toBeGreaterThanOrEqual(1)

  const nodes = page.locator('[data-loop-node]')
  await expect(nodes).toHaveCount(5)
  await expect(page.locator('[data-loop-node^="instance:"]')).toHaveCount(2)
  await expect(page.locator('[data-loop-node^="kb:"]')).toHaveCount(2)
  await expect(page.locator(`[data-loop-node="${SKILL}"]`)).toContainText('create-supplier')

  // 节点是长方形卡片（宽 > 高）
  const sizes = await nodes.evaluateAll(els => els.map(el => ({ w: el.offsetWidth, h: el.offsetHeight })))
  for (const s of sizes) expect(s.w, '节点应为长方形').toBeGreaterThan(s.h * 2)

  // 连线：流动动画生效、目标端带箭头 marker、方向源→目的（路径起终点贴合源/目的节点矩形）
  const edges = page.locator('[data-loop-edge]')
  await expect(edges).toHaveCount(4)
  const flows = await page.locator('.loop-edge-flow').evaluateAll(els => els.map(el => {
    const cs = getComputedStyle(el)
    return {
      anim: cs.animationName,
      dash: cs.strokeDasharray,
      marker: el.getAttribute('marker-end'),
      running: el.getAnimations().some(a => a.animationName === 'loop-flow' && a.playState === 'running'),
    }
  }))
  expect(flows).toHaveLength(4)
  for (const f of flows) {
    expect(f.anim, '流动样式由 CSS 动画驱动').toBe('loop-flow')
    expect(f.dash).toMatch(/\d/)
    expect(f.marker).toMatch(/^url\(#loop-arrow-(kb|skill)\)$/)
    expect(f.running).toBeTruthy()
  }

  const geo = await page.evaluate(() => {
    const parse = el => {
      const m = /translate\(([-\d.]+)px,\s*([-\d.]+)px\)/.exec(el.style.transform || '')
      return { x: Number(m[1]), y: Number(m[2]), w: el.offsetWidth, h: el.offsetHeight }
    }
    return [...document.querySelectorAll('[data-loop-edge]')].map(g => {
      const src = document.querySelector(`[data-loop-node="${CSS.escape(g.dataset.source)}"]`)
      const tgt = document.querySelector(`[data-loop-node="${CSS.escape(g.dataset.target)}"]`)
      const num = (g.querySelector('.loop-edge-flow').getAttribute('d').match(/-?\d+(?:\.\d+)?/g) || []).map(Number)
      return { kind: g.dataset.kind, s: parse(src), t: parse(tgt), start: [num[0], num[1]], end: [num[num.length - 2], num[num.length - 1]] }
    })
  })
  const inside = (pt, box, pad) => pt[0] >= box.x - pad && pt[0] <= box.x + box.w + pad && pt[1] >= box.y - pad && pt[1] <= box.y + box.h + pad
  for (const g of geo) {
    expect(inside(g.start, g.s, 8), `${g.kind} 边起点应贴在源节点边框`).toBeTruthy()
    expect(inside(g.end, g.t, 10), `${g.kind} 边终点应贴在目的节点边框`).toBeTruthy()
  }
  const kbEdge = geo.find(g => g.kind === 'kb')
  const skillEdge = geo.find(g => g.kind === 'skill')
  expect(kbEdge.s.x).toBeLessThan(kbEdge.t.x)   // 知识库在左、实例居中：知识库 → 实例（自左向右）
  expect(skillEdge.s.x).toBeLessThan(skillEdge.t.x) // 实例居中、Skill 在右：实例 → Skill（自左向右）
  const dirs = await edges.evaluateAll(els => els.map(e => [e.dataset.kind, e.dataset.source.split(':')[0], e.dataset.target.split(':')[0]]))
  expect(dirs.filter(d => d[0] === 'kb').every(d => d[1] === 'kb' && d[2] === 'instance'), '知识库边方向应为 知识库 → 实例').toBeTruthy()
  expect(dirs.filter(d => d[0] === 'skill').every(d => d[1] === 'instance' && d[2] === 'skill'), 'Skill 边方向应为 实例 → Skill').toBeTruthy()
})

test('节点选中：详情列出关联并切换、关联网高亮、跳转链接与空白取消', async ({ page }) => {
  await page.setViewportSize({ width: 1600, height: 1000 })
  await mockLoop(page)
  await page.goto('/loop')

  const inst = page.locator('[data-loop-node="instance:1"]')
  await expect(inst).toBeVisible()
  await inst.click()
  const detail = page.locator('[data-loop-detail]')
  await expect(detail).toBeVisible()
  await expect(detail).toContainText('实例甲')
  await expect(detail).toContainText('#1')
  await expect(detail).toContainText('model-a')
  await expect(detail).toContainText('关联节点（2）')
  await expect(detail).toContainText('供应商K')
  await expect(detail).toContainText('来源 · 绑定知识库 · 供应商任务')   // 知识库 → 实例：知识库是来源
  await expect(detail).toContainText('create-supplier')
  await expect(detail).toContainText('流向 · 维护 · 监控 · Skill')        // 实例 → Skill：实例流向 Skill
  await expect(page.locator('.loop-edge.is-hot')).toHaveCount(2)
  await expect(page.locator('.loop-node.is-dim')).toHaveCount(2)

  // 点详情里的关联节点 → 切换选中并聚焦邻居
  await detail.locator('.loop-related-btn', { hasText: '供应商K' }).click()
  await expect(detail).toContainText('供应商K')
  await expect(detail).toContainText('kbCode')
  await expect(detail).toContainText('流向 · 绑定知识库 · 供应商任务')   // 选中知识库：流向实例
  await expect(detail.locator('a.btn')).toHaveAttribute('href', '/kb-catalogs')
  await expect(detail.locator('a.btn')).toContainText('打开知识库列表')
  await expect(page.locator('.loop-edge.is-hot')).toHaveCount(1)

  // 关闭详情卡后适应画布，再点最右侧技能节点（详情卡浮在画布右侧时会遮住 Skill 列）
  await detail.getByRole('button', { name: '关闭节点详情' }).click()
  await expect(detail).toHaveCount(0)
  await page.getByRole('button', { name: '适应画布' }).click()
  await page.locator(`[data-loop-node="${SKILL}"]`).click()
  await expect(detail).toContainText('D:/skills/create-supplier')
  await expect(detail).toContainText('实例甲、实例乙')
  await expect(detail).toContainText('hookA')

  // 点空白画布取消选中
  const board = page.locator('[data-loop-board]')
  const box = await board.boundingBox()
  await page.mouse.click(box.x + 30, box.y + 30)
  await expect(detail).toHaveCount(0)
  await expect(page.locator('.loop-node.is-selected')).toHaveCount(0)
})

test('画布交互：拖拽节点、缩放、平移、适应画布与重置布局', async ({ page }) => {
  await page.setViewportSize({ width: 1600, height: 1000 })
  await mockLoop(page)
  await page.goto('/loop')

  const node = page.locator('[data-loop-node="instance:1"]')
  await expect(node).toBeVisible()
  const world = page.locator('[data-loop-world]')
  const initialTransform = await node.evaluate(el => el.style.transform)
  const initialWorld = await world.evaluate(el => el.style.transform)

  // 拖拽节点：位置改变且写入 localStorage
  const nb = await node.boundingBox()
  await page.mouse.move(nb.x + nb.width / 2, nb.y + nb.height / 2)
  await page.mouse.down()
  await page.mouse.move(nb.x + nb.width / 2 + 90, nb.y + nb.height / 2 + 50, { steps: 6 })
  await page.mouse.up()
  const draggedTransform = await node.evaluate(el => el.style.transform)
  expect(draggedTransform).not.toBe(initialTransform)
  const saved = await page.evaluate(() => JSON.parse(localStorage.getItem('workspace.loop.positions.v1') || '{}'))
  expect(saved['instance:1']).toBeTruthy()

  // 按钮缩放
  const zoomLabel = page.locator('[data-loop-zoom]')
  const z0 = parseInt(await zoomLabel.innerText(), 10)
  await page.getByRole('button', { name: '放大画布' }).click()
  await expect.poll(async () => parseInt(await zoomLabel.innerText(), 10)).toBeGreaterThan(z0)
  const z1 = parseInt(await zoomLabel.innerText(), 10)
  await page.getByRole('button', { name: '缩小画布' }).click()
  await expect.poll(async () => parseInt(await zoomLabel.innerText(), 10)).toBeLessThan(z1)

  // 滚轮缩放（以指针为中心）
  const board = page.locator('[data-loop-board]')
  const bb = await board.boundingBox()
  await page.mouse.move(bb.x + bb.width / 2, bb.y + bb.height / 2)
  await page.mouse.wheel(0, -400)
  await expect.poll(async () => world.evaluate(el => el.style.transform)).not.toBe(initialWorld)
  const zoomedWorld = await world.evaluate(el => el.style.transform)

  // 空白拖拽平移
  await page.mouse.move(bb.x + 40, bb.y + bb.height - 140)
  await page.mouse.down()
  await page.mouse.move(bb.x + 120, bb.y + bb.height - 100, { steps: 5 })
  await page.mouse.up()
  const pannedWorld = await world.evaluate(el => el.style.transform)
  expect(pannedWorld).not.toBe(zoomedWorld)
  await expect(page.locator('[data-loop-detail]')).toHaveCount(0)

  // 重置布局：回到确定性自动散盘位置（拖拽结果被丢弃）
  await page.getByRole('button', { name: '重置布局' }).click()
  await expect.poll(async () => node.evaluate(el => el.style.transform)).toBe(initialTransform)

  // 适应画布：仍可见且缩放回到适配比例
  await page.getByRole('button', { name: '适应画布' }).click()
  await expect(node).toBeVisible()
  expect(parseInt(await zoomLabel.innerText(), 10)).toBeGreaterThan(30)
})

test('搜索压暗、类型图例显隐、刷新失败保留旧数据并可重试', async ({ page }) => {
  await page.setViewportSize({ width: 1600, height: 1000 })
  const counter = await mockLoop(page)
  await page.goto('/loop')
  await expect(page.locator('[data-loop-node]')).toHaveCount(5)

  // 搜索：命中的高亮，其余压暗
  await page.locator('input[aria-label="搜索节点"]').fill('供应商')
  await expect(page.locator('.loop-search-count')).toHaveText('1 个匹配')
  await expect(page.locator('[data-loop-node="kb:K1"]')).toHaveClass(/is-match/)
  await expect(page.locator('.loop-node.is-dim')).toHaveCount(4)
  await page.locator('input[aria-label="搜索节点"]').fill('')
  await expect(page.locator('.loop-node.is-dim')).toHaveCount(0)

  // 图例切换 Skill 显隐：隐去 Skill 节点及其两条边
  const legend = page.getByRole('group', { name: '节点类型图例' })
  await legend.getByRole('button', { name: /Skill 1/ }).click()
  await expect(page.locator(`[data-loop-node="${SKILL}"]`)).toHaveCount(0)
  await expect(page.locator('[data-loop-edge]')).toHaveCount(2)
  await legend.getByRole('button', { name: /Skill 1/ }).click()
  await expect(page.locator('[data-loop-node]')).toHaveCount(5)
  await expect(page.locator('[data-loop-edge]')).toHaveCount(4)

  // 刷新失败：保留旧图 + 顶部失败横幅 + 可重试（关闭失败开关后恢复）
  counter.state.failRefresh = true
  await page.getByRole('button', { name: /刷新/ }).click()
  await expect(page.locator('.loop-banner')).toContainText('刷新失败')
  await expect(page.locator('[data-loop-node]')).toHaveCount(5)
  counter.state.failRefresh = false
  await page.locator('.loop-banner').getByRole('button', { name: '重试' }).click()
  await expect(page.locator('.loop-banner')).toHaveCount(0)
  await expect(page.locator('[data-loop-node]')).toHaveCount(5)
})

test('首次加载失败展示重试态；390 宽无横向溢出', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  const counter = await mockLoop(page, { failInitial: true })
  await page.goto('/loop')
  await expect(page.locator('.loop-state')).toContainText('关系数据加载失败')
  counter.state.failInitial = false
  await page.getByRole('button', { name: '重试' }).click()
  await expect(page.locator('[data-loop-node]')).toHaveCount(5)

  const overflow = await page.evaluate(() => ({ scrollW: document.documentElement.scrollWidth, innerW: window.innerWidth }))
  expect(overflow.scrollW).toBeLessThanOrEqual(overflow.innerW)
  await page.locator('[data-loop-node="instance:1"]').click({ force: true })
  await expect(page.locator('[data-loop-detail]')).toBeVisible()
  const overflow2 = await page.evaluate(() => ({ scrollW: document.documentElement.scrollWidth, innerW: window.innerWidth }))
  expect(overflow2.scrollW).toBeLessThanOrEqual(overflow2.innerW)
})