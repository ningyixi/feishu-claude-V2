import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { Link } from 'react-router-dom'
import Icon from '../components/ui/Icon'
import './Loop.css'

// ===== 常量 =====

const TYPE_META = {
  instance: { label: '实例', icon: 'instances', route: '/', page: '实例管理', hint: '知识库 → 实例（绑定 / 任务 / 编译）、实例 → Skill（维护 / 监控）' },
  kb: { label: '知识库', icon: 'kb', route: '/kb-catalogs', page: '知识库列表', hint: 'LLM Wiki 知识库，指向绑定 / 任务 / 编译它的实例' },
  skill: { label: 'Skill', icon: 'hooks', route: '/hooks', page: 'Skill 维护', hint: '按 skillDir 聚合的 Skill 节点（由维护 / 监控实例指向）' },
}
const TYPES = ['instance', 'kb', 'skill']
const NODE_SIZE = {
  instance: { w: 248, h: 74 },
  kb: { w: 220, h: 72 },
  skill: { w: 240, h: 72 },
}
const KB_KIND = { SUPPLIER: '供应商', ADHOC: '临时需求', OTHER: '其他' }
const KB_STATUS = { READY: '就绪', BUILDING: '编译中', FAILED: '失败', DISK_ONLY: '仅磁盘', EMPTY: '未编译' }
const POS_KEY = 'workspace.loop.positions.v1'
const MIN_K = 0.2
const MAX_K = 2.4

const clamp = (v, min, max) => Math.max(min, Math.min(max, v))

/** 确定性伪随机：同一份数据每次生成同一张散盘布局 */
function seeded(seed) {
  let a = seed >>> 0
  return () => {
    a = (a + 0x6D2B79F5) >>> 0
    let t = a
    t = Math.imul(t ^ (t >>> 15), t | 1)
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61)
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296
  }
}

/**
 * 「大散盘」自动布局：知识库在左两列、实例居中两列、Skill 在右（流向：知识库 → 实例 → Skill 自左向右），带确定性抖动；
 * 节点尺寸由 NODE_SIZE 固定，列距/行距留足空隙保证不重叠。用户可拖拽单个节点覆盖。
 */
function computeLayout(nodes) {
  const rand = seeded(20261222)
  const groups = { skill: [], instance: [], kb: [] }
  for (const n of nodes) (groups[n.type] || groups.kb).push(n)
  const cmp = (a, b) => String(a.label).localeCompare(String(b.label), 'zh-Hans-CN') || String(a.id).localeCompare(String(b.id))
  for (const list of Object.values(groups)) list.sort(cmp)
  const out = {}
  const place = (list, { xs, startY, gapY, jx, jy }) => {
    list.forEach((n, i) => {
      const col = i % xs.length
      const row = Math.floor(i / xs.length)
      const stagger = col % 2 === 1 ? gapY * 0.22 : 0
      out[n.id] = {
        x: Math.round(xs[col] + (rand() - 0.5) * 2 * jx),
        y: Math.round(startY + stagger + row * gapY + (rand() - 0.5) * 2 * jy),
      }
    })
  }
  place(groups.kb, { xs: [50, 330], startY: 64, gapY: 102, jx: 16, jy: 8 })
  place(groups.instance, { xs: [650, 950], startY: 84, gapY: 112, jx: 16, jy: 8 })
  place(groups.skill, { xs: [1350], startY: 150, gapY: 122, jx: 12, jy: 10 })
  return out
}

/** 矩形边界交点：从中心沿 (dx,dy) 方向射出，落在节点长方形边框外 gap 处（连线锚点） */
function rectAnchor(cx, cy, w, h, dx, dy, gap = 0) {
  const ax = Math.abs(dx), ay = Math.abs(dy)
  if (ax < 1e-6 && ay < 1e-6) return { x: cx, y: cy }
  const tx = ax < 1e-6 ? Infinity : (w / 2 + gap) / ax
  const ty = ay < 1e-6 ? Infinity : (h / 2 + gap) / ay
  const t = Math.min(tx, ty)
  return { x: cx + dx * t, y: cy + dy * t }
}

