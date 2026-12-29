import Icon from '../components/ui/Icon'
import './TaskPages.css'
import Toast from '../components/ui/Toast'
import { useConfirm, DraftPage, Surface } from '../components/ui/FloatingUI'
import { useState, useEffect, useRef, memo } from 'react'
import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import { useSearchParams } from 'react-router-dom'
import { useOccupied, KbPanel } from './Supplier'
import { COMPOSER_HINT, handleComposerKey, autoGrow } from '../utils/composerKeys'

// ===== 常量 =====

const STEPS = [
  { key: 'INGEST', label: '入库解析', icon: '📥' },
  { key: 'WIKI', label: '编译 Wiki', icon: '🕸️' },
]
const STEP_STYLE = {
  DONE: { color: '#16a34a', label: '已完成' },
  RUNNING: { color: '#3b82f6', label: '进行中' },
  FAILED: { color: '#dc2626', label: '失败' },
  PENDING: { color: '#9ca3af', label: '待开始' },
}
const WIKI_LABEL = { EMPTY: '尚未编译', BUILDING: '正在编译', READY: '已就绪', FAILED: '编译失败' }
const TASK_STATUS_LABEL = { DRAFT: '草稿（手动模式）', INGEST: '入库解析中', WIKI: '编译 Wiki 中', READY: '对话待命' }
const KB_STATUS = {
  STAGED: { label: '未执行', color: '#6b7280' },
  RAW: { label: '待解析', color: '#6b7280' },
  PENDING: { label: '排队解析', color: '#6b7280' },
  PARSING: { label: '解析中', color: '#3b82f6' },
  DONE: { label: '已解析', color: '#16a34a' },
  FAILED: { label: '解析失败', color: '#dc2626' },
}
const stepOf = (detail, key) => (detail?.steps || []).find(s => s.key === key) || { key, status: 'PENDING' }
const fmtTime = v => (v ? String(v).replace('T', ' ').substring(0, 19) : '—')

// PENDING 行的"已运行"时长（本地时钟算，每次轮询重渲染自然刷新）
function elapsedLabel(createdAt) {
  if (!createdAt) return ''
  const t = new Date(String(createdAt)).getTime()
  if (Number.isNaN(t)) return ''
  const s = Math.max(0, Math.floor((Date.now() - t) / 1000))
  if (s < 60) return `已运行 ${s} 秒`
  return `已运行 ${Math.floor(s / 60)} 分 ${String(s % 60).padStart(2, '0')} 秒`
}

// ===== 主页面（工具栏 + 任务目录抽屉/空闲目录 + 任务表单/详情） =====

export default function AdHoc() {
  const [route, setRoute] = useSearchParams()
  const taskId = /^\d+$/.test(route.get('task') || '') ? Number(route.get('task')) : null
  const creating = route.get('view') === 'create'
  const [toast, setToast] = useState(null)
  const [tasks, setTasks] = useState([])
  const [dirOpen, setDirOpen] = useState(false)
  const [archivesOpen, setArchivesOpen] = useState(false)
  const [taskRefreshKey, setTaskRefreshKey] = useState(0)
  const confirmAction = useConfirm()

  function showToast(msg, type) {
    setToast({ msg, type })
    setTimeout(() => setToast(null), 3500)
  }

  const loadTasks = () => fetch('/api/ad-hoc-tasks').then(r => r.ok ? r.json() : []).then(rows => { if (Array.isArray(rows)) setTasks(rows) }).catch(() => {})
  useEffect(() => {
    loadTasks()
    const t = setInterval(loadTasks, 5000)
    return () => clearInterval(t)
  }, [])

  async function removeTask(task, e) {
    e?.stopPropagation()
    if (!await confirmAction({ kind: 'popconfirm', title: '删除临时需求任务？', body: `删除任务「${task.name}」？任务记录、对话流水与专属知识库条目将清除，删除后无法恢复。`, confirmLabel: '删除任务' })) return
    const res = await fetch(`/api/ad-hoc-tasks/${task.id}`, { method: 'DELETE' })
    if (!res.ok) { const d = await res.json().catch(() => ({})); return showToast(d.error || '删除失败', 'error') }
    showToast('已删除', 'success')
    loadTasks()
    if (taskId === task.id) setRoute({})
  }

  function selectTask(id) {
    setDirOpen(false)
    setRoute({ task: String(id) })
  }

  // 任务目录不常驻：干活（看任务详情/新建）时收进工具栏抽屉，空闲时内联展示方便一键进入
  const working = creating || !!taskId

  return (
    <div className="adhoc-page">
      <header className="task-toolbar">
        <h1 className="page-title">临时需求</h1>
        <div className="task-toolbar-actions">
          {working && (
            <button type="button" className="btn task-dir-toggle" data-task-dir-toggle
              aria-haspopup="dialog" aria-expanded={dirOpen} onClick={() => setDirOpen(true)}>
              <Icon name="folder" size={15}/>任务目录<span className="task-dir-count">{tasks.length}</span>
            </button>
          )}
          <button type="button" className="btn" data-archives-button
            aria-haspopup="dialog" onClick={() => setArchivesOpen(true)}>
            📦 读取存档
          </button>
          {!creating && <button className="btn btn-primary" onClick={() => setRoute({ view: 'create' })}>
            <Icon name="plus" size={16}/>新建任务
          </button>}
        </div>
      </header>

      {creating && <CreateTask onDone={id => setRoute(id ? { task: String(id) } : {})} showToast={showToast} />}
      {!creating && taskId && (
        <TaskDetail key={`${taskId}-${taskRefreshKey}`} taskId={taskId} showToast={showToast}
          onDeleted={() => setRoute({})}
          onArchived={() => { loadTasks(); setDirOpen(false); setRoute({}) }} />
      )}
      {!working && (
        <div className="task-columns task-columns-idle">
          <TaskListPane tasks={tasks} selectedId={null} onSelect={selectTask} onRemove={removeTask} />
          <div className="task-idle">
            <Icon name="adhoc" size={34}/>
            <strong>选择任务或新建任务</strong>
            <p>绑定实例后即可对话，消息与飞书私聊共享上下文。材料可稍后添加，解析和编译 Wiki 都需手动启动。</p>
          </div>
        </div>
      )}

      {dirOpen && (
        <Surface kind="drawer" className="task-dir-surface" label="任务目录" onClose={() => setDirOpen(false)}>
          <div className="modal-box task-dir-box">
            <div className="modal-title">📂 任务目录（{tasks.length}）</div>
            <TaskListPane tasks={tasks} selectedId={taskId} onSelect={selectTask} onRemove={removeTask} showTitle={false} />
          </div>
        </Surface>
      )}
      {archivesOpen && (
        <ArchiveDialog
          onClose={() => setArchivesOpen(false)}
          showToast={showToast}
          onRestored={d => {
            setArchivesOpen(false)
            loadTasks()
            setTaskRefreshKey(k => k + 1)
            const restoredId = d?.id
            setRoute(restoredId ? { task: String(restoredId) } : {})
          }} />
      )}
      <Toast toast={toast} onDismiss={() => setToast(null)} />
    </div>
  )
}

// ===== 任务目录列表（空闲页内联 / 干活时抽屉复用；数据与删除确认由 AdHoc 统一持有） =====

function TaskListPane({ tasks, selectedId, onSelect, onRemove, showTitle = true }) {
  return (
    <div className="card task-index">
      {showTitle && <h2>任务（{tasks.length}）</h2>}
      {tasks.length === 0 && <div className="empty">还没有任务</div>}
      {tasks.map(t => {
        const ready = t.status === 'READY'
        const failed = !!t.error
        return (
          <div key={t.id} onClick={() => onSelect(t.id)} className={'task-row' + (selectedId === t.id ? ' selected' : '')}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
              <button className="task-row-name" aria-current={selectedId === t.id ? 'true' : undefined}>{t.name}</button>
              <button className="task-remove" aria-label={`删除任务 ${t.name}`} onClick={e => onRemove(t, e)}><Icon name="trash" size={15}/></button>
            </div>
            <div style={{ fontSize: 12, color: 'var(--text-dim)', marginTop: 3 }}>
              {t.blocked && <span style={{ color: 'var(--warn)', fontWeight: 700, marginRight: 6 }}>待你确认</span>}
              {failed ? <span style={{ color: 'var(--error)' }}>失败，可重试本段</span> : (TASK_STATUS_LABEL[t.status] || t.status)}
              {!ready && !failed && t.running && <span className="spinner" style={{ width: 8, height: 8, marginLeft: 6 }} />}
              <span style={{ marginLeft: 6 }}>{String(t.updatedAt || '').replace('T', ' ').substring(5, 16)}</span>
            </div>
          </div>
        )
      })}
    </div>
  )
}

// ===== 新建任务表单（MS1：创建 = 空任务——只要 任务名 + 绑定实例；文档进任务后再添加） =====

