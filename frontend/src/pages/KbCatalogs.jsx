import { useState, useEffect } from 'react'
import Icon from '../components/ui/Icon'

/**
 * 知识库列表（12-08-kb-catalog）：全部 LLM Wiki 的只读档案卡片。
 * 数据实时派生自 supplier_wiki_revision（每 kbCode 最新版）+ 磁盘目录兜底——
 * 既有 Wiki 自动在场（即"一次性初始化建档"），重编译零同步。详情含磁盘目录路径。
 */
const KIND_LABEL = { SUPPLIER: '🏭 供应商', ADHOC: '⚡ 临时需求', OTHER: '📦 其他' }
const STATUS_LABEL = { READY: '🟢 就绪', BUILDING: '🔵 编译中', FAILED: '🔴 失败', DISK_ONLY: '💽 仅磁盘', EMPTY: '⚪ 未编译' }

export default function KbCatalogs() {
  const [rows, setRows] = useState([])
  const [query, setQuery] = useState('')
  const [detail, setDetail] = useState(null)
  const [toast, setToast] = useState(null)
  const [busy, setBusy] = useState(false)

  const load = () => fetch('/api/kb-catalogs').then(r => r.json()).then(d => setRows(Array.isArray(d) ? d : [])).catch(() => {})
  useEffect(() => { load() }, [])
  const say = (msg, kind) => { setToast(msg); setTimeout(() => setToast(null), 2600) }

  async function openDetail(kbCode) {
    setBusy(true)
    try {
      const r = await fetch(`/api/kb-catalogs/${encodeURIComponent(kbCode)}`)
      const d = await r.json()
      if (!r.ok) throw new Error(d.error || '读取档案失败')
      setDetail(d)
    } catch (e) { say(e.message, 'error') } finally { setBusy(false) }
  }

  async function refresh() {
    setBusy(true)
    try { await fetch('/api/kb-catalogs/refresh', { method: 'POST' }); await load(); say('已重扫知识库目录') }
    catch { say('重扫失败') } finally { setBusy(false) }
  }

  function copyDir(p) {
    navigator.clipboard?.writeText(p).then(() => say('目录已复制'), () => say('复制失败，请手动选取'))
  }

  const terms = query.trim().toLowerCase().split(/\s+/).filter(Boolean)
  const visible = terms.length === 0 ? rows : rows.filter(r =>
    terms.every(t => `${r.title || ''} ${r.kbCode || ''} ${r.directory || ''} ${(r.boundInstances || []).join(' ')}`.toLowerCase().includes(t)))

  return (
    <div>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 12, marginBottom: '1rem', flexWrap: 'wrap' }}>
        <div>
          <h1 className="page-title" style={{ margin: 0 }}>知识库列表</h1>
          <div style={{ fontSize: 12, color: 'var(--text-dim)', marginTop: 4 }}>
            所有 LLM Wiki 的档案——实时派生自编译版本与磁盘目录，点卡片看详情与磁盘路径
          </div>
        </div>
        <div style={{ display: 'flex', gap: 10, alignItems: 'center' }}>
          <input className="form-input" style={{ width: 240, fontSize: 12.5 }} placeholder="🔍 搜索：名称 / kbCode / 目录 / 绑定实例"
            value={query} onChange={e => setQuery(e.target.value)} />
          <button className="btn" onClick={refresh} disabled={busy}>↻ 重扫</button>
        </div>
      </div>

      {rows.length === 0 && (
        <div className="card" style={{ textAlign: 'center', color: 'var(--text-dim)', padding: '3rem' }}>
          还没有任何 LLM Wiki。在「供应商工作台」或「临时需求」里编译后，档案会自动出现在这里。
        </div>
      )}
      {rows.length > 0 && visible.length === 0 && (
        <div style={{ fontSize: 12, color: 'var(--text-dim)', padding: '1rem' }}>命中 0 / 共 {rows.length} 条——换关键词试试</div>
      )}

      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(340px, 1fr))', gap: 14 }} data-kb-cards>
        {visible.map(r => (
          <div key={r.kbCode} className="card" data-kb-card={r.kbCode}
            onClick={() => openDetail(r.kbCode)}
            style={{ padding: '14px 18px', cursor: 'pointer', opacity: r.status === 'DISK_ONLY' ? 0.75 : 1 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
              <span style={{ fontSize: 14.5, fontWeight: 700 }}>{r.title}</span>
              <span className="hook-badge dim">{KIND_LABEL[r.kind] || r.kind}</span>
              <span className="hook-badge" style={{ color: r.status === 'READY' ? '#16a34a' : r.status === 'FAILED' ? 'var(--error)' : undefined }}>
                {STATUS_LABEL[r.status] || r.status}
              </span>
              {r.diskExists === false && <span className="hook-badge" style={{ color: 'var(--error)' }}>⚠ 磁盘缺失</span>}
            </div>
            <div style={{ fontSize: 12, color: 'var(--text-dim)', marginTop: 8, display: 'flex', gap: 14, flexWrap: 'wrap' }}>
              <span>kbCode <code>{r.kbCode}</code></span>
              {r.revisionId != null && <span>版本 #{r.revisionId}</span>}
              {r.pageCount != null && <span>{r.pageCount} 页</span>}
              {r.sourceCount != null && <span>源 {r.sourceCount}</span>}
            </div>
            <div style={{ fontSize: 11.5, marginTop: 6, wordBreak: 'break-all', color: 'var(--text-dim)', fontFamily: 'var(--font-mono, monospace)' }}>
              📁 {r.directory}
            </div>
            {(r.boundInstances || []).length > 0 && (
              <div style={{ fontSize: 11.5, marginTop: 6 }}>🔗 绑定实例：{r.boundInstances.join('、')}</div>
            )}
          </div>
        ))}
      </div>

      {toast && <div className="toast" role="status">{toast}</div>}

      {detail && (
        <div className="modal-backdrop" onClick={() => setDetail(null)}>
          <div className="modal" style={{ maxWidth: 760, width: '92%' }} onClick={e => e.stopPropagation()} data-kb-detail>
            <div className="modal-title">
              {detail.title}
              <span className="hook-badge dim" style={{ marginLeft: 8 }}>{KIND_LABEL[detail.kind] || detail.kind}</span>
              <button className="btn" style={{ float: 'right', padding: '2px 10px' }} onClick={() => setDetail(null)}>✕</button>
            </div>
            <div style={{ fontSize: 12.5, lineHeight: 2 }}>
              <div>kbCode：<code>{detail.kbCode}</code></div>
              <div>状态：{STATUS_LABEL[detail.status] || detail.status}{detail.revisionId != null ? `　版本 #${detail.revisionId}` : ''}</div>
              <div>磁盘目录：<code style={{ wordBreak: 'break-all' }}>{detail.directory}</code>
                <button className="btn" style={{ marginLeft: 8, padding: '1px 8px', fontSize: 11 }} onClick={() => copyDir(detail.directory)}>复制</button></div>
              {detail.sourceCount != null && <div>来源 {detail.sourceCount}（完成 {detail.completedSources}）· 原文 {Number(detail.rawChars || 0).toLocaleString()} 字符</div>}
              {detail.model && <div>编译模型：{detail.model}　执行实例 #{detail.builderInstanceId}</div>}
              {detail.updatedAt && detail.updatedAt !== 'null' && <div>最近更新：{detail.updatedAt}</div>}
              <div>绑定实例：{(detail.boundInstances || []).length ? detail.boundInstances.join('、') : '（未绑定）'}</div>
            </div>
            {(detail.warnings || []).length > 0 && (
              <div style={{ marginTop: 10 }}>
                {detail.warnings.map((w, i) => <div key={i} style={{ fontSize: 12, color: '#b45309' }}>⚠ {w}</div>)}
              </div>
            )}
            {(detail.pages || []).length > 0 && (
              <div style={{ marginTop: 12 }}>
                <div style={{ fontSize: 12.5, fontWeight: 700, marginBottom: 6 }}>Wiki 页清单（{detail.pages.length}）</div>
                <div style={{ maxHeight: 300, overflow: 'auto' }}>
                  {detail.pages.map(p => (
                    <div key={p.id} style={{ padding: '6px 8px', borderBottom: '1px solid var(--border, #eee)', fontSize: 12.5 }}>
                      <b>{p.title}</b> <span style={{ color: 'var(--text-dim)' }}>[{p.id}] · {p.kind}</span>
                      {p.summary && <div style={{ color: 'var(--text-dim)', marginTop: 2 }}>{p.summary}</div>}
                    </div>
                  ))}
                </div>
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  )
}
