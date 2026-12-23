import { useState, useEffect, useRef } from 'react'
import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import Icon from '../components/ui/Icon'
import Toast from '../components/ui/Toast'
import './TaskPages.css'
import './Verify.css'

// ===== 常量与工具 =====

const POOL_ORDER = ['GEN', 'TEST']
const POOLS = {
  GEN: {
    label: '生成池子',
    hint: '生成池子：填写自然语言需求，绑定实例会在独立会话中调用本机 antcli（只读查询生产接口）完成需求，并汇报执行的命令、关键参数、结果和结论。',
    placeholder: '例如：查询生产环境供应商列表接口，确认字段变更并给出结论…',
  },
  TEST: {
    label: '测试池子',
    hint: '测试池子：填写自然语言需求，绑定实例会在独立会话中按固定 SOP 本地启动 SupplierV2 服务、构造请求参数、调用本地服务进行端到端测试，并汇报结果与结论。',
    placeholder: '例如：本地启动 SupplierV2，验证取消接口必须携带订单号…',
  },
}

const STATUS_META = {
  PENDING: { label: '排队中', cls: 'verify-status-pending' },
  RUNNING: { label: '执行中', cls: 'verify-status-running' },
  DONE: { label: '已完成', cls: 'verify-status-done' },
  FAILED: { label: '失败', cls: 'verify-status-failed' },
}
const ACTIVE_STATUSES = ['PENDING', 'RUNNING']
const isActiveStatus = status => ACTIVE_STATUSES.includes(String(status || '').toUpperCase())
const statusMeta = status => STATUS_META[String(status || '').toUpperCase()] || { label: status || '—', cls: 'verify-status-unknown' }

const TOOL_STATUS = {
  RUNNING: { label: '执行中', color: '#2563eb' },
  SUCCESS: { label: '成功', color: '#147744' },
  ERROR: { label: '失败', color: '#c32725' },
}
function toolStatusMeta(status) {
  const key = String(status || '').toUpperCase()
  if (key === 'RUNNING' || key === 'IN_PROGRESS') return TOOL_STATUS.RUNNING
  if (key === 'SUCCESS' || key === 'DONE' || key === 'OK' || key === 'COMPLETED') return TOOL_STATUS.SUCCESS
  if (key === 'ERROR' || key === 'FAILED' || key === 'FAILURE') return TOOL_STATUS.ERROR
  return { label: status || '—', color: 'var(--text-dim)' }
}

const emptyForm = () => ({ title: '', requirement: '', instanceId: '' })

function fmtDateTime(value) {
  if (!value) return '—'
  const s = String(value).replace('T', ' ')
  return s.length > 19 ? s.substring(0, 19) : s
}
function fmtShortDateTime(value) {
  if (!value) return '—'
  const s = String(value).replace('T', ' ')
  return s.length > 16 ? s.substring(0, 16) : s
}
function parseTime(value) {
  if (!value) return null
  const t = new Date(String(value)).getTime()
  return Number.isNaN(t) ? null : t
}
function fmtDuration(ms) {
  if (ms == null) return '—'
  const n = Number(ms)
  if (!Number.isFinite(n) || n < 0) return '—'
  if (n < 1000) return `${Math.round(n)}ms`
  const s = n / 1000
  if (s < 60) return `${s.toFixed(1)}s`
  const m = Math.floor(s / 60)
  if (m < 60) return `${m}m ${Math.round(s % 60)}s`
  const h = Math.floor(m / 60)
  return `${h}h ${m % 60}m`
}
function taskElapsed(task) {
  const ms = task?.elapsedMs
  if (ms != null && Number(ms) > 0) return Number(ms)
  const start = parseTime(task?.startedAt) ?? parseTime(task?.createdAt)
  const end = parseTime(task?.finishedAt)
  if (start != null && end != null && end >= start) return end - start
  if (ms != null && Number(ms) === 0 && String(task?.status || '').toUpperCase() === 'DONE') return 0
  return null
}
function parseTools(detail) {
  const raw = detail?.tools != null ? detail.tools : detail?.toolsJson
  if (Array.isArray(raw)) return raw.filter(Boolean)
  if (typeof raw === 'string' && raw.trim()) {
    try {
      const parsed = JSON.parse(raw)
      return Array.isArray(parsed) ? parsed.filter(Boolean) : []
    } catch { return [] }
  }
  return []
}
function instanceOptionLabel(inst) {
  const name = inst?.name || `#${inst?.id}`
  const dir = String(inst?.claudeWorkingDir || inst?.shellWorkingDir || '').trim()
  return dir ? `${name} · ${dir}` : name
}
function resolveInstanceName(task, instances) {
  if (task?.instanceName) return task.instanceName
  const found = (instances || []).find(i => String(i.id) === String(task?.instanceId))
  if (found?.name) return found.name
  return task?.instanceId != null ? `实例 #${task.instanceId}` : '—'
}
function emptyResultHint(status) {
  const s = String(status || '').toUpperCase()
  if (s === 'PENDING') return '任务正在排队，尚未产生最终回复。'
  if (s === 'RUNNING') return '任务执行中，最终回复将在执行完成后展示。'
  if (s === 'FAILED') return '任务失败，未产生最终回复；可结合上方工具调用摘要排查原因。'
  if (s === 'DONE') return '任务已完成，但未返回最终回复内容。'
  return '暂无最终回复。'
}