function CreateTask({ onDone, showToast }) {
  const pageFormRef = useRef(null)
  const occupied = useOccupied()
  const [instances, setInstances] = useState([])
  const [form, setForm] = useState({ name: '', instanceId: '' })
  const [saving, setSaving] = useState(false)
  const [unarchivedWarning, setUnarchivedWarning] = useState(null)   // 选中实例存在未归档需求时列出提示（可关闭，不阻塞创建）
  const warningSeq = useRef(0)

  useEffect(() => {
    fetch('/api/instances').then(r => r.json()).then(setInstances).catch(() => {})
  }, [])

  function chooseInstance(val) {
    setForm(f => ({ ...f, instanceId: val }))
    setUnarchivedWarning(null)
    const seq = ++warningSeq.current
    if (!val) return
    fetch(`/api/ad-hoc-tasks?instanceId=${encodeURIComponent(val)}`)
      .then(r => (r.ok ? r.json() : []))
      .then(rows => {
        if (seq !== warningSeq.current) return
        const list = Array.isArray(rows)
          ? rows.filter(t => !t.archived && String(t.instanceId) === String(val))
          : []
        if (list.length > 0) setUnarchivedWarning(list)
      })
      .catch(() => {})   // 查询失败静默，不阻塞创建
  }

  async function submit() {
    if (!form.instanceId) return showToast('请绑定执行实例', 'error')
    setSaving(true)
    try {
      // MS1：创建不带 docSources——不启动任何阶段，创建后 status=DRAFT，材料在任务里添加
      const res = await fetch('/api/ad-hoc-tasks', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ name: form.name.trim() || null, instanceId: Number(form.instanceId) }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok) throw new Error(data.error || '创建失败')
      showToast('任务已创建（草稿）——在任务里添加材料，解析与编译都由你点击触发', 'success')
      pageFormRef.current?.commit(); onDone(data.id)
    } catch (e) {
      showToast(e.message, 'error')
    } finally { setSaving(false) }
  }

  return (
    <>
      <DraftPage ref={pageFormRef}><div className="card">
      <h2 style={{ fontSize: 15, fontWeight: 700, margin: '0 0 12px' }}>🛰️ 新建临时需求任务</h2>
      <div className="form-group">
        <label className="form-label">任务名（选填，留空自动生成）</label>
        <input className="form-input" data-create-name placeholder="如：某供应商历史接口字段变更" value={form.name}
          onChange={e => setForm(f => ({ ...f, name: e.target.value }))} />
      </div>
      <div className="form-group">
        <label className="form-label">绑定实例 *（创建时会为该实例开启全新 session——不沿用旧任务/旧会话上下文）</label>
        <select className="form-input" value={form.instanceId} onChange={e => chooseInstance(e.target.value)}>
          <option value="">（请选择）</option>
          {instances.filter(i => i.enabled).map(i => {
            const occ = occupied[String(i.id)]
            return (
              <option key={i.id} value={i.id} disabled={!!occ}>
                {occ
                  ? `🔒 ${i.name || `#${i.id}`}（已被员工 ${occ.label} 独占绑定）`
                  : `${i.name || `#${i.id}`}${i.claudeModel ? ` (${i.claudeModel})` : ''}`}
              </option>
            )
          })}
        </select>
      </div>
      {/* MS1：创建表单不再有文档来源输入——文档不是创建的前置条件，建完在任务里用「继续补充材料」添加 */}
      <div style={{ fontSize: 12, color: 'var(--text-dim)', marginTop: 4 }}>
        创建后任务是<b>草稿</b>：不抓任何页、不解析、不编译 Wiki。材料在任务详情页添加（只登记），
        再点「解析 / 抓取所选材料」与「编译 LLM Wiki」逐步推进——每一步都由你发起。
      </div>
      <div style={{ display: 'flex', justifyContent: 'space-between', marginTop: 8 }}>
        <button className="btn" onClick={() => onDone(null)}>取消</button>
        <button className="btn btn-primary" data-create-submit onClick={submit} disabled={saving}>{saving ? '创建中…' : '🚀 创建任务'}</button>
      </div>
      </div></DraftPage>

      {unarchivedWarning && (
        <Surface kind="dialog" className="adhoc-unarchived-surface" label="未归档临时需求提示" onClose={() => setUnarchivedWarning(null)}>
          <div className="modal-box adhoc-unarchived-dialog" data-unarchived-warning>
            <div className="modal-title">⚠️ 该实例还有未归档的临时需求</div>
            <div className="modal-body" style={{ fontSize: 13, lineHeight: 1.75 }}>
              新建任务会为该实例<b>开启全新的 session</b>（销毁当前主会话并清空持久化 session id），
              不会沿用旧任务的上下文。建议先归档这些需求，之后可在「读取存档」中选择实例恢复对应 session 继续。
            </div>
            <div className="adhoc-unarchived-list">
              {unarchivedWarning.map(t => (
                <div key={t.id} className="adhoc-unarchived-row" data-unarchived-row>
                  <span className="adhoc-unarchived-name"><b>#{t.id}</b> {t.name || '（未命名任务）'}</span>
                  <span className="hook-badge dim">{TASK_STATUS_LABEL[t.status] || t.status || '—'}</span>
                </div>
              ))}
            </div>
            <div style={{ fontSize: 12, color: 'var(--text-dim)', marginTop: 12 }}>
              不强制归档：点击右上角 × 关闭后仍可继续创建。
            </div>
            <div className="surface-actions">
              <button type="button" className="btn btn-primary" data-unarchived-continue onClick={() => setUnarchivedWarning(null)}>
                知道了，继续创建
              </button>
            </div>
          </div>
        </Surface>
      )}
    </>
  )
}

// ===== 读取存档弹窗：列出归档记录，选择目标实例恢复该 session 并继续任务 =====

function ArchiveDialog({ onClose, onRestored, showToast }) {
  const occupied = useOccupied()
  const [archives, setArchives] = useState([])
  const [instances, setInstances] = useState([])
  const [loading, setLoading] = useState(true)
  const [selectedId, setSelectedId] = useState(null)
  const [targetInstanceId, setTargetInstanceId] = useState('')
  const [restoring, setRestoring] = useState(false)
  const [submitError, setSubmitError] = useState('')

  useEffect(() => {
    let alive = true
    Promise.all([
      fetch('/api/ad-hoc-tasks/archived').then(r => (r.ok ? r.json() : [])).catch(() => []),
      fetch('/api/instances').then(r => (r.ok ? r.json() : [])).catch(() => []),
    ]).then(([rows, insts]) => {
      if (!alive) return
      const list = Array.isArray(rows) ? rows : []
      setArchives(list)
      setInstances(Array.isArray(insts) ? insts : [])
      if (list.length > 0) setSelectedId(list[0].id)
      setLoading(false)
    })
    return () => { alive = false }
  }, [])

  const selected = archives.find(r => r.id === selectedId) || null

  function selectRecord(id) {
    setSelectedId(id)
    setTargetInstanceId('')
    setSubmitError('')
  }

  async function restore() {
    if (!selected || !targetInstanceId || restoring) return
    setRestoring(true)
    setSubmitError('')
    try {
      const res = await fetch(`/api/ad-hoc-tasks/${selected.id}/restore`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ instanceId: Number(targetInstanceId) }),
      })
      const d = await res.json().catch(() => ({}))
      if (!res.ok) {
        const msg = d.error || '读取存档失败'
        setSubmitError(msg)
        showToast(msg, 'error')
        return
      }
      showToast('已读取存档「' + (d.name || selected.name) + '」并切换到所选实例的 session', 'success')
      onRestored?.({ ...d, id: d.id || selected.id })
    } catch (e) {
      const msg = '读取存档失败：' + ((e && e.message) || '网络异常')
      setSubmitError(msg)
      showToast(msg, 'error')
    } finally { setRestoring(false) }
  }

  return (
    <Surface kind="dialog" className="adhoc-archive-dialog" label="读取存档" onClose={onClose}>
      <div className="modal-box" data-archive-dialog>
        <div className="modal-title">📦 读取存档</div>
        {loading ? (
          <div className="empty" style={{ padding: '18px 0' }}>加载中…</div>
        ) : archives.length === 0 ? (
          <div className="empty" data-archive-empty style={{ padding: '18px 0' }}>还没有归档的临时需求</div>
        ) : (
          <>
            <div className="adhoc-archive-list" data-archive-list>
              {archives.map(r => (
                <div key={r.id} role="button" tabIndex={0} data-archive-row={r.id}
                  aria-pressed={selectedId === r.id}
                  className={'adhoc-archive-row' + (selectedId === r.id ? ' selected' : '')}
                  onClick={() => selectRecord(r.id)}
                  onKeyDown={e => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); selectRecord(r.id) } }}>
                  <div className="adhoc-archive-row-main">
                    <span className="adhoc-archive-row-name">{r.name || `任务 #${r.taskId ?? r.id}`}</span>
                    <span className="hook-badge dim">#{r.taskId ?? r.id}</span>
                    {r.status && <span className="hook-badge dim">{TASK_STATUS_LABEL[r.status] || r.status}</span>}
                  </div>
                  <div className="adhoc-archive-row-meta">
                    <span>原实例：{r.instanceName || (r.instanceId ? `#${r.instanceId}` : '—')}</span>
                    <span>session：{r.sessionId ? <code>{r.sessionId}</code> : '无'}</span>
                    <span>归档时间：{fmtTime(r.archivedAt)}</span>
                    <span>对话数：{r.chatCount ?? 0}</span>
                  </div>
                </div>
              ))}
            </div>

            {selected && (
              <div className="adhoc-archive-detail">
                <div className="adhoc-archive-detail-row">
                  <span className="adhoc-archive-detail-label">sessionId</span>
                  <code data-archive-session>{selected.sessionId || '无'}</code>
                </div>
                <div className="adhoc-archive-detail-row">
                  <span className="adhoc-archive-detail-label">原工作目录</span>
                  <code data-archive-workdir>{selected.workingDir || '—'}</code>
                </div>
                <div className="form-group" style={{ marginTop: 12, marginBottom: 0 }}>
                  <label className="form-label">选择目标实例 *（读取存档会为该实例切换到该 session 继续任务）</label>
                  <select className="form-input" data-restore-instance value={targetInstanceId}
                    onChange={e => { setTargetInstanceId(e.target.value); setSubmitError('') }}>
                    <option value="">（请选择实例）</option>
                    {instances.filter(i => i.enabled).map(i => {
                      const occ = occupied[String(i.id)]
                      return (
                        <option key={i.id} value={i.id} disabled={!!occ}>
                          {occ
                            ? `🔒 ${i.name || `#${i.id}`}（已被员工 ${occ.label} 独占绑定）`
                            : `${i.name || `#${i.id}`}${i.claudeModel ? ` (${i.claudeModel})` : ''}`}
                        </option>
                      )
                    })}
                  </select>
                </div>
                {submitError && (
                  <div className="adhoc-restore-error" data-restore-error role="alert">{submitError}</div>
                )}
                <div className="surface-actions">
                  <button type="button" className="btn" onClick={onClose}>取消</button>
                  <button type="button" className="btn btn-primary" data-restore-submit
                    disabled={!targetInstanceId || restoring} onClick={restore}>
                    {restoring ? '读取中…' : '📖 读取存档并继续'}
                  </button>
                </div>
              </div>
            )}
          </>
        )}
      </div>
    </Surface>
  )
}

