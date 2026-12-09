import { useState, useEffect } from 'react'

/**
 * Router（12-09-router）：公共 AI 入口机器人配置页。
 * 语义：群里有人 @yixi → 代答；@所有人 → 仅白名单群代答（防大群轰炸）；
 * 别人私聊 yixi 且以 "/ai" 开头 → 代答。回复一律以 yixi 账号发送，结尾缀"（ai自动回复）"。
 */
const SANDBOX = [
  { value: 0, label: 'L0 · 全权限（默认）' },
  { value: 1, label: 'L1 · 宽松（白名单放行，其余自动拒绝）' },
  { value: 2, label: 'L2 · 严格（工作目录圈禁）' },
]

export default function Router() {
  const [form, setForm] = useState(null)
  const [toast, setToast] = useState(null)
  const [saving, setSaving] = useState(false)
  const [testing, setTesting] = useState(false)

  const say = (m) => { setToast(m); setTimeout(() => setToast(null), 3200) }
  const load = () => fetch('/api/router').then(r => r.json()).then(d => setForm({
    exists: !!d.exists,
    feishuAppId: d.feishuAppId || '',
    feishuAppSecret: '',
    hasSecret: !!d.feishuAppSecret && d.feishuAppSecret !== '',
    secretHint: d.feishuAppSecret || '',
    routerOwnerOpenId: d.routerOwnerOpenId || '',
    routerAllChatIds: d.routerAllChatIds || '',
    workingDir: d.workingDir || '',
    claudeModel: d.claudeModel || '',
    sandboxLevel: d.sandboxLevel ?? 0,
    enabled: d.enabled !== false,
    dmPoll: d.dmPoll || {},
  })).catch(() => say('读取配置失败'))

  useEffect(() => { load(); const t = setInterval(load, 15000); return () => clearInterval(t) }, [])

  async function save() {
    if (saving) return
    setSaving(true)
    try {
      const body = {
        feishuAppId: form.feishuAppId.trim(),
        feishuAppSecret: form.feishuAppSecret.trim(),
        routerOwnerOpenId: form.routerOwnerOpenId.trim(),
        routerAllChatIds: form.routerAllChatIds.trim(),
        workingDir: form.workingDir.trim(),
        claudeModel: form.claudeModel.trim(),
        sandboxLevel: Number(form.sandboxLevel),
        enabled: form.enabled,
      }
      const res = await fetch('/api/router', { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
      const d = await res.json().catch(() => ({}))
      if (!res.ok) throw new Error(d.error || '保存失败')
      say('✅ 已保存并切换连接')
      await load()
    } catch (e) { say('⛔ ' + e.message, 'error') } finally { setSaving(false) }
  }

  async function testMsg() {
    if (testing) return
    setTesting(true)
    try {
      const d = await (await fetch('/api/router/test-message', { method: 'POST' })).json()
      say(d.ok ? '✅ 已以你的账号给你发了测试消息（去飞书看）' : '⛔ ' + (d.brief || '发送失败'))
    } catch (e) { say('⛔ ' + e.message) } finally { setTesting(false) }
  }

  if (!form) return <div className="card">加载中…</div>
  const poll = form.dmPoll || {}

  return (
    <div style={{ maxWidth: 760 }}>
      <h1 className="page-title" style={{ margin: 0 }}>Router</h1>
      <div style={{ fontSize: 12, color: 'var(--text-dim)', margin: '4px 0 18px' }}>
        公共 AI 入口：别人 <b>@yixi</b> 说话 → 由这个机器人用 <b>yixi 的账号</b> 代答（结尾自动加"（ai自动回复）"）。
      </div>

      {!form.exists && (
        <div className="card" style={{ padding: '12px 16px', marginBottom: 16, borderLeft: '3px solid #3b82f6', fontSize: 13 }}>
          👋 还没配置。先去 <a href="https://open.feishu.cn/app" target="_blank" rel="noreferrer">飞书开发者后台</a> 建一个机器人应用
          （开启「消息与群组」权限 + 事件订阅 im.message.receive_v1），把 App ID / App Secret 填到下面。
        </div>
      )}

      <div className="card" style={{ padding: '18px 22px' }}>
        <Field label="机器人 App ID *" hint="新建机器人应用的 cli_ 开头 ID">
          <input className="form-input" data-router-appid value={form.feishuAppId}
            onChange={e => setForm(f => ({ ...f, feishuAppId: e.target.value }))} placeholder="cli_aaxxxxxxxxxxxx" />
        </Field>
        <Field label="机器人 App Secret *" hint={form.exists ? '留空=保持不变；已存：' + form.secretHint : '新建必填'}>
          <input className="form-input" type="password" data-router-secret value={form.feishuAppSecret}
            onChange={e => setForm(f => ({ ...f, feishuAppSecret: e.target.value }))} placeholder={form.exists ? '（保持不变）' : '应用凭证页复制'} />
        </Field>
        <Field label="你的 open_id（被 @ 的对象）*" hint="ou_ 开头——群里 @ 你、或私聊你带 /ai 时触发代答">
          <input className="form-input" data-router-owner value={form.routerOwnerOpenId}
            onChange={e => setForm(f => ({ ...f, routerOwnerOpenId: e.target.value }))} placeholder="ou_xxxxxxxxxxxxxxxxxxxxxxxx" />
        </Field>
        <Field label="Claude 工作目录" hint="代答时用哪个实例的执行环境（留空=只代答不执行工具）">
          <input className="form-input" data-router-dir value={form.workingDir}
            onChange={e => setForm(f => ({ ...f, workingDir: e.target.value }))} placeholder="D:\\dida\\xxx" />
        </Field>
        <Field label="模型" hint="留空跟随网关默认">
          <input className="form-input" data-router-model value={form.claudeModel}
            onChange={e => setForm(f => ({ ...f, claudeModel: e.target.value }))} placeholder="qwen3.8-flash-anthropic" />
        </Field>
        <Field label="沙箱档位">
          <select className="form-input" value={form.sandboxLevel}
            onChange={e => setForm(f => ({ ...f, sandboxLevel: e.target.value }))}>
            {SANDBOX.map(s => <option key={s.value} value={s.value}>{s.label}</option>)}
          </select>
        </Field>

        <Field label="@所有人 代答白名单（群 chat_id，逗号分隔）"
          hint="⚠️ 大群里 @所有人 默认【不】代答——只有列在这里的会话才会。直接 @yixi 个人不受此限制，任何群都回">
          <textarea className="form-input" rows={2} data-router-allchats value={form.routerAllChatIds}
            onChange={e => setForm(f => ({ ...f, routerAllChatIds: e.target.value }))}
            placeholder="oc_xxxxxxxx, oc_yyyyyyyy" style={{ fontFamily: 'var(--font-mono)', fontSize: 12 }} />
        </Field>

        <label style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 13, margin: '14px 0' }}>
          <input type="checkbox" checked={form.enabled} onChange={e => setForm(f => ({ ...f, enabled: e.target.checked }))} />
          启用 Router（停用后飞书事件与私聊轮询立即停止代答）
        </label>

        <div style={{ display: 'flex', gap: 10 }}>
          <button className="btn btn-primary" data-router-save onClick={save} disabled={saving || !form.feishuAppId.trim() || !form.routerOwnerOpenId.trim()}>
            {saving ? '保存中…' : form.exists ? '保存并生效' : '创建并生效'}
          </button>
          {form.exists && <button className="btn" onClick={testMsg} disabled={testing}>📨 自测私聊链路</button>}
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

      {toast && <div className="toast" role="status">{toast}</div>}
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