// ===== 主页面 =====

export default function Verify() {
  const [pool, setPool] = useState('GEN')
  const [tasks, setTasks] = useState([])
  const [listLoading, setListLoading] = useState(true)
  const [listError, setListError] = useState('')
  const [instances, setInstances] = useState([])
  const [instancesError, setInstancesError] = useState('')
  const [instancesNonce, setInstancesNonce] = useState(0)
  const [selectedId, setSelectedId] = useState(null)
  const [forms, setForms] = useState({ GEN: emptyForm(), TEST: emptyForm() })
  const [saving, setSaving] = useState(false)
  const [refreshNonce, setRefreshNonce] = useState(0)
  const [toast, setToast] = useState(null)
  const toastTimer = useRef(null)

  function showToast(msg, type) {
    setToast({ msg, type })
    if (toastTimer.current) clearTimeout(toastTimer.current)
    toastTimer.current = setTimeout(() => setToast(null), 3500)
  }
  useEffect(() => () => { if (toastTimer.current) clearTimeout(toastTimer.current) }, [])

  // 启用实例下拉（GET /api/instances，展示名称 + 工作目录）
  useEffect(() => {
    let alive = true
    fetch('/api/instances')
      .then(r => { if (!r.ok) throw new Error(`HTTP ${r.status}`); return r.json() })
      .then(data => {
        if (!alive) return
        setInstances(Array.isArray(data) ? data : [])
        setInstancesError('')
      })
      .catch(e => { if (alive) setInstancesError(e?.message || '加载实例失败') })
    return () => { alive = false }
  }, [instancesNonce])

  const hasActive = tasks.some(t => isActiveStatus(t.status))

  // 列表轮询：有 PENDING/RUNNING 约 2.5s，否则约 8s；数据不变时不 setState
  useEffect(() => {
    let stopped = false
    const load = () => fetch(`/api/verify/tasks?kind=${encodeURIComponent(pool)}`)
      .then(async r => {
        let data = null
        try { data = await r.json() } catch { data = null }
        if (!r.ok) throw new Error((data && data.error) || `加载任务列表失败（HTTP ${r.status}）`)
        return data
      })
      .then(data => {
        if (stopped) return
        const rows = Array.isArray(data) ? data : (Array.isArray(data?.tasks) ? data.tasks : [])
        setTasks(prev => (JSON.stringify(prev) === JSON.stringify(rows) ? prev : rows))
        setListError('')
        setListLoading(false)
      })
      .catch(e => {
        if (stopped) return
        setListLoading(false)
        setListError(e?.message || '加载任务列表失败')
      })
    load()
    const timer = setInterval(load, hasActive ? 2500 : 8000)
    return () => { stopped = true; clearInterval(timer) }
  }, [pool, hasActive, refreshNonce])

  function switchPool(next) {
    if (next === pool) return
    setPool(next)
    setSelectedId(null)
    setTasks([])
    setListLoading(true)
    setListError('')
  }

  function updateForm(field, value) {
    setForms(prev => ({ ...prev, [pool]: { ...prev[pool], [field]: value } }))
  }

  async function submitCreate(ev) {
    ev?.preventDefault()
    if (saving) return
    const kind = pool
    const current = forms[kind] || emptyForm()
    const requirement = (current.requirement || '').trim()
    if (!requirement) return showToast('请填写自然语言需求', 'error')
    if (!current.instanceId) return showToast('请选择绑定实例', 'error')
    const title = (current.title || '').trim()
    const instanceId = Number(current.instanceId)
    setSaving(true)
    try {
      const res = await fetch('/api/verify/tasks', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ kind, title: title || null, requirement, instanceId }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok) throw new Error(data?.error || `创建任务失败（HTTP ${res.status}）`)
      const createdId = data?.id ?? data?.task?.id ?? null
      setForms(prev => ({ ...prev, [kind]: emptyForm() }))
      showToast('任务已创建并进入执行队列', 'success')
      if (pool !== kind) {
        setPool(kind)
        setTasks([])
        setListLoading(true)
      }
      setSelectedId(createdId)
      setRefreshNonce(n => n + 1)
    } catch (e) {
      showToast(e?.message || '创建任务失败', 'error')
    } finally {
      setSaving(false)
    }
  }

  function refreshAll() {
    setRefreshNonce(n => n + 1)
    setInstancesNonce(n => n + 1)
  }

  const poolMeta = POOLS[pool]
  const form = forms[pool] || emptyForm()
  const enabledInstances = instances.filter(i => i && i.enabled !== false)

  return (
    <div className="verify-page" data-verify-page data-verify-pool={pool}>
      <header className="task-toolbar verify-toolbar">
        <div className="verify-heading-group">
          <h1 className="page-title">verify</h1>
          <p className="verify-subtitle">多人共享的验证工作池：任务提交后立即入队，由绑定实例在独立会话中执行；本页自动轮询展示进度、工具摘要与最终回复。</p>
        </div>
        <button type="button" className="btn verify-refresh" data-verify-refresh onClick={refreshAll}>
          <Icon name="refresh" size={15}/>刷新
        </button>
      </header>

      <div className="verify-tabs" role="tablist" aria-label="verify 池子">
        {POOL_ORDER.map(key => (
          <button key={key} type="button" role="tab" id={`verify-tab-${key}`}
            aria-selected={pool === key} aria-controls={`verify-panel-${key}`}
            className="verify-tab" data-pool={key} onClick={() => switchPool(key)}>
            {POOLS[key].label}
          </button>
        ))}
      </div>
      <p className="verify-pool-hint" data-verify-pool-hint>{poolMeta.hint}</p>

      <div className="verify-layout" id={`verify-panel-${pool}`} role="tabpanel" aria-labelledby={`verify-tab-${pool}`}>
        <div className="verify-side">
          <form className="card verify-create" data-verify-create onSubmit={submitCreate} noValidate>
            <h2 className="verify-card-title">新建{poolMeta.label}任务</h2>
            <div className="form-group">
              <label className="form-label" htmlFor="verify-title">任务标题（可选，留空按需求首行/前 40 字自动生成）</label>
              <input id="verify-title" className="form-input" data-verify-title maxLength={500}
                placeholder="如：查询供应商列表字段变更" value={form.title}
                onChange={e => updateForm('title', e.target.value)} />
            </div>
            <div className="form-group">
              <label className="form-label" htmlFor="verify-requirement">自然语言需求 *</label>
              <textarea id="verify-requirement" className="form-input verify-textarea" data-verify-requirement rows={4}
                placeholder={poolMeta.placeholder} value={form.requirement}
                onChange={e => updateForm('requirement', e.target.value)} />
            </div>
            <div className="form-group">
              <label className="form-label" htmlFor="verify-instance">绑定实例 *</label>
              <select id="verify-instance" className="form-input" data-verify-instance
                value={form.instanceId} onChange={e => updateForm('instanceId', e.target.value)}>
                <option value="">（请选择启用实例）</option>
                {enabledInstances.map(i => (
                  <option key={i.id} value={String(i.id)}>{instanceOptionLabel(i)}</option>
                ))}
              </select>
              {instancesError && (
                <div className="verify-inline-error" role="alert" data-verify-instances-error>
                  <span>加载实例失败：{instancesError}</span>
                  <button type="button" className="btn verify-mini-btn" onClick={() => setInstancesNonce(n => n + 1)}>重试</button>
                </div>
              )}
              {!instancesError && enabledInstances.length === 0 && (
                <div className="verify-form-hint">暂无启用实例；请先在「实例管理」启用一个实例。</div>
              )}
              {!instancesError && enabledInstances.length > 0 && (
                <div className="verify-form-hint">任务会在该实例自己的工作目录中以独立会话执行，不影响实例主会话。</div>
              )}
            </div>
            <div className="verify-form-actions">
              <button type="submit" className="btn btn-primary" data-verify-submit disabled={saving}>
                {saving ? '创建中…' : '创建任务'}
              </button>
            </div>
          </form>

          <div className="card verify-list-card">
            <div className="verify-list-head">
              <h2 className="verify-card-title">{poolMeta.label}任务（{tasks.length}）</h2>
              {hasActive && (
                <span className="verify-polling" data-verify-polling>
                  <span className="spinner" style={{ width: 9, height: 9, borderWidth: 1.5 }} />自动刷新中
                </span>
              )}
            </div>
            {listError && (
              <div className="verify-inline-error" role="alert" data-verify-list-error>
                <span>{listError}</span>
                <button type="button" className="btn verify-mini-btn" onClick={() => setRefreshNonce(n => n + 1)}>重试</button>
              </div>
            )}
            {listLoading && tasks.length === 0 && (
              <div className="verify-loading" data-verify-list-loading>加载任务列表…</div>
            )}
            {!listLoading && !listError && tasks.length === 0 && (
              <div className="empty verify-empty" data-verify-empty>当前池子还没有任务，填写上方表单创建第一个任务。</div>
            )}
            {tasks.length > 0 && (
              <div className="verify-task-list" data-verify-task-list>
                {tasks.map(t => (
                  <TaskRow key={t.id} task={t} selected={String(selectedId) === String(t.id)}
                    instanceName={resolveInstanceName(t, instances)}
                    onSelect={() => setSelectedId(t.id)} />
                ))}
              </div>
            )}
            {listError && tasks.length > 0 && (
              <div className="verify-form-hint">当前展示的是上次成功获取的列表，恢复后会自动更新。</div>
            )}
          </div>
        </div>

        <div className="verify-main">
          {selectedId != null ? (
            <VerifyTaskDetail key={String(selectedId)} taskId={selectedId} instances={instances}
              refreshNonce={refreshNonce} />
          ) : (
            <div className="card task-idle verify-idle" data-verify-idle>
              <Icon name="verify" size={34}/>
              <strong>选择任务查看详情</strong>
              <p>点击左侧列表中的任务查看状态、用户需求原文、工具调用摘要与最终回复；存在排队/执行中的任务时列表和详情会自动轮询刷新。</p>
            </div>
          )}
        </div>
      </div>
      <Toast toast={toast} onDismiss={() => setToast(null)} />
    </div>
  )
}