// ===== 任务详情（两段步骤条 + Wiki 状态卡 + 对话框 + 只读知识库） =====

function TaskDetail({ taskId, onDeleted, onArchived, showToast }) {
  const confirmAction = useConfirm()
  const [detail, setDetail] = useState(null)
  const [notFound, setNotFound] = useState(false)
  const [archiving, setArchiving] = useState(false)
  const [chatNonce, setChatNonce] = useState(0)   // 待确认卡答复后让 ChatPanel 立刻重拉，不等轮询
  const [appendNonce, setAppendNonce] = useState(0)   // 追加材料成功后立刻重拉详情（重编译状态即时可见）
  const pollRef = useRef(null)

  // 轮询只在数据真变化时 setDetail：详情卡/待确认卡的 DOM 因此保持稳定，
  // 用户拖选问题原文时选区不会被一次轮询冲掉（2026-11-17 用户诉求：对话文字要能拖拽复制）。
  const applyDetail = data => setDetail(prev => (prev && JSON.stringify(prev) === JSON.stringify(data) ? prev : data))

  const ready = !!detail && detail.status === 'READY'
  useEffect(() => {
    // 任务已删除/不存在：停表，不再对着 404 无限轮询（父级按 taskId remount，切换任务会重新起表）
    if (notFound) return
    let stopped = false
    const load = () => fetch(`/api/ad-hoc-tasks/${taskId}`)
      .then(async r => ({ ok: r.ok, data: await r.json().catch(() => ({})) }))
      .then(({ ok, data }) => {
        if (stopped) return          // 卸载/换任务后不再写 state：删任务后继续轮询的泄漏防线
        if (ok) applyDetail(data); else setNotFound(true)
      })
      .catch(() => {})
    load()
    // 推进中 3s 轮询进度；就绪后放缓（对话进度由 ChatPanel 自己轮询）；追加材料成功（appendNonce）立刻重拉一次
    pollRef.current = setInterval(load, ready ? 10000 : 3000)
    return () => { stopped = true; clearInterval(pollRef.current) }
    // 依赖只放 ready 这个布尔（决定轮询档位）。**不要把 detail 对象放进依赖、也不要在 effect 里 setDetail(null)**：
    // 旧写法两者都做了 → 每次取回详情就翻转依赖 → effect 重跑 → 再取详情，形成每秒上千次请求的自触发循环，
    // 页面长期停在「加载中…」、对话面板反复卸载重挂，用户拖到一半选区就被冲掉
    // （2026-11-17 Playwright 实测：8 秒内 /api/ad-hoc-tasks/{id} 被请求 10992 次，.md-body 采样 16/16 次为 0）。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [taskId, notFound, ready, appendNonce])

  async function retryStage() {
    const res = await fetch(`/api/ad-hoc-tasks/${taskId}/retry-stage`, { method: 'POST' })
    const d = await res.json().catch(() => ({}))
    if (!res.ok) return showToast(d.error || '重试失败', 'error')
    showToast('已从本段续跑', 'success')
    applyDetail(d)
  }
  async function remove() {
    if (!await confirmAction({ kind: 'popconfirm', title: '删除临时需求任务？', body: `删除任务「${detail.name}」？任务记录、对话流水与专属知识库条目将清除，删除后无法恢复。`, confirmLabel: '删除任务' })) return
    const res = await fetch(`/api/ad-hoc-tasks/${taskId}`, { method: 'DELETE' })
    if (!res.ok) { const d = await res.json().catch(() => ({})); return showToast(d.error || '删除失败', 'error') }
    showToast('已删除', 'success')
    onDeleted()
  }

  /** 归档：直接记录当前快照（id/名称/实例/工作目录/session id 等），归档后从默认列表移入存档列表 */
  async function archive() {
    if (archiving) return
    setArchiving(true)
    try {
      const res = await fetch(`/api/ad-hoc-tasks/${taskId}/archive`, { method: 'POST' })
      const d = await res.json().catch(() => ({}))
      if (!res.ok) return showToast(d.error || '归档失败', 'error')
      showToast('已归档，并记录了当前 session', 'success')
      applyDetail(d)
      onArchived?.(d)
    } catch (e) {
      showToast('归档失败', 'error')
    } finally { setArchiving(false) }
  }

  /** 待确认卡里直接答复：与对话框同一接口（后端 ask 会清 pendingQuestion，并在同一主会话续跑） */
  async function answerPending(question) {
    const res = await fetch(`/api/ad-hoc-tasks/${taskId}/chat`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ question }),
    })
    const d = await res.json().catch(() => ({}))
    if (!res.ok) return showToast(d.error || '发送失败', 'error')
    showToast('已答复，agent 在同一会话继续', 'success')
    setChatNonce(n => n + 1)                                              // 对话流水立刻刷新
    setDetail(prev => (prev ? { ...prev, pendingQuestion: '', notifyError: '' } : prev))   // 卡片立刻收起
  }

  // ===== MS4/MS8.4：「编译 LLM Wiki」显式动作——被拦时点名铺开，跳过必须显式勾选 =====
  const [buildBlock, setBuildBlock] = useState(null)   // {error, code: NOT_PARSED|HAS_FAILED, blocked:[…]}
  const [skipConsent, setSkipConsent] = useState(false)
  const [building, setBuilding] = useState(false)

  async function buildWiki(skipFailed = false) {
    if (building) return
    setBuilding(true)
    try {
      const res = await fetch(`/api/ad-hoc-tasks/${taskId}/build-wiki`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(skipFailed ? { skipFailed: true } : {}),
      })
      const d = await res.json().catch(() => ({}))
      if (!res.ok) {
        if (d.code) {
          setBuildBlock(d); setSkipConsent(false)
          showToast(d.code === 'HAS_FAILED' ? '编译被拦：有材料抓取/解析失败（点名见下方）' : '编译被拦：还有材料未解析完成（点名见下方）', 'error')
        } else {
          showToast(d.error || '编译失败', 'error')
        }
        return
      }
      setBuildBlock(null)
      showToast('Wiki 编译已开始——完成后版本号刷新、脏提示自动清除；期间对话照常可用', 'success')
      applyDetail(d)
    } finally { setBuilding(false) }
  }

  if (notFound) return <div className="card">任务不存在或已删除</div>
  if (!detail) return <div className="card">加载中…</div>

  const failedStep = detail.error ? (detail.steps || []).find(s => s.status === 'FAILED') : null
  const wiki = detail.wiki || {}
  // 12-04：对齐工作台 SupplierWikiPanel——已有版本时按钮明示「更新 / 重建」，
  // 不再是看起来只属于首次的「编译」（用户问"重新编辑 wiki 的按钮在哪"的可发现性根因）
  const wikiBtnLabel = wiki.revision != null ? '更新 / 重建 Wiki' : '编译 LLM Wiki'

  return (
    <div>
      {/* 头部 */}
      <div className="card" style={{ padding: '12px 18px' }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
          <span style={{ fontSize: 16, fontWeight: 700 }}>{ready ? '✅' : '🛰️'} {detail.name}</span>
          <span className="hook-badge">{detail.kbCode}</span>
          {detail.instanceName && <span className="hook-badge dim">实例：{detail.instanceName}</span>}
          {detail.running && !ready && <span className="hook-badge" style={{ color: '#3b82f6' }}><span className="spinner" style={{ width: 9, height: 9, marginRight: 5 }} />流水线推进中</span>}
          {ready && <span className="hook-badge" style={{ color: '#16a34a', background: 'rgba(22,163,74,.1)', borderColor: 'rgba(22,163,74,.3)' }}>💬 对话待命</span>}
          {detail.archived && <span className="hook-badge" style={{ color: '#6b7280', background: 'rgba(107,114,128,.1)', borderColor: 'rgba(107,114,128,.3)' }}>📦 已归档</span>}
          <div style={{ flex: 1 }} />
          {!detail.archived && (
            <button type="button" className="btn" data-archive-button-top disabled={archiving} onClick={archive}>
              {archiving ? '归档中…' : '📦 归档'}
            </button>
          )}
          <button className="btn" style={{ fontSize: 11, padding: '2px 10px', color: 'var(--error)' }} onClick={remove}>删除任务</button>
        </div>
      </div>

      {/* 常驻「待你确认」卡：agent 命中卡点时置顶显示问题原文，答复框就在下面（不是消息流里的一行） */}
      {!detail.archived && <PendingQuestionCard detail={detail} onAnswer={answerPending} />}

      {/* 两段步骤条 */}
      <div className="card" style={{ marginTop: 14, padding: '16px 20px' }}>
        <div style={{ display: 'flex', alignItems: 'flex-start' }}>
          {STEPS.map((s, i) => {
            const st = stepOf(detail, s.key)
            const style = STEP_STYLE[st.status] || STEP_STYLE.PENDING
            return (
              <div key={s.key} style={{ display: 'flex', alignItems: 'flex-start', flex: i < STEPS.length - 1 ? 1 : 'none' }}>
                <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', width: 92 }}>
                  <span className="wf-dot" style={{ background: st.status === 'DONE' ? '#16a34a' : st.status === 'FAILED' ? '#dc2626' : st.status === 'RUNNING' ? '#3b82f6' : '#d1d5db', color: '#fff', boxShadow: st.status === 'RUNNING' ? '0 0 0 3px rgba(59,130,246,.22)' : undefined }}>
                    {st.status === 'DONE' ? '✓' : st.status === 'FAILED' ? '✕' : st.status === 'RUNNING' ? '' : s.icon}
                    {st.status === 'RUNNING' && <span className="spinner" style={{ width: 9, height: 9, borderWidth: 1.5 }} />}
                  </span>
                  <div style={{ fontSize: 12, fontWeight: st.status === 'RUNNING' || st.status === 'FAILED' ? 700 : 500, marginTop: 6, color: st.status === 'PENDING' ? 'var(--text-dim)' : 'var(--text)' }}>{s.label}</div>
                  <div style={{ fontSize: 11, color: style.color }}>{style.label}</div>
                </div>
                {i < STEPS.length - 1 && <span style={{ flex: 1, height: 2, background: 'var(--border, #e5e7eb)', marginTop: 11, minWidth: 24 }} />}
              </div>
            )
          })}
        </div>

        {/* 失败原因 + 重试本段（A5） */}
        {failedStep && (
          <div style={{ marginTop: 14, padding: '10px 12px', border: '1px solid rgba(220,38,38,.4)', background: 'rgba(220,38,38,.06)', borderRadius: 8 }}>
            <div style={{ fontSize: 12.5, fontWeight: 700, color: '#dc2626' }}>
              ⚠️ 「{STEPS.find(s => s.key === failedStep.key)?.label}」段失败
            </div>
            <div style={{ fontSize: 12.5, color: 'var(--text)', marginTop: 6, whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>{detail.error}</div>
            <button className="btn btn-primary" style={{ fontSize: 12, padding: '4px 14px', marginTop: 8 }} onClick={retryStage}>
              🔄 重试本段
            </button>
          </div>
        )}

        {/* 当前段实时进度 */}
        {!ready && !failedStep && <RunningPanel detail={detail} />}
      </div>

      {/* 站点抓取可见性（11-24-adhoc-site-crawl SC2/SC3）：进度/取消/产物目录/失败页原因，有站点条目即常驻 */}
      <SiteCrawlPanel detail={detail} showToast={showToast} />

      {/* Wiki 状态卡（版本/来源数/页数）+ MS4「编译 LLM Wiki」显式按钮 */}
      <div className="card" style={{ marginTop: 14, padding: '14px 20px' }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
          <span style={{ fontSize: 14, fontWeight: 700 }}>🕸️ LLM Wiki</span>
          <span className="hook-badge" style={wiki.status === 'READY' ? { color: '#16a34a', background: 'rgba(22,163,74,.1)', borderColor: 'rgba(22,163,74,.3)' } : undefined}>
            {WIKI_LABEL[wiki.status] || wiki.status || '—'}
          </span>
          {wiki.revision != null && <span className="hook-badge dim">版本 #{wiki.revision}</span>}
          {wiki.sourceCount != null && <span className="hook-badge dim">来源 {wiki.sourceCount} 个</span>}
          {wiki.pageCount != null && wiki.status === 'READY' && <span className="hook-badge dim">页面 {wiki.pageCount} 页</span>}
          {wiki.status === 'BUILDING' && wiki.phase && <span style={{ fontSize: 12, color: '#3b82f6' }}>{wiki.phase}</span>}
          {wiki.status === 'FAILED' && wiki.error && <span style={{ fontSize: 12, color: 'var(--error)', wordBreak: 'break-all' }}>{wiki.error}</span>}
          <div style={{ flex: 1 }} />
          {/* MS4：编译只能由用户点这里触发——绝不会自动开编 */}
          <button className="btn btn-primary" data-build-wiki style={{ fontSize: 12.5, padding: '5px 16px' }}
            disabled={building || detail.running || wiki.status === 'BUILDING' || !!detail.archived}
            onClick={() => buildWiki(false)}>
            {building ? '提交中…' : wiki.status === 'BUILDING' || detail.running ? '编译推进中…' : wikiBtnLabel}
          </button>
        </div>

        {/* MS4/MS8.4 拦截卡：默认路径必须走"拦"——点名是哪几条、原因原文铺开；
            只有全部未就绪项都是 FAILED 才出现"显式勾选跳过"，跳过即永久记录"本版缺 N 项材料" */}
        {buildBlock && (
          <div data-build-blocked style={{ marginTop: 10, padding: '10px 12px', border: '1px solid rgba(220,38,38,.4)', background: 'rgba(220,38,38,.06)', borderRadius: 8 }}>
            <div style={{ fontSize: 12.5, fontWeight: 700, color: '#dc2626' }}>⛔ 编译被拦住（不会静默跳过——缺页的 Wiki 看起来完全正常，比红着更危险）</div>
            <div style={{ fontSize: 12.5, marginTop: 6, whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}>{buildBlock.error}</div>
            {Array.isArray(buildBlock.blocked) && buildBlock.blocked.length > 0 && (
              <div style={{ marginTop: 6 }}>
                {buildBlock.blocked.map(b => (
                  <div key={b.id} data-blocked-row style={{ fontSize: 11.5, marginTop: 3, wordBreak: 'break-all' }}>
                    · <b>{b.title}</b>（{b.label}）{b.error ? <span style={{ color: 'var(--error)' }}>：{b.error}</span> : ''}
                  </div>
                ))}
              </div>
            )}
            {buildBlock.code === 'HAS_FAILED' && (
              <div style={{ marginTop: 8 }}>
                <label style={{ display: 'flex', alignItems: 'flex-start', gap: 6, fontSize: 12, cursor: 'pointer' }}>
                  <input type="checkbox" data-skip-failed checked={skipConsent} onChange={ev => setSkipConsent(ev.target.checked)} style={{ marginTop: 2 }} />
                  我明确知道：跳过上述失败材料编译，本版 Wiki 将<b>缺 {buildBlock.blocked.length} 项材料</b>，且缺项会永久记录在版本 meta 与本页横幅上
                </label>
                <button className="btn btn-danger" data-build-skip style={{ fontSize: 12, padding: '4px 14px', marginTop: 6 }}
                  disabled={!skipConsent} onClick={() => buildWiki(true)}>
                  跳过失败项编译（永久记录缺项）
                </button>
              </div>
            )}
            {buildBlock.code === 'NOT_PARSED' && (
              <div style={{ fontSize: 11.5, color: 'var(--text-dim)', marginTop: 6 }}>
                未解析的材料没有"跳过"选项——请先在上方材料清单勾选后点「解析 / 抓取所选材料」，全部就绪后再编译。
              </div>
            )}
          </div>
        )}

        {/* MS8.4 永久账本：跳过失败项编译出来的版本，横幅常驻记录"本版缺 N 项材料"（跟着版本号走，不会消失） */}
        {detail.wikiMissing && detail.wikiMissing.count > 0
          && (detail.wikiMissing.revision == null || detail.wikiMissing.revision === wiki.revision) && (
          <div data-wiki-missing style={{ marginTop: 10, padding: '8px 12px', border: '1px solid rgba(220,38,38,.35)', background: 'rgba(220,38,38,.05)', borderRadius: 8, fontSize: 12.5, color: '#b91c1c', wordBreak: 'break-all' }}>
            ⚠️ 本版{detail.wikiMissing.revision != null ? `（#${detail.wikiMissing.revision}）` : ''}缺 {detail.wikiMissing.count} 项材料（编译时经你确认跳过了失败项）：
            {(detail.wikiMissing.titles || []).join('、')}。此记录永久保留；重试材料成功后重新点「编译 LLM Wiki」即可产出完整版。
          </div>
        )}

        {/* MS5 脏提示（只提示不动手）：材料变更（新增/重新解析）后常驻，等用户自己点编译 */}
        {(detail.pendingMaterialCount || 0) > 0 && (
          <div data-wiki-rebuilding style={{ marginTop: 10, padding: '8px 12px', border: '1px solid rgba(245,158,11,.4)', background: 'rgba(245,158,11,.08)', borderRadius: 8, fontSize: 12.5, color: 'var(--warn)' }}>
            ⚠️ 有 {detail.pendingMaterialCount} 项材料变更（新增/重新解析）尚未编译进 Wiki —— 点「{wikiBtnLabel}」生效
            {Array.isArray(detail.pendingMaterialTitles) && detail.pendingMaterialTitles.length > 0
              ? `（涉及：${detail.pendingMaterialTitles.slice(0, 5).join('、')}${detail.pendingMaterialTitles.length > 5 ? ' 等' : ''}）` : ''}。
            {wiki.status === 'READY' ? `旧版本 #${wiki.revision} 期间继续可用；` : ''}对话照常可用，agent 不会假装 Wiki 已覆盖这些材料。
          </div>
        )}
        {/* KD3（修正版）：删除材料**不自动**重编译——只提示"有移除尚未生效"，等用户自己点编译。
            移除语义与新增分开计数：删除绝不会被显示成"新增 N 条材料"，删完也不会毫无提示。 */}
        {(detail.pendingRemovalCount || 0) > 0 && (
          <div data-removal-pending style={{ marginTop: 10, padding: '8px 12px', border: '1px solid rgba(245,158,11,.4)', background: 'rgba(245,158,11,.08)', borderRadius: 8, fontSize: 12.5, color: 'var(--warn)' }}>
            已有 {detail.pendingRemovalCount} 项材料变更（移除）尚未编译进 Wiki。当前版本仍含已移除的内容，请点击「{wikiBtnLabel}」重新编译 LLM Wiki。
          </div>
        )}
        {/* KD5：材料被删空时的可读状态——旧 Wiki 版本保留可查；如实说明此时重编译会因无来源被拒绝（不会产生空 Wiki），
            指引先补充材料；「重试本段」不受影响（失败时照常显示、可点）。 */}
        {(detail.kbEntries || []).length === 0 && wiki.status === 'READY' && (
          <div data-kb-empty style={{ marginTop: 10, padding: '8px 12px', border: '1px solid rgba(220,38,38,.35)', background: 'rgba(220,38,38,.05)', borderRadius: 8, fontSize: 12.5, color: '#b91c1c' }}>
            材料已全部移除。此时重编译会因没有任何可用来源被拒绝（不会产生空 Wiki），旧 Wiki 版本保留可查；建议先通过「继续补充材料」补充材料，再重新编译。
          </div>
        )}
      </div>

      {/* 对话框：任何阶段都可说话——Wiki 未就绪时本轮不带 Wiki 入口，只带一行阶段说明 */}
      <ChatPanel taskId={taskId} showToast={showToast} wikiReady={ready} taskStatus={detail.status} chatNonce={chatNonce} archived={!!detail.archived} />

      {/* 继续补充材料（S1/S2）：追加文档来源 / 聊天记录 / 笔记双框；追加成功后自动重编译 Wiki（S3） */}
      {!detail.archived && (
        <AppendSourcesPanel taskId={taskId} disabled={!!detail.running} showToast={showToast}
          onAppended={() => setAppendNonce(n => n + 1)} />
      )}

      {/* 知识库条目（KD1 细粒度权限 + MS3/MS8 手动模式）：无补充表单——添加入口只有上方「继续补充材料」面板
          （含笔记双框），不出现两套添加入口；adhocTaskId 打开手动模式：行勾选 + 「解析 / 抓取所选材料」工具栏
          （BFS 整站递归在执行时选）+ 失败原因原文铺行 + 单条「重试」只重跑这一条；阶段下拉不放开。
          Wiki 编译推进中暂隐「✕」（避免与编译取材抢同一条目），轮询结束自动恢复。 */}
      <KbPanel kbCode={detail.kbCode} showToast={showToast}
        adhocTaskId={taskId} siteDefault={!!detail.siteCrawl}
        canAdd={false} canDelete={!detail.running && !detail.archived} canReparse={!detail.archived} canStage={false}
        panelHint="本任务材料：添加只登记（未执行）；勾选后点「解析 / 抓取所选材料」，失败行可单条「重试」，删除/重解析照常；补充材料请用上方「继续补充材料」面板，删除过的来源重新贴上即可恢复"
        deleteNotice="当前 Wiki 版本仍含该内容，需重新点「编译 LLM Wiki」才生效。"
        onChanged={() => setAppendNonce(n => n + 1)} />

      {/* 页面最下面：归档区。未归档可直接归档（记录当前实例/目录/session 快照）；已归档只读展示快照 */}
      <div className="card adhoc-archive-panel" data-archive-panel style={{ marginTop: 14, padding: '14px 20px' }}>
        {detail.archived ? (
          <div data-archived-info>
            <div style={{ fontSize: 14, fontWeight: 700 }}>📦 已归档</div>
            <div className="adhoc-archived-grid">
              <span>任务 id</span><span>#{detail.id ?? taskId}</span>
              <span>实例</span><span>{detail.archivedInstanceName || detail.instanceName || (detail.archivedInstanceId ? `#${detail.archivedInstanceId}` : '—')}</span>
              <span>sessionId</span><span><code>{detail.sessionId || '无'}</code></span>
              <span>工作目录</span><span><code>{detail.archivedSessionDir || '—'}</code></span>
              <span>归档时间</span><span>{fmtTime(detail.archivedAt)}</span>
            </div>
            <div style={{ fontSize: 12, color: 'var(--text-dim)', marginTop: 10 }}>
              已归档，只读；需要继续请到「📦 读取存档」选择实例恢复该 session。
            </div>
          </div>
        ) : (
          <div className="adhoc-archive-action">
            <div>
              <div style={{ fontSize: 14, fontWeight: 700 }}>📦 归档</div>
              <div style={{ fontSize: 12, color: 'var(--text-dim)', marginTop: 4 }}>
                任务做完后可归档：记录任务 id、名称、绑定实例、工作目录与当前 Claude Code session 快照，
                任务从默认列表移入「读取存档」，之后可随时选择实例恢复该 session 继续。
              </div>
            </div>
            <button type="button" className="btn" data-archive-button disabled={archiving} onClick={archive}>
              {archiving ? '归档中…' : '📦 归档'}
            </button>
          </div>
        )}
      </div>
    </div>
  )
}

// ===== 继续补充材料（11-23 S1/S2 → 11-24-adhoc-manual-stages MS2：添加只登记，绝不自动跑） =====

/**
 * 任务详情页底部的追加入口：文档来源（多行，类型由后端 DocParser 唯一权威判定）/ 聊天记录 / 笔记双框。
 * 笔记双框（用户诉求原话）：框一「主要内容」= 自己的理解/结论/待办；框二「原文」= 粘贴的原始文本，
 * 后端逐字保存（不 trim、不改空白）。原文框**不做 trim 直传**——粘贴内容长什么样就存什么样。
 * <b>手动模式（MS2）</b>：文档来源只登记为「未执行 STAGED」——不抓取、不解析、不编译；
 * BFS 整站递归的选择在下方材料清单的「解析 / 抓取所选材料」工具栏上（执行时才决定）。
 * 聊天记录/笔记是"内容即材料"，登记即已解析（DONE）。disabled=Wiki 编译推进中（后端同一把串行闸兜底）。
 */
function AppendSourcesPanel({ taskId, disabled, showToast, onAppended }) {
  const [feishuDoc, setFeishuDoc] = useState('')   // 12-02：需求文档（飞书链接）显式入口
  const [docSources, setDocSources] = useState('')
  const [chat, setChat] = useState('')
  const [chatTitle, setChatTitle] = useState('')
  const [noteTitle, setNoteTitle] = useState('')
  const [noteSummary, setNoteSummary] = useState('')
  const [noteRaw, setNoteRaw] = useState('')
  const [saving, setSaving] = useState(false)

  const hasInput = !!(docSources.trim() || feishuDoc.trim() || chat.trim() || noteSummary.trim() || noteRaw.trim())

  async function submit() {
    if (saving || disabled) return
    if (!hasInput) return showToast('请至少填写一项：文档来源 / 聊天记录 / 笔记（主要内容或原文）', 'error')
    setSaving(true)
    try {
      const body = {}
      // 需求文档与文档来源同通道提交（后端 detectSourceType 自动归 feishu_doc，双入口同一判定）
      const docsAll = [feishuDoc.trim(), docSources.trim()].filter(Boolean).join('\n')
      if (docsAll) body.docSources = docsAll
      if (chat.trim()) {
        body.chat = chat
        if (chatTitle.trim()) body.chatTitle = chatTitle.trim()
      }
      if (noteSummary.trim() || noteRaw.trim()) {
        if (noteTitle.trim()) body.noteTitle = noteTitle.trim()
        body.noteSummary = noteSummary   // 原样直传：原文/主要内容的空白由后端按契约保存
        body.noteRaw = noteRaw
      }
      const res = await fetch(`/api/ad-hoc-tasks/${taskId}/append-sources`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
      })
      const d = await res.json().catch(() => ({}))
      if (!res.ok) throw new Error(d.error || '追加失败')
      const added = (d.added || []).length
      const dup = (d.duplicated || []).length
      const restored = (d.restored || []).length
      // KD4：删过又贴回来的来源——明确告知"已恢复该来源"（墓碑已清除），绝不静默
      if (restored > 0) {
        showToast(`已恢复该来源（${d.restored.slice(0, 3).join('、')}${restored > 3 ? ' 等' : ''}）——此前删除过的材料已重新登记`, 'success')
      } else if (added > 0) {
        showToast(`已登记 ${added} 项材料${dup ? `（另去重跳过 ${dup} 项）` : ''}——未抓取、未解析：请在材料清单勾选后点「解析 / 抓取所选材料」，全部就绪后再点「编译 LLM Wiki」`, 'success')
      } else {
        showToast(`材料都已在知识库中（去重跳过 ${dup} 项）`, 'success')
      }
      setDocSources(''); setFeishuDoc(''); setChat(''); setChatTitle(''); setNoteTitle(''); setNoteSummary(''); setNoteRaw('')
      onAppended?.()
    } catch (e) {
      showToast(e.message, 'error')
    } finally { setSaving(false) }
  }

  return (
    <div className="card" data-append-sources style={{ marginTop: 14, padding: '14px 20px' }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
        <span style={{ fontSize: 14, fontWeight: 700 }}>📎 继续补充材料</span>
        <span style={{ fontSize: 11, color: 'var(--text-dim)' }}>
          随时添加：文档来源 / 聊天记录 / 笔记（主要内容 + 原文两个框）。<b>添加只登记，不抓取、不解析、不编译</b>——解析与编译都在下方材料清单由你点击触发。
        </span>
        {disabled && (
          <span className="hook-badge" style={{ color: 'var(--warn)', background: 'rgba(245,158,11,.12)', borderColor: 'rgba(245,158,11,.4)' }}>
            Wiki 编译推进中，暂不能追加（等编译结束）
          </span>
        )}
      </div>

      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(320px, 1fr))', gap: 12, marginTop: 12 }}>
        {/* 需求文档（12-02-kb-lark-cli）：飞书 docx/wiki 链接 → lark-cli 拉正文；未登录时条目行卡点给登录命令 */}
        <div className="form-group" style={{ margin: 0 }}>
          <label className="form-label">需求文档（飞书文档 / 飞书项目 story 链接，自动识别：docx·wiki 拉正文，story 拉需求描述并作为每轮动作评论的回写目标）</label>
          <input className="form-input" data-append-feishu-doc type="url"
            placeholder="https://xxx.feishu.cn/docx/… 或 https://project.feishu.cn/<空间>/<工作项类型>/detail/<id>"
            value={feishuDoc} disabled={disabled} onChange={e => setFeishuDoc(e.target.value)} />
          <div style={{ fontSize: 11, color: 'var(--text-dim)', marginTop: 6 }}>
            添加后点「解析」拉取；若 lark-cli / meegle 未登录，条目会给出 <b>lark-cli auth login</b> 或 <b>meegle auth login</b> 指引，登录后点「重新解析」即可。story 入库后，与实例每完成一轮实质动作会自动发进展评论到该 story。
          </div>
        </div>

        {/* 文档来源（多行） */}
        <div className="form-group" style={{ margin: 0 }}>
          <label className="form-label">文档来源（每行一条：http(s) 链接 / 飞书文档链接 / .pdf / .html / .md/.txt / .docx/.pptx/.xlsx/.doc 本地路径，类型自动判定）</label>
          <textarea className="form-input" data-append-docs rows={4}
            style={{ fontFamily: 'var(--font-mono)', fontSize: 12.5, resize: 'vertical' }}
            placeholder={'https://docs.supplier.com/api-v2\nD:\\docs\\补充说明.docx'}
            value={docSources} disabled={disabled} onChange={e => setDocSources(e.target.value)} />
          {/* MS3：BFS 整站递归的选择不在添加时——加一个 URL ≠ 要爬全站；到材料清单点「解析」时再选 */}
          <div style={{ fontSize: 11, color: 'var(--text-dim)', marginTop: 6 }}>
            添加后条目为「未执行」；要单页还是<b>整站递归（BFS，≤200 页）</b>，在材料清单点「解析 / 抓取所选材料」时再选。
          </div>
        </div>

        {/* 聊天记录 */}
        <div className="form-group" style={{ margin: 0 }}>
          <label className="form-label">聊天记录（粘贴与对接人的沟通内容）</label>
          <input className="form-input" style={{ fontSize: 12, marginBottom: 6 }} placeholder="标题（可选）"
            value={chatTitle} disabled={disabled} onChange={e => setChatTitle(e.target.value)} />
          <textarea className="form-input" data-append-chat rows={4} style={{ fontSize: 12.5, resize: 'vertical' }}
            placeholder="对接群里确认：字段改用 v2……"
            value={chat} disabled={disabled} onChange={e => setChat(e.target.value)} />
        </div>
      </div>

      {/* 笔记双框（S2 用户诉求：一个框主要内容、一个框原文） */}
      <div style={{ marginTop: 12, border: '1px solid var(--border,#e5e7eb)', borderRadius: 10, padding: '10px 14px', background: 'rgba(59,130,246,.03)' }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
          <span style={{ fontSize: 12.5, fontWeight: 700 }}>📝 笔记</span>
          <input className="form-input" style={{ width: 200, fontSize: 12 }} placeholder="标题（可选）"
            value={noteTitle} disabled={disabled} onChange={e => setNoteTitle(e.target.value)} />
          <span style={{ fontSize: 11, color: 'var(--text-dim)' }}>两个框至少填一个；「原文」逐字保存（不改写、不裁剪、不重排空白）</span>
        </div>
        <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(300px, 1fr))', gap: 12, marginTop: 8 }}>
          <div>
            <label className="form-label">① 主要内容（你的理解 / 结论 / 待办）</label>
            <textarea className="form-input" data-append-note-summary rows={5} style={{ fontSize: 12.5, resize: 'vertical' }}
              placeholder="例：取消接口必须带订单号；押金口径待确认，下周一前给结论。"
              value={noteSummary} disabled={disabled} onChange={e => setNoteSummary(e.target.value)} />
          </div>
          <div>
            <label className="form-label">② 原文（直接粘贴：邮件 / 群消息 / 口头约定原话 / 合同条款…）</label>
            <textarea className="form-input" data-append-note-raw rows={5}
              style={{ fontFamily: 'var(--font-mono)', fontSize: 12.5, resize: 'vertical' }}
              placeholder={'粘贴原始文本，保存时原样入库（含换行与空白）……'}
              value={noteRaw} disabled={disabled} onChange={e => setNoteRaw(e.target.value)} />
          </div>
        </div>
      </div>

      <div style={{ display: 'flex', alignItems: 'center', gap: 10, marginTop: 12 }}>
        <button className="btn btn-primary" data-append-submit style={{ fontSize: 12.5, padding: '6px 18px' }}
          disabled={disabled || saving || !hasInput} onClick={submit}>
          {saving ? '登记中…' : '＋ 添加材料（只登记，不抓取）'}
        </button>
        <span style={{ fontSize: 11, color: 'var(--text-dim)' }}>
          重复追加同一条来源/同一段笔记不会产生重复条目；添加后到材料清单点「解析 / 抓取所选材料」，全部就绪后点「编译 LLM Wiki」。
        </span>
      </div>
    </div>
  )
}

// ===== 当前段实时进度 =====

function RunningPanel({ detail }) {
  const running = (detail.steps || []).find(s => s.status === 'RUNNING')
  if (!running) return null

  if (running.key === 'INGEST') {
    const entries = detail.kbEntries || []
    const parsing = entries.filter(e => ['RAW', 'PENDING', 'PARSING'].includes(e.status))
    return (
      <div style={{ marginTop: 14 }}>
        <div style={{ fontSize: 12.5, color: '#3b82f6' }}>
          <span className="spinner" style={{ width: 9, height: 9, marginRight: 6 }} />
          {parsing.length > 0
            ? `正在入库解析关联文档（${entries.length - parsing.length}/${entries.length} 就绪）…`
            : '材料已就绪，即将开始编译 Wiki…'}
        </div>
        <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap', marginTop: 8 }}>
          {entries.map(e => {
            const st = KB_STATUS[e.status] || { label: e.status, color: '#6b7280' }
            return (
              <span key={e.id} className="hook-badge" style={{ color: st.color, background: st.color + '14', borderColor: st.color + '40' }}
                data-tooltip={e.source || e.title} tabIndex={0}>
                {(['PARSING', 'PENDING'].includes(e.status)) && <span className="spinner" style={{ width: 8, height: 8, marginRight: 4, borderWidth: 1.5 }} />}
                {(e.title || `条目#${e.id}`).slice(0, 24)} · {st.label}
              </span>
            )
          })}
        </div>
      </div>
    )
  }

  // WIKI 段
  const wiki = detail.wiki || {}
  return (
    <div style={{ marginTop: 14, fontSize: 12.5, color: '#3b82f6' }}>
      <span className="spinner" style={{ width: 9, height: 9, marginRight: 6 }} />
      正在编译 LLM Wiki…
      {wiki.phase ? `（${wiki.phase}）` : wiki.status ? `（${WIKI_LABEL[wiki.status] || wiki.status}）` : ''}
    </div>
  )
}

// ===== 站点抓取可见性（11-24-adhoc-site-crawl SC2/SC3） =====

/**
 * 站点条目进度面板：抓取中显示「已入 N 页 / 共发现 M 页」+「取消抓取」（复用现成 cancelCrawl 端点），
 * 完成后显示总页数与产物目录，失败/跳过页列出前 3 条原因（不静默丢页）。
 * 数据源 = detail.kbEntries：AdHocService.detail 把 crawlNow/persistPages 逐页回写的
 * meta.found/loaded/failed/pending/partial 透传上来；失败原因走现成页面清单接口
 * /api/supplier-kb/{kb}/entries/{id}/pages（与 KbPanel「📑 页面」弹窗同一数据源）。
 * 超限（发现第 201 页）时条目按 SiteCrawler 原始错误落 FAILED，本面板原样展示，不截成"部分成功"。
 */
function SiteCrawlPanel({ detail, showToast }) {
  const siteEntries = (detail.kbEntries || []).filter(e => e.site)
  if (siteEntries.length === 0) return null
  return (
    <div className="card" data-site-crawl-panel style={{ marginTop: 14, padding: '14px 20px' }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
        <span style={{ fontSize: 14, fontWeight: 700 }}>🕸 站点抓取</span>
        <span style={{ fontSize: 11, color: 'var(--text-dim)' }}>
          同站点 BFS 递归抓取（≤200 页，发现第 201 页整体报错不冒充完整）；站点条目全部就绪前不会编译 Wiki
        </span>
      </div>
      {siteEntries.map(e => <SiteCrawlRow key={e.id} kbCode={detail.kbCode} entry={e} showToast={showToast} />)}
    </div>
  )
}

function SiteCrawlRow({ kbCode, entry: e, showToast }) {
  const [failedPages, setFailedPages] = useState([])
  const crawling = ['RAW', 'PENDING', 'PARSING'].includes(e.status)
  // 失败/跳过原因：抓取中 3s 轮询；终态（DONE 部分导入 / FAILED）也拉一次——原因必须可见，不静默丢页
  useEffect(() => {
    let alive = true
    const load = () => fetch(`/api/supplier-kb/${encodeURIComponent(kbCode || '')}/entries/${e.id}/pages`)
      .then(r => r.ok ? r.json() : [])
      .then(rows => { if (alive && Array.isArray(rows)) setFailedPages(rows.filter(p => p.status === 'failed')) })
      .catch(() => {})
    load()
    if (!crawling) return () => { alive = false }
    const t = setInterval(load, 3000)
    return () => { alive = false; clearInterval(t) }
  }, [kbCode, e.id, crawling])

  async function cancel() {
    const res = await fetch(`/api/supplier-kb/entries/${e.id}/cancel`, { method: 'POST' })
    if (!res.ok) { const d = await res.json().catch(() => ({})); return showToast(d.error || '取消失败', 'error') }
    showToast('已请求取消：当前页抓完后停止，条目按「导入中断」如实落失败态，不会伪装完成', 'success')
  }

  const dir = String(e.mdPath || '').replace(/[/\\]index\.md$/i, '')
  return (
    <div data-site-progress style={{ marginTop: 10, padding: '8px 12px', border: '1px solid var(--border,#e5e7eb)', borderRadius: 8, fontSize: 12.5 }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
        <span style={{ fontWeight: 600, maxWidth: 320, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}
          data-tooltip={e.source} tabIndex={0}>{e.title || e.source}</span>
        {crawling && (
          <>
            <span className="spinner" style={{ width: 9, height: 9 }} />
            <span data-site-progress-text style={{ color: '#3b82f6' }}>
              站点抓取中：已入 {e.loaded || 0} 页 / 共发现 {e.found || 0} 页
              {(e.failed || 0) > 0 ? `（失败 ${e.failed}）` : ''}
            </span>
            <button className="btn" data-site-cancel style={{ fontSize: 11, padding: '2px 10px', color: 'var(--error)' }} onClick={cancel}>✋ 取消抓取</button>
          </>
        )}
        {e.status === 'DONE' && (
          <span data-site-progress-text style={{ color: e.partial ? '#b45309' : '#16a34a', wordBreak: 'break-all' }}>
            ✅ 站点抓取完成：共 {e.found ?? '-'} 页（载入 {e.loaded ?? '-'}{(e.failed || 0) > 0 ? `，失败 ${e.failed}` : ''}）
            {dir ? ` · 产物目录 ${dir}` : ''}
            {e.partial ? ' · ⚠️ 部分导入（失败页原因见下，缺口未冒充完整）' : ''}
          </span>
        )}
        {e.status === 'FAILED' && (
          <span data-site-progress-text style={{ color: 'var(--error)', wordBreak: 'break-all' }}>❌ 站点抓取失败：{e.error}</span>
        )}
      </div>
      {failedPages.length > 0 && (
        <div data-site-fail-reasons style={{ marginTop: 6, fontSize: 11.5, color: 'var(--error)' }}>
          失败/跳过页（前 3 条原因{failedPages.length > 3 ? `，共 ${failedPages.length} 页，全部原因见下方知识库「📑 页面」` : ''}）：
          {failedPages.slice(0, 3).map(p => (
            <div key={p.id} style={{ marginTop: 2, wordBreak: 'break-all' }}>· {p.url}：{p.error || '(无原因文本)'}</div>
          ))}
        </div>
      )}
    </div>
  )
}

// ===== 常驻「待你确认」卡（PRD 11-17-adhoc-blocker-notify 决策 3/4） =====

/**
 * agent 命中卡点（对话轮回复里出现【卡点】，或 Wiki 编译产物里检出【卡点】）时，后端把问题原文
 * 落到 ad_hoc_task.pending_question，本卡据此常驻页面顶部：琥珀色、问题原文、答复框就在下面。
 * 页面这张卡是**权威事实源**，飞书私聊只是提醒——所以通知失败也要在这里明说（notifyError）。
 * 用户在下面回一句（或在对话框回一句）即视为答复：后端清空 pending_question，卡片收起，同一主会话续跑。
 * 问题原文必须可拖选复制（用户最常干的事就是把它拷走），故 detail 轮询只在数据真变化时才 setState。
 */
function PendingQuestionCard({ detail, onAnswer }) {
  const [answer, setAnswer] = useState('')
  const [sending, setSending] = useState(false)
  const inputRef = useRef(null)
  // X1：多行 composer 自适应高度（1 行起，约 6 行封顶内部滚动；发送清空后自动收回单行）
  useEffect(() => { autoGrow(inputRef.current) }, [answer])
  const question = (detail?.pendingQuestion || '').trim()
  if (!question) return null

  async function submit() {
    const text = answer.trim()
    if (!text || sending) return
    setSending(true)
    try { await onAnswer(text); setAnswer('') } finally { setSending(false) }
  }

  return (
    <div className="card" data-pending-question
      style={{ marginTop: 14, padding: '14px 20px', border: '1px solid rgba(245,158,11,.45)', background: 'rgba(245,158,11,.08)' }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
        <span style={{ fontSize: 14, fontWeight: 700, color: 'var(--warn)' }}>待你确认</span>
        <span style={{ fontSize: 11.5, color: 'var(--warn)' }}>
          agent 已停下本轮等你拍板（提问纪律要求：输出问题之前不改代码、不写文件）
        </span>
        <div style={{ flex: 1 }} />
        {detail.notifyError
          ? <span className="hook-badge" style={{ color: '#dc2626', background: 'rgba(220,38,38,.1)', borderColor: 'rgba(220,38,38,.35)' }}
              data-tooltip="飞书私聊没发出去，但本卡就是权威事实源，在这里答复即可" tabIndex={0}>
              飞书通知失败：{detail.notifyError}
            </span>
          : <span className="hook-badge" style={{ color: '#16a34a', background: 'rgba(22,163,74,.1)', borderColor: 'rgba(22,163,74,.3)' }}>
              飞书已通知{detail.notifiedAt ? ` · ${String(detail.notifiedAt).replace('T', ' ').substring(5, 16)}` : ''}
            </span>}
      </div>
      <div data-pending-question-text style={{ marginTop: 10, padding: '10px 12px', borderRadius: 8, background: 'var(--surface)', border: '1px solid rgba(245,158,11,.25)', fontSize: 12.5, lineHeight: 1.75, color: 'var(--text)', whiteSpace: 'pre-wrap', wordBreak: 'break-word', userSelect: 'text', cursor: 'text' }}>
        {question}
      </div>
      <div style={{ display: 'flex', gap: 8, marginTop: 10, alignItems: 'flex-end' }}>
        <textarea ref={inputRef} rows={1} className="form-input" data-pending-answer
          style={{ flex: 1, resize: 'none', overflowY: 'auto', fontFamily: 'inherit' }}
          placeholder={`直接在这里答复（例：上限按 20 家）——agent 在同一会话继续（${COMPOSER_HINT}）`}
          value={answer} onChange={e => setAnswer(e.target.value)}
          onKeyDown={e => handleComposerKey(e, submit, { multiline: true })} />
        <button className="btn btn-primary" style={{ flexShrink: 0 }} disabled={!answer.trim() || sending} onClick={submit}>
          {sending ? '发送中…' : '答复并继续'}
        </button>
      </div>
    </div>
  )
}

// ===== 对话框（与绑定实例主会话随问随答：实例空闲立即回答；真有一轮在跑才排队，忙完即答） =====

/** 单条对话行是否等价（用于轮询合并：等价则复用旧对象引用，React 直接跳过重渲染） */
const sameMsg = (a, b) => !!a && !!b && a.id === b.id && a.role === b.role && a.status === b.status
  && a.text === b.text && String(a.createdAt) === String(b.createdAt)

/**
 * 轮询回来的行与现有行合并：内容全等 → 返回原数组引用（setState 直接 bail out，一次重渲染都不发生）；
 * 部分变化 → 未变的行保留原对象引用（配合 React.memo 的气泡，PENDING 行的进度文字每 2.5s 变化时，
 * 已完成回复的 markdown 不会被重新解析、DOM 子树不被替换，用户拖到一半的选区不会被冲掉）。
 */
function mergeMsgs(prev, next) {
  if (!Array.isArray(next)) return prev
  if (prev.length === next.length && prev.every((row, i) => sameMsg(row, next[i]))) return prev
  return next.map(row => {
    const old = prev.find(p => p.id === row.id)
    return sameMsg(old, row) ? old : row
  })
}

/** 单条气泡：memo 化，只有本行数据（或 PENDING 行的 tick）变化才重渲染 markdown */
const MessageBubble = memo(function MessageBubble({ m, tick }) {
  if (m.role === 'user') {
    return (
      <div data-msg-id={m.id} data-role="user" style={{ alignSelf: 'flex-end', maxWidth: '78%', background: 'var(--accent,#2563eb)', color: '#fff', borderRadius: '10px 10px 2px 10px', padding: '7px 11px', fontSize: 12.5, whiteSpace: 'pre-wrap', userSelect: 'text' }}>
        {m.text}
        <div style={{ fontSize: 10, opacity: .65, marginTop: 3 }}>{String(m.createdAt).substring(11, 16)}</div>
      </div>
    )
  }
  const blocked = m.status === 'BLOCKED'
  return (
    <div data-msg-id={m.id} data-role="agent" style={{
      alignSelf: 'flex-start', maxWidth: '86%', fontSize: 12.5,
      background: blocked ? 'rgba(245,158,11,.08)' : 'rgba(107,114,128,.1)',
      border: blocked ? '1px solid rgba(245,158,11,.45)' : '1px solid var(--border,#e5e7eb)',
      borderRadius: '10px 10px 10px 2px', padding: '7px 11px',
    }}>
      {blocked && (
        <div style={{ fontSize: 11, fontWeight: 700, color: 'var(--warn)', marginBottom: 4 }}>
          待你确认 · 本轮已停手（问题原文见页面顶部「待你确认」卡）
        </div>
      )}
      {m.status === 'PENDING' ? (
        m.text ? (
          // 后端回写的实时进度摘要 — 灰色小字 + spinner，不走 ReactMarkdown（防止误认成最终答案）
          <span style={{ color: 'var(--text-dim)', fontSize: 12 }}>
            <span className="spinner" style={{ width: 9, height: 9, display: 'inline-block', marginRight: 6 }} />
            {m.text}
          </span>
        ) : (
          <span style={{ color: 'var(--text-dim)' }}><span className="spinner" style={{ width: 9, height: 9, display: 'inline-block', marginRight: 6 }} />处理中…</span>
        )
      ) : (
        <div className="md-body" style={{ color: m.status === 'FAILED' ? 'var(--error)' : 'var(--text)', userSelect: 'text' }}>
          <ReactMarkdown remarkPlugins={[remarkGfm]}>{m.text}</ReactMarkdown>
        </div>
      )}
      <div style={{ fontSize: 10, color: 'var(--text-dim)', marginTop: 3 }}>
        {String(m.createdAt).substring(11, 16)}
        {m.status === 'PENDING' && elapsedLabel(m.createdAt) ? ` · ${elapsedLabel(m.createdAt)}` : ''}
      </div>
    </div>
  )
})

function ChatPanel({ taskId, showToast, wikiReady = true, taskStatus = '', chatNonce = 0, archived = false }) {
  const [msgs, setMsgs] = useState([])
  const [q, setQ] = useState('')
  const [sending, setSending] = useState(false)
  const [tick, setTick] = useState(0)   // 每次轮询 +1：只喂给 PENDING 行刷新"已运行"时长，终态气泡不受影响
  const bodyRef = useRef(null)
  const inputRef = useRef(null)
  // 是否粘在底部（用 ref 避免滚动时 setState 重渲染）；上滚看历史后轮询/新消息不得把用户拉回底部
  const stickRef = useRef(true)
  const STICK_THRESHOLD = 32
  // X1：多行 composer 自适应高度（1 行起，约 6 行封顶内部滚动；发送清空后自动收回单行）
  useEffect(() => { autoGrow(inputRef.current) }, [q])

  const load = () => fetch(`/api/ad-hoc-tasks/${taskId}/chat`)
    .then(r => r.ok ? r.json() : [])
    .then(rows => { setMsgs(prev => mergeMsgs(prev, rows)); setTick(t => t + 1) })
    .catch(() => {})
  const hasPending = !archived && msgs.some(m => m.status === 'PENDING')
  useEffect(() => {
    let stopped = false
    const poll = () => { if (!stopped) load() }
    poll()
    if (archived) return () => { stopped = true }   // 归档只读：加载一次历史即可，不轮询
    const t = setInterval(poll, hasPending ? 2500 : 8000)
    return () => { stopped = true; clearInterval(t) }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [taskId, hasPending, chatNonce, archived])
  function handleBodyScroll() {
    const el = bodyRef.current
    if (!el) return
    stickRef.current = el.scrollHeight - el.scrollTop - el.clientHeight <= STICK_THRESHOLD
  }
  useEffect(() => {
    if (!stickRef.current || !bodyRef.current) return
    bodyRef.current.scrollTop = bodyRef.current.scrollHeight
  }, [msgs.length, msgs[msgs.length - 1]?.text?.length, tick])

  async function send() {
    if (!q.trim() || sending) return
    setSending(true)
    const res = await fetch(`/api/ad-hoc-tasks/${taskId}/chat`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ question: q }),
    })
    const d = await res.json().catch(() => ({}))
    setSending(false)
    if (!res.ok) return showToast(d.error || '发送失败', 'error')
    stickRef.current = true
    if (bodyRef.current) bodyRef.current.scrollTop = bodyRef.current.scrollHeight
    setQ('')
    load()
  }

  const placeholder = (msgs.some(m => m.status === 'BLOCKED') || !wikiReady)
    ? `回一句就是答复（例：上限按 20 家）——agent 在同一会话继续…（${COMPOSER_HINT}）`
    : `吩咐临时小改，例如：某供应商把历史接口字段改了，帮我改一下…（${COMPOSER_HINT}）`

  return (
    <div className="card adhoc-chat-card" style={{ marginTop: 14 }}>
      <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
        <span style={{ fontSize: 14, fontWeight: 700 }}>💬 对话框</span>
        {!wikiReady && <span className="hook-badge" style={{ color: 'var(--warn)', background: 'rgba(245,158,11,.12)', borderColor: 'rgba(245,158,11,.4)' }}>Wiki 未就绪 · 仍可对话</span>}
        <span style={{ fontSize: 11, color: 'var(--text-dim)' }}>
          {wikiReady
            ? '直接吩咐临时小改——每轮自动带上本任务 Wiki 入口；与飞书私聊同一会话上下文，实例空闲立即回答，正忙时排队、忙完即答（是否排队以下方实时进度为准）'
            : `现在就能说，不用等流水线——流水线仍在「${TASK_STATUS_LABEL[taskStatus] || taskStatus || '推进中'}」，本轮不带 Wiki 入口，需要引用文档请直接给路径。与飞书私聊同一会话上下文，实例空闲立即回答，正忙时排队、忙完即答。`}
        </span>
      </div>
      <div ref={bodyRef} data-chat-body className="adhoc-chat-body" onScroll={handleBodyScroll}>
        {msgs.length === 0 && <div style={{ fontSize: 12, color: 'var(--text-dim)', padding: '12px 0', textAlign: 'center' }}>（还没有对话 — 例如："某供应商把历史某个接口的字段改了，帮我改一下"）</div>}
        {msgs.map(m => <MessageBubble key={m.id} m={m} tick={m.status === 'PENDING' ? tick : 0} />)}
      </div>
      {archived ? (
        <div data-chat-archived style={{ marginTop: 10, padding: '8px 12px', border: '1px solid var(--line)', borderRadius: 8, fontSize: 12.5, color: 'var(--text-dim)', background: 'var(--surface-2)' }}>
          已归档，对话只读；请通过「读取存档」选择实例恢复后继续
        </div>
      ) : (
        <div style={{ display: 'flex', gap: 8, marginTop: 10, alignItems: 'flex-end' }}>
          <textarea ref={inputRef} rows={1} className="form-input" data-chat-input
            style={{ flex: 1, resize: 'none', overflowY: 'auto', fontFamily: 'inherit' }}
            placeholder={placeholder}
            value={q} onChange={e => setQ(e.target.value)} onKeyDown={e => handleComposerKey(e, send, { multiline: true })} />
          <button className="btn btn-primary" style={{ flexShrink: 0 }} disabled={!q.trim() || sending} onClick={send}>
            {sending ? '发送中…' : '📤 发送'}
          </button>
        </div>
      )}
    </div>
  )
}
