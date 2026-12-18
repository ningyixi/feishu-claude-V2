import Toast from '../components/ui/Toast'
import { Surface, useConfirm, useQueryParam } from '../components/ui/FloatingUI'
import { useState, useEffect } from 'react'
import AgentGlyph from '../components/ui/AgentGlyph'
import Icon from '../components/ui/Icon'
import './Instances.css'
import ChatHistory from './ChatHistory'

const EMPTY = { name: '', feishuAppId: '', feishuAppSecret: '', authorizedOpenId: '', workingDir: '', claudeModel: '', enabled: true, sandboxLevel: 0, wikiCodes: [] }

// 沙箱档位（与后端 SandboxPolicy 对齐；旗标组合经真实 CLI 实测验证）
const SANDBOX_LEVELS = [
  {
    value: 0, label: '全权限（默认）',
    desc: 'bypassPermissions：所有工具直接放行（现状行为）。适合 admin 自己日常使用的信任实例。',
  },
  {
    value: 1, label: '宽松策略沙箱',
    desc: '白名单命令（git/mvn/npm/node/java/curl/python 及常用文件命令）放行，工作目录内文件编辑自动通过，白名单外一律自动拒绝（不卡死、留拒绝记录）。防误操作越权，不防白名单内工具的任意代码执行。',
  },
  {
    value: 2, label: '严格策略沙箱（员工工作机推荐）',
    desc: '在宽松档之上启用 CLI --restricted：文件工具被结构性圈禁在工作目录内（跨目录读写直接拒绝）、忽略仓库自带 .claude 配置（防供应链自我提权）、摘除 WebFetch/WebSearch 网络工具。数字员工绑定实例时自动开启此档，解绑自动恢复全权限。',
  },
]

const FIELDS = [
  { key: 'name', label: '实例名称', placeholder: '如：SupplierV2 机器人' },
  { key: 'feishuAppId', label: '飞书 APP ID', placeholder: 'cli_xxxxx' },
  { key: 'feishuAppSecret', label: '飞书 APP Secret', placeholder: '应用密钥', password: true },
  { key: 'authorizedOpenId', label: '授权用户 Open ID', placeholder: 'ou_xxxxx' },
  { key: 'workingDir', label: '工作目录', placeholder: 'D:\\projects\\xxx（shell 与 Claude 命令共用同一目录）' },
]

const MODELS = [
  { value: '', label: '默认模型（跟随网关配置）', desc: '' },
  {
    value: 'qwen3.8-max-anthropic[1m]',
    label: 'Qwen3.8 Max（旗舰 · 多模态 · 推荐）',
    desc: '千问旗舰多模态模型，综合能力对标 Claude Opus 4.8、Claude Sonnet 5 和 Gemini 3.7 Flash，适合复杂推理、编程、视觉理解及长程 Agent 任务。支持图片/表情包理解。',
  },
  {
    value: 'glm-5.3-anthropic[1m]',
    label: 'GLM 5.3（编程旗舰 · 不支持图片）',
    desc: 'GLM 文本编程旗舰，编程和 Agent 能力对标 Qwen3.8-Max、Kimi K3 和 Claude Opus 4.8，适合复杂软件工程与深度推理。暂不支持多模态（发图片/表情包将无法理解）。',
  },
  {
    value: 'glm-5.3-flash-anthropic[1m]',
    label: 'GLM 5.3 Flash（多模态 · 高性价比）',
    desc: 'GLM 原生多模态高性价比模型，能力对标 Gemini 3.7 Flash 和 DeepSeek V4 Pro，部分任务接近 Claude Opus 4.8，响应快、成本低。支持图片识别（实测色彩判断偶有波动，重要图片任务建议用 Qwen3.8 Max）。',
  },
  {
    value: 'qwen3.8-flash-anthropic[1m]',
    label: 'Qwen3.8 Flash（轻量快速 · 多模态）',
    desc: '轻量快速模型，响应快、成本低，适合简单任务。实测支持图片/表情包识别。',
  },
  {
    value: 'deepseek-v4.1-flash[1m]',
    label: 'DeepSeek V4.1 Flash（轻量快速 · 1M 上下文）',
    desc: 'DeepSeek V4.1 Flash 轻量快速模型，支持 1M 长上下文，响应快、成本低。',
  },
]

