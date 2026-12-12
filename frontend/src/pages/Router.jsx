import { useState, useEffect, useRef } from 'react'
import { Surface, useConfirm } from '../components/ui/FloatingUI'
import Icon from '../components/ui/Icon'
import Toast from '../components/ui/Toast'
import { handleComposerKey, COMPOSER_HINT, autoGrow } from '../utils/composerKeys'
import RouterTopology, { targetId, targetIds } from './RouterTopology'

/**
 * Router（12-09-router）：公共 AI 入口机器人配置页。
 * 语义（12-11 B方案；12-12 收敛）：群代答 = 用户身份轮询【群白名单】——列出的群里仅 @yixi 代答
 *  （@所有人 一律不回，白名单外不回；机器人不需要在任何群里）；私聊仍需 /ai 前缀触发；
 * 别人私聊 yixi 且以 "/ai" 开头 → 代答。回复一律以 yixi 账号发送，结尾缀"（ai自动回复）"。
 *
 * 未保存草稿保护（12-09 用户反馈"填了内容切页面再回来全没了"）：
 * ①编辑即写 sessionStorage 草稿——路由切换/刷新/误关标签页回来都在；
 * ②15s 轮询只刷新运行状态卡，**绝不覆盖**未保存的输入（脏标记）。
 */
const SANDBOX = [
  { value: 0, label: 'L0 · 全权限（默认）' },
  { value: 1, label: 'L1 · 宽松（白名单放行，其余自动拒绝）' },
  { value: 2, label: 'L2 · 严格（工作目录圈禁）' },
]
const DRAFT_KEY = 'router:draft'
const DRAFT_FIELDS = ['feishuAppId', 'routerOwnerOpenId', 'routerAllChatIds', 'routerTargets', 'workingDir', 'claudeModel', 'sandboxLevel', 'enabled']

function readDraft() {
  try { return JSON.parse(sessionStorage.getItem(DRAFT_KEY) || 'null') } catch { return null }
}