// ===== 列表行与状态徽标 =====

function StatusBadge({ status }) {
  const meta = statusMeta(status)
  return (
    <span className={'verify-status ' + meta.cls} data-verify-status={status || ''}>
      {String(status || '').toUpperCase() === 'RUNNING' && (
        <span className="spinner" style={{ width: 8, height: 8, borderWidth: 1.5 }} />
      )}
      {meta.label}
    </span>
  )
}

function TaskRow({ task, selected, instanceName, onSelect }) {
  return (
    <button type="button" className={'verify-task-row' + (selected ? ' selected' : '')}
      data-task-id={task.id} data-verify-task-status={task.status || ''}
      aria-current={selected ? 'true' : undefined} onClick={onSelect}>
      <span className="verify-task-row-head">
        <span className="verify-task-title">{task.title || '(未命名任务)'}</span>
        <StatusBadge status={task.status}/>
      </span>
      <span className="verify-task-meta">
        <span>实例：{instanceName}</span>
        <span>创建：{fmtShortDateTime(task.createdAt)}</span>
        <span>耗时：{fmtDuration(taskElapsed(task))}</span>
      </span>
    </button>
  )
}

// ===== 任务详情（活跃时约 2.5s 轮询，终态停止；数据不变时不 setState） =====

function VerifyTaskDetail({ taskId, instances, refreshNonce }) {
  const [detail, setDetail] = useState(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [notFound, setNotFound] = useState(false)
  const [retryNonce, setRetryNonce] = useState(0)

  const applyDetail = data => setDetail(prev => (prev && JSON.stringify(prev) === JSON.stringify(data) ? prev : data))

  useEffect(() => {
    let stopped = false
    let timer = null
    let active = detail ? isActiveStatus(detail.status) : true
    const schedule = () => {
      if (stopped) return
      if (timer) clearTimeout(timer)
      timer = active ? setTimeout(load, 2500) : null
    }
    async function load() {
      try {
        const res = await fetch(`/api/verify/tasks/${encodeURIComponent(taskId)}`)
        if (stopped) return
        if (res.status === 404) {
          setNotFound(true)
          setLoading(false)
          return
        }
        const data = await res.json().catch(() => ({}))
        if (stopped) return
        if (!res.ok) {
          setError(data?.error || `加载任务详情失败（HTTP ${res.status}）`)
          setLoading(false)
          schedule()   // 活跃任务遇到临时失败继续按 2.5s 重试，恢复后自动清除错误
          return
        }
        setError('')
        setLoading(false)
        applyDetail(data)
        active = isActiveStatus(data?.status)
        schedule()
      } catch {
        if (stopped) return
        setError('加载任务详情失败：网络异常')
        setLoading(false)
        schedule()
      }
    }
    load()
    return () => {
      stopped = true
      if (timer) clearTimeout(timer)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [taskId, refreshNonce, retryNonce])

  if (notFound) {
    return (
      <div className="card verify-detail" data-verify-detail-not-found>
        <div className="verify-empty-note">任务不存在或已删除</div>
      </div>
    )
  }
  if (!detail) {
    if (error) {
      return (
        <div className="card verify-detail" data-verify-detail-error>
          <div className="verify-inline-error" role="alert">
            <span>{error}</span>
            <button type="button" className="btn verify-mini-btn" onClick={() => setRetryNonce(n => n + 1)}>重试</button>
          </div>
        </div>
      )
    }
    return <div className="card verify-detail verify-loading" data-verify-detail-loading>{loading ? '加载任务详情…' : '暂无详情'}</div>
  }

  const result = detail.result == null ? '' : String(detail.result)
  const hasResult = result.trim().length > 0
  const tools = parseTools(detail)
  const kindLabel = POOLS[String(detail.kind || '').toUpperCase()]?.label || detail.kind || '—'
  const instanceLabel = resolveInstanceName(detail, instances)
  const elapsed = taskElapsed(detail)

  return (
    <div className="card verify-detail" data-verify-detail data-verify-detail-id={detail.id ?? taskId}
      data-verify-detail-status={detail.status || ''}>
      {error && (
        <div className="verify-inline-error" role="alert" data-verify-detail-poll-error>
          <span>{error}</span>
          <button type="button" className="btn verify-mini-btn" onClick={() => setRetryNonce(n => n + 1)}>重试</button>
        </div>
      )}
      <div className="verify-detail-head">
        <div className="verify-detail-title-row">
          <h2 className="verify-detail-title" data-verify-detail-title>{detail.title || '(未命名任务)'}</h2>
          <span className="verify-kind-badge" data-verify-kind={detail.kind || ''}>{kindLabel}</span>
          <StatusBadge status={detail.status}/>
        </div>
        <div className="verify-detail-meta">
          <span>任务 #{detail.id ?? taskId}</span>
          <span>类型：{detail.kind || '—'}</span>
          <span>绑定实例：<b data-verify-instance-name>{instanceLabel}</b></span>
        </div>
      </div>

      <div className="verify-detail-times" data-verify-times>
        <span>创建时间：<b data-verify-created>{fmtDateTime(detail.createdAt)}</b></span>
        <span>开始时间：<b data-verify-started>{fmtDateTime(detail.startedAt)}</b></span>
        <span>结束时间：<b data-verify-finished>{fmtDateTime(detail.finishedAt)}</b></span>
        <span>耗时：<b data-verify-elapsed>{fmtDuration(elapsed)}</b></span>
      </div>

      <section className="verify-section" data-verify-requirement-section>
        <h3>用户需求原文</h3>
        <div className="verify-requirement" data-verify-requirement-text>{detail.requirement || '（未填写需求）'}</div>
      </section>

      <section className="verify-section" data-verify-tools-section>
        <h3>工具调用摘要 <span className="verify-count" data-verify-tools-count>{tools.length}</span></h3>
        {tools.length === 0 ? (
          <div className="verify-empty-note" data-verify-tools-empty>暂无工具调用记录</div>
        ) : (
          <ul className="verify-tools-list">
            {tools.map((tool, index) => {
              const tm = toolStatusMeta(tool?.status)
              return (
                <li key={index} className="verify-tool-row" data-verify-tool>
                  <div className="verify-tool-main">
                    <span className="verify-tool-name">{tool?.name || '工具'}</span>
                    <span className="verify-tool-detail">{tool?.detail || '—'}</span>
                  </div>
                  <div className="verify-tool-meta">
                    <span className="verify-tool-status" style={{ color: tm.color }}>{tm.label}</span>
                    <span className="verify-tool-elapsed">{tool?.elapsedMs != null ? fmtDuration(tool.elapsedMs) : '—'}</span>
                  </div>
                </li>
              )
            })}
          </ul>
        )}
      </section>

      <section className="verify-section" data-verify-result-section>
        <h3>最终回复</h3>
        {hasResult ? (
          <div className="md-body verify-result" data-verify-result>
            <ReactMarkdown remarkPlugins={[remarkGfm]}>{result}</ReactMarkdown>
          </div>
        ) : (
          <div className="verify-result-empty" data-verify-result-empty>{emptyResultHint(detail.status)}</div>
        )}
      </section>
    </div>
  )
}