/** 源→目的 三次贝塞尔路径：起点在源节点边框，终点在目的节点边框（给箭头留出 gap） */
function edgePath(edge, positions, byId) {
  const s = byId[edge.source], t = byId[edge.target]
  if (!s || !t) return null
  const sp = positions[edge.source], tp = positions[edge.target]
  if (!sp || !tp) return null
  const ss = NODE_SIZE[s.type] || NODE_SIZE.kb, ts = NODE_SIZE[t.type] || NODE_SIZE.kb
  const sc = { x: sp.x + ss.w / 2, y: sp.y + ss.h / 2 }
  const tc = { x: tp.x + ts.w / 2, y: tp.y + ts.h / 2 }
  const dx = tc.x - sc.x, dy = tc.y - sc.y
  if (Math.abs(dx) < 1 && Math.abs(dy) < 1) return null
  const start = rectAnchor(sc.x, sc.y, ss.w, ss.h, dx, dy, 3)
  const end = rectAnchor(tc.x, tc.y, ts.w, ts.h, -dx, -dy, 7)
  const vx = end.x - start.x, vy = end.y - start.y
  const dist = Math.hypot(vx, vy) || 1
  const nx = -vy / dist, ny = vx / dist
  // 轻微弯曲避免多条平行线重叠：按边 id 决定弯曲方向与幅度
  let h = 0
  for (let i = 0; i < edge.id.length; i++) h = (h * 31 + edge.id.charCodeAt(i)) | 0
  const sign = (h & 1) === 0 ? 1 : -1
  const bend = sign * Math.min(46, dist * 0.12)
  const c1 = { x: start.x + vx * 0.33 + nx * bend, y: start.y + vy * 0.33 + ny * bend }
  const c2 = { x: start.x + vx * 0.67 + nx * bend, y: start.y + vy * 0.67 + ny * bend }
  return `M ${start.x.toFixed(1)} ${start.y.toFixed(1)} C ${c1.x.toFixed(1)} ${c1.y.toFixed(1)} ${c2.x.toFixed(1)} ${c2.y.toFixed(1)} ${end.x.toFixed(1)} ${end.y.toFixed(1)}`
}

function readSavedPositions() {
  try {
    const raw = JSON.parse(localStorage.getItem(POS_KEY) || '{}')
    if (!raw || typeof raw !== 'object') return {}
    const out = {}
    for (const [id, p] of Object.entries(raw)) {
      if (p && Number.isFinite(p.x) && Number.isFinite(p.y)) out[id] = { x: Math.round(p.x), y: Math.round(p.y) }
    }
    return out
  } catch { return {} }
}

function detailRows(node, byId) {
  const m = node.meta || {}
  if (node.type === 'instance') {
    return [
      ['实例编号', `#${m.instanceId}`],
      ['状态', m.enabled ? '启用' : '已停用'],
      ['模型', m.claudeModel || '默认模型'],
      ['工作目录', m.workingDir || '—'],
    ]
  }
  if (node.type === 'kb') {
    return [
      ['kbCode', m.kbCode || '—'],
      ['类型', KB_KIND[m.kind] || m.kind || '—'],
      ['状态', KB_STATUS[m.status] || m.status || '—'],
      ['版本', m.revisionId != null ? `#${m.revisionId}` : '—'],
      ['页数 / 来源', `${m.pageCount ?? '—'} 页 / ${m.sourceCount ?? '—'} 个`],
      ['编译实例', m.builderInstanceId != null ? (byId[`instance:${m.builderInstanceId}`]?.label || `#${m.builderInstanceId}`) : '—'],
    ]
  }
  if (node.type === 'skill') {
    const names = ids => (ids || []).map(id => byId[`instance:${id}`]?.label || `#${id}`).join('、') || '—'
    return [
      ['Skill 目录', m.skillDir || '—'],
      ['维护实例', names(m.maintainers)],
      ['监控实例', names(m.monitored)],
      ['Hook', (m.hooks || []).map(h => `${h.name || '#' + h.id}${h.enabled ? '' : '（停用）'}`).join('、') || '—'],
    ]
  }
  return []
}