export default function Router() {
  const [panel, setPanel] = useState(null)
  const [saved, setSaved] = useState(null)
  const confirm = useConfirm()
  const [form, setForm] = useState(null)
  const [targetOptions, setTargetOptions] = useState([])
  const [poll, setPoll] = useState({})
  const [dirty, setDirty] = useState(false)
  const dirtyRef = useRef(false)
  const [toast, setToast] = useState(null)
  const [saving, setSaving] = useState(false)
  const [testing, setTesting] = useState(false)
  const [qa, setQa] = useState([])
  const [simQ, setSimQ] = useState('')
  const [simming, setSimming] = useState(false)
  const [simAnswer, setSimAnswer] = useState('')

  function say(msg, type = 'success') { setToast({ msg, type }) }
  useEffect(() => {
    if (!toast) return
    const timer = setTimeout(() => setToast(null), 3200)
    return () => clearTimeout(timer)
  }, [toast])

  async function load() {
    let d
    try {
      const response = await fetch('/api/router')
      if (!response.ok) throw new Error()
      d = await response.json()
    } catch { say('读取配置失败', 'error'); return }
    setSaved(d)
    setTargetOptions(Array.isArray(d.targetOptions) ? d.targetOptions : [])
    setPoll(d.dmPoll || {})   // 运行状态永远刷新（独立于表单，不受脏标记影响）
    if (dirtyRef.current) return   // 有未保存编辑：只动状态卡，不碰输入框
    restoreForm(d, readDraft())
  }

  function restoreForm(d, draft) {
    setForm({
      exists: !!d.exists,
      feishuAppId: draft?.feishuAppId ?? d.feishuAppId ?? '',
      feishuAppSecret: '',
      secretHint: d.feishuAppSecret || '',
      routerOwnerOpenId: draft?.routerOwnerOpenId ?? d.routerOwnerOpenId ?? '',
      routerAllChatIds: (draft && draft.routerAllChatIds != null ? draft.routerAllChatIds : d.routerAllChatIds) || '',
      routerTargets: (draft?.routerTargets ?? d.routerTargets) || '',
      workingDir: draft?.workingDir ?? d.workingDir ?? '',
      claudeModel: draft?.claudeModel ?? d.claudeModel ?? '',
      sandboxLevel: draft && draft.sandboxLevel != null ? Number(draft.sandboxLevel) : (d.sandboxLevel ?? 0),
      enabled: draft && draft.enabled != null ? !!draft.enabled : d.enabled !== false,
      hasDraft: !!draft,
    })
    setDirty(!!draft)
    dirtyRef.current = !!draft
  }

  useEffect(() => {
    if (panel !== 'history') return
    let closed = false
    async function refresh() {
      try {
        const response = await fetch('/api/router/qa')
        if (!response.ok) throw new Error()
        const data = await response.json()
        if (!closed && Array.isArray(data)) setQa(data)
      } catch { if (!closed) say('读取问答记录失败', 'error') }
    }
    refresh()
    const timer = setInterval(refresh, 15000)
    return () => { closed = true; clearInterval(timer) }
  }, [panel])

  async function clearQa() {
    if (!await confirm({ title: '清空问答记录？', body: '全部问答记录将永久删除，无法恢复。', confirmLabel: '清空' })) return
    try {
      const response = await fetch('/api/router/qa', { method: 'DELETE' })
      if (!response.ok) throw new Error()
      setQa([]); say('已清空问答记录')
    } catch { say('清空失败，请重试', 'error') }
  }

  useEffect(() => { load(); const t = setInterval(load, 15000); return () => clearInterval(t) }, [])

  /** 唯一输入入口：写 state + 落草稿 + 置脏 */
  function upd(patch) {
    if (saving) return
    setForm(f => {
      const next = { ...f, ...patch }
      const draft = {}
      for (const k of DRAFT_FIELDS) if (next[k] !== undefined) draft[k] = next[k]
      try { sessionStorage.setItem(DRAFT_KEY, JSON.stringify(draft)) } catch { /* 配额/隐私模式：尽力而为 */ }
      return next
    })
    if (!dirtyRef.current) { dirtyRef.current = true; setDirty(true) }
  }

  function toggleTarget(id) {
    const lines = form.routerTargets.split(/\r?\n/)
    const next = targetIds(form.routerTargets).has(id)
      ? lines.filter(line => targetId(line) !== id) : [...lines, id]
    upd({ routerTargets: next.join('\n').trim() })
  }

  function selectTarget(id) {
    if (!targetIds(form.routerTargets).has(id)) toggleTarget(id)
    setPanel('config')
  }

  function addEnabledTargets() {
    const existing = form.routerTargets.trim()
    const ids = targetIds(existing)
    const newIds = targetOptions.filter(option => option.enabled && !ids.has(option.id)).map(option => option.id)
    upd({ routerTargets: [existing, ...newIds].filter(Boolean).join('\n') })
  }

  function discardDraft() {
    sessionStorage.removeItem(DRAFT_KEY)
    restoreForm(saved, null)
  }

  async function save() {
    if (saving) return
    setSaving(true)
    try {
      const body = {
        feishuAppId: form.feishuAppId.trim(),
        feishuAppSecret: form.feishuAppSecret.trim(),
        routerOwnerOpenId: form.routerOwnerOpenId.trim(),
        routerAllChatIds: form.routerAllChatIds.trim(),
        routerTargets: form.routerTargets.trim(),
        workingDir: form.workingDir.trim(),
        claudeModel: form.claudeModel.trim(),
        sandboxLevel: Number(form.sandboxLevel),
        enabled: form.enabled,
      }
      const res = await fetch('/api/router', { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
      const d = await res.json().catch(() => ({}))
      if (!res.ok) throw new Error(d.error || '保存失败')
      sessionStorage.removeItem(DRAFT_KEY)   // 保存成功=草稿作废
      dirtyRef.current = false
      setDirty(false)
      setPanel(null)
      const updated = { ...saved, ...body, exists: true, feishuAppSecret: saved.feishuAppSecret }
      setSaved(updated)
      restoreForm(updated, null)
      say('已保存 Router 配置')
      await load()
    } catch (e) { say('⛔ ' + e.message, 'error') } finally { setSaving(false) }
  }

  async function simulateAsk() {
    const q = simQ.trim()
    if (!form.exists || !q || simming) return
    setSimAnswer('')
    setSimming(true)
    try {
      const d = await (await fetch('/api/router/simulate', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ text: q }) })).json()
      if (d.ok) { setSimAnswer(d.answer || ''); say('✅ 模拟完成——去你的飞书私聊看带🧪的答案') }
      else say('⛔ ' + (d.brief || '模拟失败'))
    } catch (e) { say('⛔ ' + e.message) } finally { setSimming(false) }
  }

  async function testMsg() {
    if (testing) return
    setTesting(true)
    try {
      const d = await (await fetch('/api/router/test-message', { method: 'POST' })).json()
      say(d.ok ? '✅ 已以你的账号给你发了测试消息（去飞书看）' : '⛔ ' + (d.brief || '发送失败'))
    } catch (e) { say('⛔ ' + e.message) } finally { setTesting(false) }
  }

  if (!form) return <div className="card">{toast?.msg || '加载中…'}</div>
  const selected = targetIds(form.routerTargets)
  const configuring = panel === 'config'
  const title = { config: 'Router 配置', test: '转发测试', history: '问答记录' }[panel]

  function close() {
    if (saving) return
    if (configuring && dirty) discardDraft()
    setPanel(null)
  }

  return (
    <div>
      <div className="router-bar">
        <h1 className="page-title">Router</h1>
        <div className="router-actions">
          {dirty && !configuring && <span>配置有未保存的修改</span>}
          <button className="btn" data-router-history onClick={() => setPanel('history')}><Icon name="adhoc" size={16} />问答记录</button>
          <button className="btn" data-router-test onClick={() => setPanel('test')}><Icon name="e2e" size={16} />转发测试</button>
          <button className="btn btn-primary" data-router-config onClick={() => setPanel('config')}><Icon name="router" size={16} />配置</button>
        </div>
      </div>
      <RouterTopology saved={saved} options={targetOptions} onSelect={selectTarget} onConfigure={() => setPanel('config')} />
      {panel && (
        <Surface kind="drawer" label={title} onClose={close} form={configuring} dirty={configuring && dirty}>
          <div className="modal-box router-drawer">
            <div className="modal-title">
              {title}
              {configuring && dirty && <span data-router-dirty className="hook-badge">未保存的修改</span>}
            </div>
            <div className="modal-body">
              {configuring && <>
                {!form.exists && (
                  <div className="card" style={{ padding: '12px 16px', marginBottom: 16, borderLeft: '3px solid #3b82f6', fontSize: 13 }}>
                    👋 还没保存过配置。先去 <a href="https://open.feishu.cn/app" target="_blank" rel="noreferrer">飞书开发者后台</a> 建一个机器人应用
                    （开启「消息与群组」权限 + 事件订阅 im.message.receive_v1），把 App ID / App Secret 填到下面点保存。
                  </div>
                )}
                <div className="card" style={{ padding: '18px 22px' }}>
                  <Field label="转发目标"
                    hint="每行填一个实例 ID。Router 会读取实例名称并识别常见的供应商名称。需要补充别名时可填「实例 ID: 别名1, 别名2」。只有加入的实例才接收转发。">
                    <textarea className="form-input" rows={3} data-router-targets value={form.routerTargets}
                      aria-label="转发目标" onChange={e => upd({ routerTargets: e.target.value })}
                      placeholder="7: 采购助手, 供应商助手" />
                    {targetOptions.some(option => option.enabled) && (
                      <button type="button" className="btn" onClick={addEnabledTargets} style={{ marginTop: 6 }}>
                        将已启用的实例加入配置
                      </button>
                    )}
                    <div className="router-choices">
                      {targetOptions.map(({ id, name, enabled }) => (
                        <label key={id}>
                          <input type="checkbox" checked={selected.has(id)} onChange={() => toggleTarget(id)} />
                          <span>{id} · {name}{enabled ? '' : '（已停用）'}</span>
                        </label>
                      ))}
                    </div>
                  </Field>
                  <Field label="机器人 App ID *" hint="新建机器人应用的 cli_ 开头 ID">
                    <input className="form-input" data-router-appid value={form.feishuAppId}
                      onChange={e => upd({ feishuAppId: e.target.value })} placeholder="cli_aaxxxxxxxxxxxx" />
                  </Field>
                  {/* App Secret 刻意不写草稿（凭证不进 sessionStorage），刷新需重填 */}
                  <Field label="机器人 App Secret" hint={form.exists ? '留空=保持已存的 **** 不变；要换密钥才填' : '新建必填'}>
                    <input className="form-input" type="password" data-router-secret value={form.feishuAppSecret}
                      onChange={e => upd({ feishuAppSecret: e.target.value })} placeholder={form.secretHint ? `（已存 ${form.secretHint}）` : '应用凭证页复制'} />
                  </Field>
                  <Field label="yixi 的 open_id（机器人应用域）*"
                    hint={'ou_ 开头——群里 @ 你时按它判定。注意：私聊轮询与自测走 lark-cli 身份（另一个应用域，open_id 不同），系统自动发现无需填写'
                      + (poll.authOpenId ? `；当前 lark-cli 域检测到你＝${poll.authOpenId}` : '（首次轮询后显示）')
                      + '。拿不准机器人域的值？直接私聊一句任意消息给机器人，Router 页状态卡/后端日志里的 openId 即是'}>
                    <input className="form-input" data-router-owner value={form.routerOwnerOpenId}
                      onChange={e => upd({ routerOwnerOpenId: e.target.value })} placeholder="ou_xxxxxxxxxxxxxxxxxxxxxxxx" />
                  </Field>
                  <Field label="Claude 工作目录" hint="代答时用哪个执行环境（留空=纯对话不执行工具）">
                    <input className="form-input" data-router-dir value={form.workingDir}
                      onChange={e => upd({ workingDir: e.target.value })} placeholder="D:\\dida\\xxx" />
                  </Field>
                  <Field label="模型" hint="留空跟随网关默认">
                    <input className="form-input" data-router-model value={form.claudeModel}
                      onChange={e => upd({ claudeModel: e.target.value })} placeholder="qwen3.8-flash-anthropic" />
                  </Field>
                  <Field label="沙箱档位">
                    <select className="form-input" value={form.sandboxLevel}
                      onChange={e => upd({ sandboxLevel: e.target.value })}>
                      {SANDBOX.map(s => <option key={s.value} value={s.value}>{s.label}</option>)}
                    </select>
                  </Field>
                  <Field label="群聊白名单（群 chat_id，逗号分隔）"
                    hint="只轮询这里列出的群：群里 @yixi（不用带 /ai）会以你的账号代答；@所有人 不回；白名单外的群完全不回。无需把机器人拉进群">
                    <textarea className="form-input" rows={2} data-router-allchats value={form.routerAllChatIds}
                      onChange={e => upd({ routerAllChatIds: e.target.value })}
                      placeholder="oc_xxxxxxxx, oc_yyyyyyyy" style={{ fontFamily: 'var(--font-mono)', fontSize: 12 }} />
                  </Field>
                  <label style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 13, margin: '14px 0' }}>
                    <input type="checkbox" checked={form.enabled} onChange={e => upd({ enabled: e.target.checked })} />
                    启用 Router（停用后飞书事件与私聊轮询立即停止代答）
                  </label>
                  <div className="router-actions router-save">
                    <button className="btn btn-primary" data-router-save onClick={save} disabled={saving || !form.feishuAppId.trim() || !form.routerOwnerOpenId.trim()}>
                      {saving ? '保存中…' : form.exists ? '保存并生效' : '创建并生效'}
                    </button>
                    {dirty && <button className="btn" data-router-discard disabled={saving} onClick={discardDraft}>丢弃草稿</button>}
                  </div>
                </div>
                {form.exists && (
                  <div className="card" style={{ padding: '12px 16px', marginTop: 16, fontSize: 12.5 }}>
                    <div style={{ fontWeight: 700, marginBottom: 6 }}>私聊轮询状态（以你的账号扫 /ai 提问）</div>
                    <div style={{ display: 'flex', gap: 16, flexWrap: 'wrap', color: 'var(--text-dim)' }}>
                      <span>轮询：<b style={{ color: poll.running ? '#16a34a' : '#dc2626' }}>{poll.running ? '进行中' : '未运行'}</b></span>
                      <span>已代答：<b>{poll.processedTotal || 0}</b> 条</span>
                      {poll.lastPollAt && <span>上次扫描：{String(poll.lastPollAt).slice(0, 19).replace('T', ' ')}</span>}
                    </div>
                    {poll.lastError && (
                      <div style={{ marginTop: 8, color: '#b45309' }}>⚠ {poll.lastError}
                        <div style={{ marginTop: 4, color: 'var(--text-dim)' }}>若为登录失效，服务器执行 <code>lark-cli auth login</code> 后自动恢复。</div>
                      </div>
                    )}
                  </div>
                )}

              </>}
              {panel === 'test' && <>
                <ProtocolCheck options={targetOptions} />
                {!form.exists && <p>模拟飞书提问前，请先保存 Router 配置。</p>}
                {form.exists && <button className="btn" onClick={testMsg} disabled={testing}>📨 自测私聊链路</button>}
                <div className="card" style={{ padding: '14px 20px', marginTop: 14 }}>
                  <div style={{ fontSize: 13, fontWeight: 700, marginBottom: 4 }}>模拟飞书提问</div>
                  <div style={{ fontSize: 12, color: 'var(--text-dim)', marginBottom: 10 }}>
                    使用已保存的配置实际调用模型，并以你的账号向自己发送飞书私聊消息。可在问题前加 [实例名称] 指定转发目标。
                  </div>
                  <div style={{ display: 'flex', gap: 8 }}>
                    <textarea className="form-input" rows={2} data-router-simq style={{ flex: 1, minWidth: 0 }}
                      placeholder={'模拟提问，如：查一下 Yoyo 的进展\n' + COMPOSER_HINT} onInput={e => autoGrow(e.currentTarget)}
                      value={simQ} onChange={e => setSimQ(e.target.value)} onKeyDown={e => handleComposerKey(e, simulateAsk, { multiline: true })} />
                    <button className="btn btn-primary" data-router-sim onClick={simulateAsk} disabled={!form.exists || simming || !simQ.trim()}>
                      {simming ? '代答运行中…' : '模拟'}
                    </button>
                  </div>
                  {simAnswer && <pre data-router-simout style={{ marginTop: 10, fontSize: 12, whiteSpace: 'pre-wrap', wordBreak: 'break-all', background: 'rgba(0,0,0,.04)', padding: 10, borderRadius: 8 }}>{simAnswer}</pre>}
                </div>

              </>}
              {panel === 'history' && (
                <div className="card" style={{ padding: '12px 16px', marginTop: 14 }}>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 10, marginBottom: 8 }}>
                    <span style={{ fontSize: 13, fontWeight: 700 }}>最近记录（{qa.length} 条{qa.length >= 200 ? '，最多显示200' : ''}）</span>
                    <span style={{ flex: 1 }} />
                    {qa.length > 0 && <button className="btn" style={{ fontSize: 11, padding: '2px 10px' }} data-qa-clear onClick={clearQa}>清空</button>}
                  </div>
                  {qa.length === 0 && <div style={{ fontSize: 12, color: 'var(--text-dim)', padding: '8px 0' }}>还没有问答。别人私聊你发 /ai…、群里 @你，或运行转发测试，都会记在这里。</div>}
                  <div data-qa-list>
                    {qa.map(r => (
                      <div key={r.id} data-qa-row style={{ borderBottom: '1px solid var(--border, #eee)', padding: '8px 2px', fontSize: 12.5 }}>
                        <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap', color: 'var(--text-dim)', fontSize: 11.5 }}>
                          <span>{String(r.createdAt || '').slice(5, 16).replace('T', ' ')}</span>
                          <span className="hook-badge dim">{{ dm: '💬 私聊', group: '👥 群聊', simulation: '🧪 模拟' }[r.channel] || r.channel}</span>
                          <span>来自 <code>{r.sender}</code></span>
                          <span>→ {r.targetName}{!r.answered && ' · ⚠未实质回答'}</span>
                          {r.sendError && <span data-qa-senderr style={{ color: '#dc2626' }}>✉ 送达失败：{r.sendError.slice(0, 80)}</span>}
                        </div>
                        <div style={{ marginTop: 4 }}><b>问：</b>{(r.question || '').slice(0, 400)}</div>
                        <div style={{ marginTop: 2, whiteSpace: 'pre-wrap', wordBreak: 'break-all' }}><b>答：</b>{(r.answer || '').slice(0, 600)}{(r.answer || '').length > 600 ? '…' : ''}</div>
                      </div>
                    ))}
                  </div>
                </div>
              )}
            </div>
          </div>
        </Surface>
      )}
      <Toast toast={toast} onDismiss={() => setToast(null)} />
    </div>
  )
}