const STATUS_COLORS = {
  THINKING: '#3b82f6',     // 蓝 · 思考中
  WORKING: '#f59e0b',      // 橙 · 工具执行
  GENERATING: '#8b5cf6',   // 紫 · 奋笔疾书
  DONE: '#16a34a',         // 绿 · 任务完成
  IDLE: '#16a34a',         // 绿 · 空闲
  FISHING: '#f59e0b',      // 橙 · 摸鱼
  SLEEPING: '#6b7280',     // 灰 · 睡大觉
  CRASHED: '#dc2626',      // 红 · 进程挂了
  DISCONNECTED: '#dc2626', // 红 · 未连接
  DISABLED: '#6b7280',     // 灰 · 停用
}

function StatusBadge({ st, enabled }) {
  const status = enabled ? st : null
  return (
    <span className={'status-badge' + (status?.busy ? ' busy' : '')}
      data-tooltip={status?.detail || (enabled ? '已启用，等待读取运行状态' : '实例已停用')} tabIndex={0}>
      <span className="status-dot" style={{ backgroundColor: STATUS_COLORS[status?.code] || 'var(--ink-3)' }} />
      {status?.label || (enabled ? '已启用' : '已停用')}
    </span>
  )
}

export default function Instances() {
  const confirmAction = useConfirm()
  const [filter, setFilter] = useState('all')
  const [query, setQuery] = useState('')
  const [expanded, setExpanded] = useState(null)
  const [loading, setLoading] = useState(true)
  const [loadError, setLoadError] = useState(false)
  const [list, setList] = useState([])
  const [editing, setEditing] = useState(null)
  const [form, setForm] = useState({ ...EMPTY })
  const [tests, setTests] = useState({})
  const [toast, setToast] = useState(null)
  const [chatId, setChatId] = useQueryParam('instance')
  const chatInstance = list.find(instance => String(instance.id) === chatId)
  const setChatInstance = instance => setChatId(instance?.id || null)
  const [showForm, setShowForm] = useState(false)
  const [statuses, setStatuses] = useState({})
  const [catalogs, setCatalogs] = useState([])   // 12-08-llm-wiki：可绑定的 LLM Wiki 清单
  const [wikiOpen, setWikiOpen] = useState(false)
  // 实例独占绑定：instId(String) → 占用它的数字员工标签
  const [occupied, setOccupied] = useState({})

  useEffect(() => { load() }, [])

  // 实时状态轮询（4 秒一次）
  useEffect(() => {
    let alive = true
    async function poll() {
      try {
        const res = await fetch('/api/instances/status')
        if (!alive) return
        const arr = await res.json()
        setStatuses(Object.fromEntries(arr.map(s => [s.instanceId, s])))
      } catch (e) { /* 静默，下一轮重试 */ }
    }
    poll()
    const timer = setInterval(poll, 4000)
    return () => { alive = false; clearInterval(timer) }
  }, [])

  async function load() {
    setLoading(true)
    try {
      const res = await fetch('/api/instances')
      if (!res.ok) throw new Error('HTTP ' + res.status)
      setLoadError(false)
      const rows = await res.json()
      if (!Array.isArray(rows)) throw new Error('实例列表格式错误')
      setList(rows)
    } catch (e) { setLoadError(true); showToast('加载失败: ' + e.message, 'error') }
    finally { setLoading(false) }
    // 12-08-llm-wiki：知识库清单（编辑面板的多选数据源）
    try { const rows = await (await fetch('/api/kb-catalogs')).json(); if (Array.isArray(rows)) setCatalogs(rows) } catch { /* 静默：知识库接口异常不影响实例页 */ }
    try {
      const emps = await (await fetch('/api/employees')).json()
      const map = {}
      ;(emps || []).forEach(emp => (emp.instances || []).forEach(i => {
        map[String(i.id)] = emp.name
      }))
      setOccupied(map)
    } catch (e) { /* 静默 */ }
  }

  function showToast(msg, type) {
    setToast({ msg, type })
    setTimeout(() => setToast(null), 3000)
  }

  function startCreate() {
    setEditing(null)
    setForm({ ...EMPTY })
    setWikiOpen(false)
    setShowForm(true)
  }

  function startEdit(inst) {
    setEditing(inst.id)
    // 单一工作目录：读取时取有效值（claude 优先、shell 兜底），保存时写回两列保持恒等
    setForm({ ...inst, workingDir: inst.claudeWorkingDir || inst.shellWorkingDir || '' })
    setWikiOpen(false)
    setShowForm(true)
  }

  function cancelEdit() {
    setEditing(null)
    setForm({ ...EMPTY })
    setShowForm(false)
  }

  async function handleSave() {
    try {
      const isEdit = editing !== null
      // 合并后的单一工作目录 → 同时写入 claudeWorkingDir/shellWorkingDir 两列（后端所有读取点自然一致）
      const { workingDir, ...rest } = form
      const body = { ...rest, claudeWorkingDir: workingDir || '', shellWorkingDir: workingDir || '' }
      const res = await fetch(isEdit ? `/api/instances/${editing}` : '/api/instances', {
        method: isEdit ? 'PUT' : 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
      })
      if (!res.ok) throw new Error('保存失败')
      showToast(isEdit ? '实例已更新' : '实例已创建', 'success')
      cancelEdit()
      load()
    } catch (e) { showToast(e.message, 'error') }
  }

  async function handleDelete(id) {
    if (!await confirmAction({ kind: occupied[String(id)] || statuses[id]?.busy ? 'dialog' : 'popconfirm', title: '删除实例？', body: '确定删除此实例？删除后无法恢复，依赖此实例的工作可能受影响。', confirmLabel: '删除实例' })) return
    try {
      const response = await fetch(`/api/instances/${id}`, { method: 'DELETE' }); if (!response.ok) throw new Error('删除失败')
      showToast('已删除', 'success')
      load()
    } catch (e) { showToast('删除失败', 'error') }
  }

  async function runTest(id, type) {
    setTests(prev => ({ ...prev, [`${id}-${type}`]: { status: 'loading' } }))
    try {
      const res = await fetch(`/api/instances/${id}/test-${type}`, { method: 'POST' })
      const data = await res.json()
      setTests(prev => ({ ...prev, [`${id}-${type}`]: { status: data.success ? 'success' : 'error', message: data.message, detail: data.detail } }))
    } catch (e) {
      setTests(prev => ({ ...prev, [`${id}-${type}`]: { status: 'error', message: '请求失败: ' + e.message } }))
    }
  }

  // 如果选中了对话实例，显示对话历史
  if (chatInstance) {
    return (
      <ChatHistory
        instanceId={chatInstance.id}
        instanceName={chatInstance.name}
        onBack={() => setChatInstance(null)}
      />
    )
  }

  const enabledCount = list.filter(inst => inst.enabled).length
  const terms = query.toLowerCase().trim().split(/\s+/).filter(Boolean)
  const visible = list.filter(inst => {
    if (filter !== 'all' && !!inst.enabled !== (filter === 'enabled')) return false
    const haystack = [inst.name, inst.id, inst.feishuAppId, inst.claudeWorkingDir, inst.shellWorkingDir,
      inst.claudeModel, occupied[inst.id], ...(inst.wikiCodes || [])].join(' ').toLowerCase()
    return terms.every(term => haystack.includes(term))
  })

  return (
    <div className="instance-page">
      <div className="instance-title">
        <h1 className="page-title">实例管理</h1>
        <button className="btn btn-primary" onClick={startCreate}><Icon name="plus" size={17}/>新增实例</button>
      </div>
      <div className="directory-toolbar">
        <div className="directory-segments" role="group" aria-label="实例状态">
          {[['all', '全部', list.length], ['enabled', '已启用', enabledCount], ['disabled', '已停用', list.length - enabledCount]]
            .map(([value, title, count]) => (
              <button key={value} aria-pressed={filter === value} onClick={() => setFilter(value)}>
                {title} <span>{count}</span>
              </button>
            ))}
        </div>
        <div className="directory-search">
          <Icon name="search" size={16}/>
          <input type="search" aria-label="搜索实例" placeholder="搜索实例、模型或目录" value={query}
            onChange={e => setQuery(e.target.value)} />
        </div>
      </div>
      {!visible.length && (
        <div role="status" className="instance-empty">
          {loading ? '正在加载实例…' : loadError ? '无法加载实例' : !list.length ? '还没有实例，点击「新增实例」开始配置。' : '没有符合条件的实例'}
          {loadError ? <button className="btn" onClick={load}>重新加载</button> : !!list.length &&
            <button className="btn" onClick={() => { setQuery(''); setFilter('all') }}>清除筛选</button>}
        </div>
      )}
      {visible.length > 0 && <div className="instance-list">
        <div className="instance-line instance-labels" aria-hidden="true">
          <span>实例名称</span><span>运行状态</span><span>模型</span><span>沙箱权限</span><span>操作</span>
        </div>
        {visible.map(savedInstance => {
          // Filter saved values only. The live preview must remain mounted during edits.
          const inst = editing === savedInstance.id ? { ...savedInstance, ...form, claudeWorkingDir: form.workingDir, shellWorkingDir: form.workingDir } : savedInstance
          const st = statuses[inst.id]
          const model = MODELS.find(m => m.value === inst.claudeModel)?.label.split('（')[0] || inst.claudeModel || '默认模型'
          const sandbox = SANDBOX_LEVELS.find(s => s.value === (inst.sandboxLevel ?? 0))
          const open = expanded === inst.id
          return (
            <article key={inst.id} className="inst-card">
              <div className="instance-line">
                <button className="instance-ident" aria-expanded={open} aria-controls={'instance-info-' + inst.id}
                  onClick={() => setExpanded(open ? null : inst.id)}>
                  <Icon name="chevron" size={14}/>
                  <AgentGlyph id={inst.id} name={inst.name}/>
                  <span>
                    <strong>{inst.name || '未命名实例'}</strong>
                    <small>#{inst.id}{occupied[inst.id] && ' · ' + occupied[inst.id]}
                      {!!inst.wikiCodes?.length && <span data-wiki-badge={inst.wikiCodes.length}> · {inst.wikiCodes.length} 个知识库</span>}
                    </small>
                  </span>
                </button>
                <StatusBadge st={st} enabled={inst.enabled}/>
                <span className="instance-model" data-tooltip={inst.claudeModel || '跟随网关默认模型'} tabIndex={0}>{model}</span>
                <span className="instance-policy" data-tooltip={sandbox?.desc} tabIndex={0}>{sandbox?.label.split('（')[0] || '未知'}</span>
                <div className="instance-actions">
                  <button className="instance-chat" onClick={() => setChatInstance(inst)}><Icon name="chat" size={16}/>对话</button>
                  <button aria-label="编辑实例" data-tooltip="编辑实例" onClick={() => startEdit(inst)}><Icon name="edit" size={17}/></button>
                  <button aria-label="删除实例" data-tooltip="删除实例" className="instance-remove" onClick={() => handleDelete(inst.id)}><Icon name="trash" size={17}/></button>
                </div>
              </div>
              <div id={'instance-info-' + inst.id} hidden={!open} className="instance-panel">
                <dl>
                  <dt>工作目录</dt><dd>{inst.claudeWorkingDir || inst.shellWorkingDir || '默认目录'}</dd>
                  <dt>模型</dt><dd>{inst.claudeModel || '跟随网关默认模型'}</dd>
                  <dt>沙箱权限</dt><dd>{sandbox?.label || '未知'}</dd>
                  <dt>Open ID</dt><dd>{inst.authorizedOpenId || '未配置'}</dd>
                  <dt>App ID</dt><dd>{inst.feishuAppId || '未配置'}</dd>
                  {occupied[inst.id] && <><dt>独占绑定</dt><dd>{occupied[inst.id]} · 重新分配前需在数字员工中解绑</dd></>}
                  {!!inst.wikiCodes?.length && <><dt>知识库</dt><dd>{inst.wikiCodes.map(c => catalogs.find(k => k.kbCode === c)?.title || c).join('、')}</dd></>}
                  {st?.detail && <><dt>状态详情</dt><dd>{st.detail}</dd></>}
                </dl>
                <div className="instance-checks">
                  {['feishu', 'claude'].map(type => {
                    const checking = tests[inst.id + '-' + type]?.status === 'loading'
                    const title = type === 'feishu' ? '测试飞书连接' : '测试 Claude'
                    return <button className="btn" key={type} onClick={() => runTest(inst.id, type)} disabled={checking}>{checking ? title + '中…' : title}</button>
                  })}
                </div>
                {['feishu', 'claude'].map(type => {
                  const result = tests[inst.id + '-' + type]
                  if (!result || result.status === 'loading') return null
                  return <div key={type} role="status" className={'test-result ' + result.status}>
                    {type === 'feishu' ? '飞书' : 'Claude'} {result.status === 'success' ? '连接成功' : '连接失败'} · {result.message}
                    {result.detail && ' · ' + result.detail}
                  </div>
                })}
              </div>
            </article>
          )
        })}
      </div>}

      {/* 新增/编辑实例弹窗 */}
      {showForm && (
        <Surface kind="drawer" onClose={cancelEdit} form>
          <div className="modal-box" style={{ maxWidth: 720, width: 'min(720px, 94vw)' }} onClick={e => e.stopPropagation()}>
            <div className="modal-title">{editing ? '编辑实例' : '新增实例'}</div>
            <div className="modal-body">
              {FIELDS.map(f => (
                <div className="form-group" key={f.key}>
                  <label className="form-label" htmlFor={f.key}>{f.label}</label>
                  <input
                    className="form-input"
                    id={f.key}
                    type={f.password ? 'password' : 'text'}
                    value={form[f.key] || ''}
                    placeholder={f.placeholder}
                    onChange={e => setForm(prev => ({ ...prev, [f.key]: e.target.value }))}
                  />
                </div>
              ))}
              {/* 模型选择 */}
              <div className="form-group">
                <label className="form-label" htmlFor="instance-model">Claude 模型</label>
                <select id="instance-model"
                  className="form-input"
                  value={form.claudeModel || ''}
                  onChange={e => setForm(prev => ({ ...prev, claudeModel: e.target.value }))}
                  style={{ cursor: 'pointer' }}
                >
                  {/* 兜底：实例存的旧模型已不在列表时仍可显示，避免静默变回默认 */}
                  {form.claudeModel && !MODELS.some(m => m.value === form.claudeModel) && (
                    <option value={form.claudeModel}>{form.claudeModel}（旧配置，网关可能已下线）</option>
                  )}
                  {MODELS.map(m => (
                    <option key={m.value} value={m.value}>{m.label}</option>
                  ))}
                </select>
                {(() => {
                  const cur = MODELS.find(m => m.value === (form.claudeModel || ''))
                  return (
                    <div style={{ fontSize: '12px', color: 'var(--text-dim)', marginTop: '6px', lineHeight: 1.6 }}>
                      {cur?.desc || '未识别的模型名，将原样传给 CLI 的 --model 参数。'}
                      <div style={{ marginTop: '4px', opacity: 0.75 }}>网关已下线 Claude 模型，请从上方列表选择。</div>
                    </div>
                  )
                })()}
              </div>

              {/* 沙箱档位 */}
              <div className="form-group">
                <label className="form-label" htmlFor="instance-sandbox">沙箱档位（L1 策略沙箱，基于 Claude CLI 原生权限系统）</label>
                <select id="instance-sandbox"
                  className="form-input"
                  value={form.sandboxLevel ?? 0}
                  onChange={e => setForm(prev => ({ ...prev, sandboxLevel: Number(e.target.value) }))}
                  style={{ cursor: 'pointer' }}
                >
                  {SANDBOX_LEVELS.map(s => (
                    <option key={s.value} value={s.value}>{s.label}</option>
                  ))}
                </select>
                <div style={{ fontSize: '12px', color: 'var(--text-dim)', marginTop: '6px', lineHeight: 1.6 }}>
                  {SANDBOX_LEVELS.find(s => s.value === (form.sandboxLevel ?? 0))?.desc}
                  <div style={{ marginTop: '4px', opacity: 0.75 }}>
                    档位变更在该实例下次会话使用时生效（重建终端进程）。沙箱限制失误/失控的爆炸半径，不防 prompt injection 本身；详见 docs/沙箱方案与威胁模型.md。
                  </div>
                </div>
              </div>

              {/* 12-08-llm-wiki：绑定 LLM Wiki（多选下拉）——绑定的知识库指针会注入该实例的对话 */}
              <div className="form-group">
                <label htmlFor="instance-wiki" className="form-label">绑定 LLM Wiki（多选，对话时自动注入知识指针）</label>
                <button type="button" className="btn" id="instance-wiki" data-wiki-bind aria-expanded={wikiOpen} style={{ width: '100%', textAlign: 'left' }}
                  onClick={() => setWikiOpen(o => !o)}>
                  {(form.wikiCodes || []).length === 0 ? '未绑定知识库' : `已绑定 ${(form.wikiCodes || []).length} 个：${(form.wikiCodes || []).map(c => catalogs.find(k => k.kbCode === c)?.title || c).join('、')}`}
                  <span style={{ float: 'right', color: 'var(--text-dim)' }}>{wikiOpen ? '▲' : '▼'}</span>
                </button>
                {wikiOpen && (
                  <div data-wiki-panel style={{ marginTop: 6, maxHeight: 220, overflow: 'auto', border: '1px solid var(--border, #e5e7eb)', borderRadius: 8, padding: '6px 10px' }}>
                    {catalogs.length === 0 && <div style={{ fontSize: 12, color: 'var(--text-dim)', padding: 6 }}>暂无知识库档案——先在「知识库列表」页确认已编译 Wiki</div>}
                    {catalogs.map(k => (
                      <label key={k.kbCode} style={{ display: 'flex', gap: 8, alignItems: 'center', fontSize: 12.5, padding: '4px 0', cursor: 'pointer' }}>
                        <input type="checkbox" data-wiki-option={k.kbCode} checked={(form.wikiCodes || []).includes(k.kbCode)}
                          onChange={() => setForm(prev => {
                            const cur = prev.wikiCodes || []
                            return { ...prev, wikiCodes: cur.includes(k.kbCode) ? cur.filter(x => x !== k.kbCode) : [...cur, k.kbCode] }
                          })} />
                        <span style={{ fontWeight: 600 }}>{k.title}</span>
                        <code style={{ fontSize: 11, color: 'var(--text-dim)' }}>{k.kbCode}</code>
                        {k.status !== 'READY' && <span className="hook-badge dim">{k.status}</span>}
                      </label>
                    ))}
                  </div>
                )}
                <div style={{ fontSize: 12, color: 'var(--text-dim)', marginTop: 6 }}>
                  与实例对话（含飞书私聊）时注入所选知识库的指针块，agent 按目录路径读取知识；与该实例自己任务的 Wiki 指针自动去重。
                </div>
              </div>

              <div className="form-group" style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
                <input id="instance-enabled" type="checkbox" checked={form.enabled} onChange={e => setForm(prev => ({ ...prev, enabled: e.target.checked }))} />
                <label className="form-label" htmlFor="instance-enabled" style={{ margin: 0 }}>启用此实例</label>
              </div>
            </div>
            <div style={{ display: 'flex', gap: 8, justifyContent: 'flex-end', marginTop: 16 }}>
              <button className="btn" onClick={cancelEdit}>取消</button>
              <button className="btn btn-primary" onClick={handleSave}>{editing ? '保存' : '创建'}</button>
            </div>
          </div>
        </Surface>
      )}

      <Toast toast={toast} onDismiss={() => setToast(null)} />
    </div>
  )
}