// ===== 主页面 =====

export default function Loop() {
  const boardRef = useRef(null)
  const [graph, setGraph] = useState(null)
  const [loading, setLoading] = useState(true)
  const [failed, setFailed] = useState(false)
  const [positions, setPositions] = useState({})
  const [view, setView] = useState({ x: 0, y: 0, k: 0.8 })
  const [selectedId, setSelectedId] = useState(null)
  const [hoverId, setHoverId] = useState(null)
  const [query, setQuery] = useState('')
  const [hiddenTypes, setHiddenTypes] = useState(() => new Set())
  const [fitPending, setFitPending] = useState(false)
  const dragMoved = useRef(false)

  const load = useCallback(() => {
    setLoading(true)
    setFailed(false)
    fetch('/api/loop/graph')
      .then(r => { if (!r.ok) throw new Error('load failed'); return r.json() })
      .then(d => {
        setGraph({ nodes: Array.isArray(d?.nodes) ? d.nodes : [], edges: Array.isArray(d?.edges) ? d.edges : [] })
        setLoading(false)
      })
      .catch(() => { setFailed(true); setLoading(false) })
  }, [])

  useEffect(() => { load() }, [load])

  // 图数据到达/刷新：保留已有位置 → 已保存位置 → 自动散盘布局
  useEffect(() => {
    if (!graph) return
    const auto = computeLayout(graph.nodes)
    const saved = readSavedPositions()
    setPositions(prev => {
      const out = {}
      for (const n of graph.nodes) {
        const p = prev[n.id] || saved[n.id] || auto[n.id]
        if (p) out[n.id] = { x: Math.round(p.x), y: Math.round(p.y) }
      }
      return out
    })
    setFitPending(true)
  }, [graph])

  // 拖拽后的位置本地保存（只保存当前图上存在的节点）
  useEffect(() => {
    if (!graph || !Object.keys(positions).length) return
    try { localStorage.setItem(POS_KEY, JSON.stringify(positions)) } catch { /* 存储不可用时仅内存布局 */ }
  }, [positions, graph])

  const nodes = graph?.nodes || []
  const edges = graph?.edges || []
  const byId = useMemo(() => Object.fromEntries(nodes.map(n => [n.id, n])), [nodes])

  // 选中的节点被删/被类型隐藏时收起详情
  useEffect(() => {
    if (selectedId && graph && (!byId[selectedId] || hiddenTypes.has(byId[selectedId].type))) setSelectedId(null)
  }, [selectedId, graph, byId, hiddenTypes])

  const fitView = useCallback((pos = positions, list = nodes) => {
    const board = boardRef.current
    if (!board || !list.length) return
    const rect = board.getBoundingClientRect()
    if (!rect.width || !rect.height) return
    let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity
    for (const n of list) {
      const p = pos[n.id]
      if (!p) continue
      const sz = NODE_SIZE[n.type] || NODE_SIZE.kb
      minX = Math.min(minX, p.x); minY = Math.min(minY, p.y)
      maxX = Math.max(maxX, p.x + sz.w); maxY = Math.max(maxY, p.y + sz.h)
    }
    if (!Number.isFinite(minX)) return
    const pad = 36
    const bw = Math.max(1, maxX - minX), bh = Math.max(1, maxY - minY)
    const k = clamp(Math.min((rect.width - pad * 2) / bw, (rect.height - pad * 2) / bh), 0.2, 1.15)
    setView({ k, x: (rect.width - bw * k) / 2 - minX * k, y: (rect.height - bh * k) / 2 - minY * k })
  }, [positions, nodes])

  // 新图/重置布局后，等位置渲染出来再适应画布
  useEffect(() => {
    if (!fitPending || !graph) return
    const raf = requestAnimationFrame(() => { fitView(positions, graph.nodes); setFitPending(false) })
    return () => cancelAnimationFrame(raf)
  }, [fitPending, positions, graph, fitView])

  // 原生 wheel 监听（passive:false 才能阻止页面滚动并做以指针为中心的缩放）
  useEffect(() => {
    const el = boardRef.current
    if (!el) return
    const onWheel = ev => {
      ev.preventDefault()
      const rect = el.getBoundingClientRect()
      const px = ev.clientX - rect.left, py = ev.clientY - rect.top
      setView(v => {
        const k = clamp(v.k * Math.exp(-ev.deltaY * 0.0015), MIN_K, MAX_K)
        const wx = (px - v.x) / v.k, wy = (py - v.y) / v.k
        return { k, x: px - wx * k, y: py - wy * k }
      })
    }
    el.addEventListener('wheel', onWheel, { passive: false })
    return () => el.removeEventListener('wheel', onWheel)
  }, [])

  function zoomBy(factor) {
    const board = boardRef.current
    if (!board) return
    const rect = board.getBoundingClientRect()
    const cx = rect.width / 2, cy = rect.height / 2
    setView(v => {
      const k = clamp(v.k * factor, MIN_K, MAX_K)
      const wx = (cx - v.x) / v.k, wy = (cy - v.y) / v.k
      return { k, x: cx - wx * k, y: cy - wy * k }
    })
  }

  function resetLayout() {
    if (!graph) return
    try { localStorage.removeItem(POS_KEY) } catch { /* ignore */ }
    setPositions(computeLayout(graph.nodes))
    setFitPending(true)
  }

  // 空白处拖拽平移；未移动的单击取消选中
  function onBoardPointerDown(ev) {
    if (ev.button !== 0) return
    if (ev.target.closest('.loop-node, .loop-detail, .loop-legend, .loop-zoom, button, a, input')) return
    const el = ev.currentTarget
    const startX = ev.clientX, startY = ev.clientY, vx = view.x, vy = view.y
    let moved = false
    try { el.setPointerCapture(ev.pointerId) } catch { /* ignore */ }
    const move = e => {
      const dx = e.clientX - startX, dy = e.clientY - startY
      if (Math.abs(dx) + Math.abs(dy) > 3) moved = true
      if (moved) setView(v => ({ ...v, x: vx + dx, y: vy + dy }))
    }
    const up = () => {
      el.removeEventListener('pointermove', move)
      el.removeEventListener('pointerup', up)
      el.removeEventListener('pointercancel', up)
      try { el.releasePointerCapture(ev.pointerId) } catch { /* ignore */ }
      if (!moved) setSelectedId(null)
    }
    el.addEventListener('pointermove', move)
    el.addEventListener('pointerup', up)
    el.addEventListener('pointercancel', up)
  }

  // 节点拖拽（pointer capture 在节点自身）；未移动的单击视为选中
  function onNodePointerDown(ev, node) {
    if (ev.button !== 0) return
    ev.stopPropagation()
    const el = ev.currentTarget
    const startX = ev.clientX, startY = ev.clientY
    const origin = positions[node.id] || { x: 0, y: 0 }
    const k = view.k
    let moved = false
    dragMoved.current = false
    try { el.setPointerCapture(ev.pointerId) } catch { /* ignore */ }
    const move = e => {
      const dx = e.clientX - startX, dy = e.clientY - startY
      if (Math.abs(dx) + Math.abs(dy) > 3) moved = true
      if (moved) {
        setPositions(prev => ({
          ...prev,
          [node.id]: { x: Math.round(origin.x + dx / k), y: Math.round(origin.y + dy / k) },
        }))
      }
    }
    const up = () => {
      el.removeEventListener('pointermove', move)
      el.removeEventListener('pointerup', up)
      el.removeEventListener('pointercancel', up)
      try { el.releasePointerCapture(ev.pointerId) } catch { /* ignore */ }
      if (moved) {
        dragMoved.current = true
        setTimeout(() => { dragMoved.current = false }, 0)
      }
    }
    el.addEventListener('pointermove', move)
    el.addEventListener('pointerup', up)
    el.addEventListener('pointercancel', up)
  }

  function selectNode(id) {
    if (dragMoved.current) return
    setSelectedId(id)
  }

  function revealNode(id) {
    setSelectedId(id)
    const p = positions[id], board = boardRef.current, n = byId[id]
    if (!p || !board || !n) return
    const rect = board.getBoundingClientRect()
    const sz = NODE_SIZE[n.type] || NODE_SIZE.kb
    const usableW = rect.width > 760 ? rect.width - 340 : rect.width   // 给右侧详情卡留位置，避免聚焦节点被盖住
    setView(v => ({ ...v, x: usableW / 2 - (p.x + sz.w / 2) * v.k, y: rect.height / 2 - (p.y + sz.h / 2) * v.k }))
  }

  function toggleType(type) {
    setHiddenTypes(prev => {
      const next = new Set(prev)
      if (next.has(type)) next.delete(type); else next.add(type)
      return next
    })
  }

  const visibleNodes = nodes.filter(n => !hiddenTypes.has(n.type))
  const visibleNodeIds = new Set(visibleNodes.map(n => n.id))
  const visibleEdges = edges.filter(e => visibleNodeIds.has(e.source) && visibleNodeIds.has(e.target))

  const q = query.trim().toLowerCase()
  const matchesQuery = node => !q || [node.label, node.sub, node.id].join(' ').toLowerCase().includes(q)
  const matchCount = q ? visibleNodes.filter(matchesQuery).length : 0

  const focusId = hoverId || selectedId
  const relatedIds = useMemo(() => {
    if (!focusId) return null
    const set = new Set([focusId])
    for (const e of edges) {
      if (e.source === focusId) set.add(e.target)
      if (e.target === focusId) set.add(e.source)
    }
    return set
  }, [focusId, edges])

  const paths = useMemo(() => {
    const out = {}
    for (const e of visibleEdges) {
      const d = edgePath(e, positions, byId)
      if (d) out[e.id] = d
    }
    return out
  }, [visibleEdges, positions, byId])

  const bounds = useMemo(() => {
    let maxX = 900, maxY = 600
    for (const n of visibleNodes) {
      const p = positions[n.id]
      if (!p) continue
      const sz = NODE_SIZE[n.type] || NODE_SIZE.kb
      maxX = Math.max(maxX, p.x + sz.w + 80)
      maxY = Math.max(maxY, p.y + sz.h + 80)
    }
    return { w: maxX, h: maxY }
  }, [visibleNodes, positions])

  const selected = selectedId ? byId[selectedId] : null
  const related = useMemo(() => {
    if (!selected) return []
    return edges
      .filter(e => e.source === selected.id || e.target === selected.id)
      .map(e => {
        const otherId = e.source === selected.id ? e.target : e.source
        const other = byId[otherId]
        return other ? { edge: e, other, outgoing: e.source === selected.id } : null
      })
      .filter(Boolean)
  }, [selected, edges, byId])

  const counts = useMemo(() => ({
    instance: nodes.filter(n => n.type === 'instance').length,
    kb: nodes.filter(n => n.type === 'kb').length,
    skill: nodes.filter(n => n.type === 'skill').length,
  }), [nodes])

  const onlyHiddenType = hiddenTypes.size === TYPES.length

  return (
    <div className="loop-page">
      <header className="loop-bar">
        <div className="loop-heading">
          <h1 className="page-title">Loop</h1>
          <span className="loop-subtitle">实例 · 知识库 · Skill 关系白板</span>
          {graph && (
            <span className="loop-stats" data-loop-stats>
              实例 {counts.instance} · 知识库 {counts.kb} · Skill {counts.skill} · 连线 {edges.length}
            </span>
          )}
        </div>
        <div className="loop-actions">
          <label className="loop-search">
            <Icon name="search" size={15} />
            <input type="search" aria-label="搜索节点" placeholder="搜索节点名称 / 类型…" value={query} onChange={e => setQuery(e.target.value)} />
          </label>
          {q && <span className="loop-search-count">{matchCount} 个匹配</span>}
          <button type="button" className="btn" onClick={load} disabled={loading}>
            <Icon name="refresh" size={15} />{loading ? '加载中…' : '刷新'}
          </button>
          <button type="button" className="btn" onClick={resetLayout} disabled={!graph || loading}>重置布局</button>
        </div>
      </header>

      <div
        ref={boardRef}
        className={'loop-board' + (focusId ? ' has-focus' : '')}
        data-loop-board
        onPointerDown={onBoardPointerDown}
      >
        {!graph && loading && <div className="loop-state">正在加载关系数据…</div>}
        {!graph && failed && (
          <div className="loop-state">
            <strong>关系数据加载失败</strong>
            <p>无法读取 /api/loop/graph，请检查后端服务后重试。</p>
            <button type="button" className="btn btn-primary" onClick={load}>重试</button>
          </div>
        )}
        {graph && failed && <div className="loop-banner" role="status">刷新失败，当前展示的是上一次的数据<button type="button" className="btn" onClick={load}>重试</button></div>}

        {graph && (
          <div className="loop-world" data-loop-world style={{ transform: `translate(${view.x}px, ${view.y}px) scale(${view.k})` }}>
            <svg className="loop-edges" width={bounds.w} height={bounds.h} aria-hidden="true">
              <defs>
                <marker id="loop-arrow-kb" viewBox="0 0 9 8" refX="8" refY="4" markerWidth="9" markerHeight="8" orient="auto" markerUnits="userSpaceOnUse">
                  <path className="loop-arrow-kb" d="M0 0 L9 4 L0 8 Z" />
                </marker>
                <marker id="loop-arrow-skill" viewBox="0 0 9 8" refX="8" refY="4" markerWidth="9" markerHeight="8" orient="auto" markerUnits="userSpaceOnUse">
                  <path className="loop-arrow-skill" d="M0 0 L9 4 L0 8 Z" />
                </marker>
              </defs>
              {visibleEdges.map(e => {
                const d = paths[e.id]
                if (!d) return null
                const hot = !!focusId && (e.source === focusId || e.target === focusId)
                return (
                  <g key={e.id} data-loop-edge={e.id} data-source={e.source} data-target={e.target} data-kind={e.kind}
                    className={`loop-edge loop-edge-${e.kind}${hot ? ' is-hot' : ''}${focusId && !hot ? ' is-dim' : ''}`}>
                    <title>{`${byId[e.source]?.label || e.source} → ${byId[e.target]?.label || e.target}（${e.label}）`}</title>
                    <path className="loop-edge-base" d={d} />
                    <path className="loop-edge-flow" d={d} markerEnd={`url(#loop-arrow-${e.kind})`} />
                  </g>
                )
              })}
            </svg>

            {visibleNodes.map(n => {
              const p = positions[n.id]
              if (!p) return null
              const sz = NODE_SIZE[n.type] || NODE_SIZE.kb
              const meta = TYPE_META[n.type] || TYPE_META.kb
              const matched = q ? matchesQuery(n) : false
              const dim = (q && !matched) || (relatedIds && !relatedIds.has(n.id))
              const cls = 'loop-node loop-node-' + n.type
                + (selectedId === n.id ? ' is-selected' : '')
                + (dim ? ' is-dim' : '')
                + (q && matched ? ' is-match' : '')
              return (
                <button
                  key={n.id}
                  type="button"
                  className={cls}
                  data-loop-node={n.id}
                  data-node-type={n.type}
                  style={{ width: sz.w, height: sz.h, transform: `translate(${p.x}px, ${p.y}px)` }}
                  title={`${meta.label} · ${n.label}\n${n.sub}\n拖拽可移动 · 点击查看关联`}
                  onPointerDown={ev => onNodePointerDown(ev, n)}
                  onClick={() => selectNode(n.id)}
                  onFocus={() => setHoverId(n.id)}
                  onBlur={() => setHoverId(h => (h === n.id ? null : h))}
                  onKeyDown={ev => { if (ev.key === 'Enter' || ev.key === ' ') { ev.preventDefault(); setSelectedId(n.id) } }}
                >
                  <span className="loop-node-kind">{meta.label}</span>
                  <span className="loop-node-icon"><Icon name={meta.icon} size={17} /></span>
                  <span className="loop-node-text">
                    <strong>{n.label}</strong>
                    <small>{n.sub}</small>
                  </span>
                </button>
              )
            })}
          </div>
        )}

        {graph && !nodes.length && !loading && <div className="loop-state"><strong>暂无关系数据</strong><p>还没有实例 / 知识库 / Skill 可展示。</p></div>}
        {graph && nodes.length > 0 && onlyHiddenType && <div className="loop-state loop-state-hint">三类节点都已隐藏，点击左下角图例重新显示。</div>}

        {graph && (
          <div className="loop-legend" role="group" aria-label="节点类型图例">
            {TYPES.map(type => {
              const meta = TYPE_META[type]
              const on = !hiddenTypes.has(type)
              return (
                <button key={type} type="button" aria-pressed={on} onClick={() => toggleType(type)}
                  title={meta.hint + ' · 点击显隐该类节点'}>
                  <span className={`loop-dot loop-dot-${type}`} />{meta.label} {counts[type]}
                </button>
              )
            })}
            <span className="loop-legend-sep" aria-hidden="true" />
            <span className="loop-legend-flow"><span className="loop-legend-line kb" />知识库 → 实例</span>
            <span className="loop-legend-flow"><span className="loop-legend-line skill" />实例 → Skill</span>
          </div>
        )}

        {graph && (
          <div className="loop-zoom" role="group" aria-label="画布缩放">
            <button type="button" className="btn" aria-label="缩小画布" onClick={() => zoomBy(1 / 1.2)}>−</button>
            <span className="loop-zoom-value" data-loop-zoom>{Math.round(view.k * 100)}%</span>
            <button type="button" className="btn" aria-label="放大画布" onClick={() => zoomBy(1.2)}>+</button>
            <button type="button" className="btn" onClick={() => fitView()}>适应画布</button>
          </div>
        )}

        {selected && (
          <aside className="loop-detail" data-loop-detail aria-label={`${TYPE_META[selected.type]?.label}节点详情`}>
            <div className="loop-detail-head">
              <span className={`loop-detail-icon loop-node-${selected.type}`}><Icon name={TYPE_META[selected.type]?.icon || 'kb'} size={17} /></span>
              <div className="loop-detail-title">
                <strong>{selected.label}</strong>
                <small>{TYPE_META[selected.type]?.label} · {selected.id}</small>
              </div>
              <button type="button" className="btn loop-detail-close" aria-label="关闭节点详情" onClick={() => setSelectedId(null)}>×</button>
            </div>
            <p className="loop-detail-sub">{selected.sub}</p>
            <dl className="loop-detail-meta">
              {detailRows(selected, byId).map(([k, v]) => (
                <div key={k}><dt>{k}</dt><dd>{v}</dd></div>
              ))}
            </dl>
            <Link className="btn loop-detail-open" to={TYPE_META[selected.type]?.route || '/'}>
              打开{TYPE_META[selected.type]?.page || '页面'}
            </Link>
            <h3>关联节点（{related.length}）</h3>
            <ul className="loop-detail-related">
              {related.map(({ edge, other, outgoing }) => (
                <li key={edge.id}>
                  <button type="button" className="loop-related-btn" onClick={() => revealNode(other.id)}>
                    <span className="loop-related-dir" aria-hidden="true">{outgoing ? '→' : '←'}</span>
                    <span className={`loop-dot loop-dot-${other.type}`} />
                    <span className="loop-related-text">
                      <strong>{other.label}</strong>
                      <small>{outgoing ? '流向' : '来源'} · {edge.label} · {TYPE_META[other.type]?.label}</small>
                    </span>
                  </button>
                </li>
              ))}
              {!related.length && <li className="loop-detail-empty">暂无关联节点</li>}
            </ul>
          </aside>
        )}
      </div>
    </div>
  )
}