function Field({ label, hint, children }) {
  return (
    <div className="form-group" style={{ marginBottom: 14 }}>
      <label className="form-label" style={{ display: 'block', marginBottom: 5 }}>{label}</label>
      {children}
      {hint && <div style={{ fontSize: 11.5, color: 'var(--text-dim)', marginTop: 4 }}>{hint}</div>}
    </div>
  )
}

function ProtocolCheck({ options }) {
  const [selection, setSelection] = useState(null)
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState(null)
  const targetId = selection ?? options[0]?.id

  async function check() {
    setBusy(true)
    setResult(null)
    try {
      const response = await fetch('/api/router/a2a-check', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ targetId }),
      })
      const data = await response.json()
      const ok = response.ok && data.ok === true
      setResult({ ok, brief: data.brief || data.error || (ok ? '协议自检通过' : '协议自检失败') })
    } catch {
      setResult({ ok: false, brief: '协议自检失败，请检查服务后重试。' })
    } finally { setBusy(false) }
  }

  return (
    <div className="card" style={{ padding: 18, marginBottom: 18 }}>
      <Field label="A2A 协议自检" hint="仅检查本地通信，不调用模型，不发送飞书消息，停用实例也可测试。">
        <select className="form-input" data-router-check-id aria-label="自检实例" disabled={busy}
          value={targetId ?? ''} onChange={e => { setSelection(Number(e.target.value)); setResult(null) }}>
          {!options.length && <option value="">暂无可选实例</option>}
          {options.map(option => <option key={option.id} value={option.id}>{option.id} · {option.name}</option>)}
        </select>
      </Field>
      <button className="btn btn-primary" data-router-check disabled={busy || !targetId} onClick={check}>
        {busy ? '自检中…' : '开始自检'}
      </button>
      {result && <p data-router-check-result role="status" style={{ color: result.ok ? 'var(--ok)' : 'var(--danger)' }}>{result.brief}</p>}
    </div>
  )
}
