import { useEffect, useState } from 'react'
import Icon from '../components/ui/Icon'
import Toast from '../components/ui/Toast'
import { Surface } from '../components/ui/FloatingUI'
import './KbCatalogs.css'

const KINDS = { ALL: '全部', SUPPLIER: '供应商', ADHOC: '临时需求', OTHER: '其他' }
const STATUSES = { READY: '就绪', BUILDING: '编译中', FAILED: '失败', DISK_ONLY: '仅磁盘', EMPTY: '未编译' }

async function readCatalogs(signal) {
  const response = await fetch('/api/kb-catalogs', { signal })
  if (!response.ok) throw new Error()
  const rows = await response.json()
  if (!Array.isArray(rows)) throw new Error()
  return rows
}

export default function KbCatalogs() {
  const [rows, setRows] = useState(null)
  const [query, setQuery] = useState('')
  const [kind, setKind] = useState('ALL')
  const [detail, setDetail] = useState(null)
  const [toast, setToast] = useState(null)
  const [busy, setBusy] = useState(false)
  const [failed, setFailed] = useState(false)

  useEffect(() => {
    const controller = new AbortController()
    readCatalogs(controller.signal).then(setRows).catch(() => {
      if (!controller.signal.aborted) setFailed(true)
    })
    return () => controller.abort()
  }, [])

  useEffect(() => {
    if (!toast) return
    const timer = setTimeout(() => setToast(null), 2600)
    return () => clearTimeout(timer)
  }, [toast])

  async function openDetail(kbCode) {
    if (busy) return
    setBusy(true)
    try {
      const r = await fetch('/api/kb-catalogs/' + encodeURIComponent(kbCode))
      const d = await r.json()
      if (!r.ok) throw new Error(d.error || '读取档案失败')
      setDetail(d)
    } catch (e) { setToast({ msg: e.message, type: 'error' }) } finally { setBusy(false) }
  }

  async function refresh() {
    setBusy(true)
    try {
      const response = await fetch('/api/kb-catalogs/refresh', { method: 'POST' })
      if (!response.ok) throw new Error()
      setRows(await readCatalogs())
      setFailed(false)
      setToast({ msg: '已重新扫描知识库目录', type: 'success' })
    } catch { setToast({ msg: '扫描失败，请重试', type: 'error' }) } finally { setBusy(false) }
  }

  async function copyDir(directory) {
    try {
      await navigator.clipboard.writeText(directory)
      setToast({ msg: '目录已复制', type: 'success' })
    } catch { setToast({ msg: '复制失败，请手动选取', type: 'error' }) }
  }

  const terms = query.trim().toLowerCase().split(/\s+/).filter(Boolean)
  const visible = (rows || []).filter(row => {
    if (kind !== 'ALL' && kind !== row.kind) return false
    const text = [row.title, row.kbCode, row.directory, ...(row.boundInstances || [])].join(' ').toLowerCase()
    return terms.every(term => text.includes(term))
  })

  return (
    <div className="kb-catalog">
      <div className="kb-heading">
        <h1 className="page-title">知识库列表</h1>
        <button className="btn" onClick={refresh} disabled={busy || (!rows && !failed)}>
          <Icon name="refresh" size={16}/>重新扫描
        </button>
      </div>
      <div className="directory-toolbar">
        <div className="directory-segments" role="group" aria-label="知识库类型">
          {Object.entries(KINDS).map(([value, label]) => (
            <button key={value} aria-pressed={kind === value} onClick={() => setKind(value)}>
              {label} {value === 'ALL' && rows && <span>{rows.length}</span>}
            </button>
          ))}
        </div>
        <div className="directory-search">
          <Icon name="search" size={16}/>
          <input type="search" aria-label="搜索知识库" placeholder="搜索名称、编号、目录或绑定实例"
            value={query} onChange={e => setQuery(e.target.value)} />
        </div>
      </div>

      {!visible.length && (
        <div className="kb-empty" role="status">
          {failed ? '读取知识库失败，请重新扫描。' : !rows ? '正在读取知识库…' : !rows.length
            ? '暂无知识库。在供应商工作台或临时需求里编译 Wiki 后，档案会自动显示在这里。'
            : '没有匹配的知识库，请尝试其他关键词或类型。'}
        </div>
      )}

      {!!visible.length && <div className="kb-list" data-kb-cards aria-busy={busy}>
        <div className="kb-row kb-columns" aria-hidden="true">
          <span>知识库</span><span>类型</span><span>内容</span><span>编译状态</span><span>本地文件</span>
        </div>
        {visible.map(r => (
          <button key={r.kbCode} className="kb-row kb-entry" data-kb-card={r.kbCode}
            onClick={() => openDetail(r.kbCode)}>
            <span className="kb-title">
              <Icon name={r.status === 'DISK_ONLY' ? 'folder' : 'book'} size={23} />
              <span>
                <strong>{r.title || r.kbCode}</strong>
                <small>{r.kbCode}{r.revisionId != null && ' · 版本 #' + r.revisionId}
                  {r.boundInstances?.length > 0 && ' · 绑定 ' + r.boundInstances.join('、')}</small>
              </span>
            </span>
            <span className="kb-kind">{KINDS[r.kind] || r.kind}</span>
            <span className="kb-content">{r.pageCount != null ? r.pageCount + ' 页' : '—'}
              {r.sourceCount != null && <small>{r.sourceCount} 个来源</small>}
            </span>
            <span className="kb-state" data-state={r.status}>{STATUSES[r.status] || r.status}</span>
            <span className={r.diskExists === false ? 'kb-missing' : ''}>
              {r.diskExists === false ? '磁盘缺失' : r.diskExists ? '已存储' : '—'}
            </span>
            <Icon name="chevron" size={15}/>
          </button>
        ))}
      </div>}

      <Toast toast={toast} onDismiss={() => setToast(null)} />
      {detail && (
        <Surface kind="drawer" onClose={() => setDetail(null)} label={detail.title || detail.kbCode}>
          <div className="modal-box kb-detail" data-kb-detail>
            <div className="modal-title">{detail.title || detail.kbCode}</div>
            <div className="modal-body">
              <dl>
                <dt>知识库编号</dt><dd>{detail.kbCode} · {KINDS[detail.kind] || detail.kind}</dd>
                <dt>编译状态</dt><dd>{STATUSES[detail.status] || detail.status}{detail.revisionId != null && ' · 版本 #' + detail.revisionId}</dd>
                <dt>磁盘目录</dt><dd>
                  {detail.diskExists === false && <span className="kb-missing">磁盘缺失　</span>}
                  <code>{detail.directory || '未记录'}</code>
                  {detail.directory && <button className="btn" onClick={() => copyDir(detail.directory)}><Icon name="copy" size={14}/>复制</button>}
                </dd>
                {detail.sourceCount != null && <><dt>来源</dt><dd>{detail.sourceCount} 个（完成 {detail.completedSources}）· 原文 {Number(detail.rawChars || 0).toLocaleString()} 字符</dd></>}
                {detail.model && <><dt>编译模型</dt><dd>{detail.model}{detail.builderInstanceId != null && ' · 执行实例 #' + detail.builderInstanceId}</dd></>}
                {detail.updatedAt && detail.updatedAt !== 'null' && <><dt>最近更新</dt><dd>{detail.updatedAt}</dd></>}
                <dt>绑定实例</dt><dd>{detail.boundInstances?.join('、') || '未绑定'}</dd>
              </dl>
              {detail.warnings?.length > 0 && <ul className="kb-warnings">{detail.warnings.map((w, i) => <li key={i}>{w}</li>)}</ul>}
              {detail.pages?.length > 0 && <>
                <h2>Wiki 页面（{detail.pages.length}）</h2>
                {detail.pages.map(p => <div className="kb-page" key={p.id}>
                  <strong>{p.title}</strong>　{p.id} · {p.kind}
                  {p.summary && <p>{p.summary}</p>}
                </div>)}
              </>}
            </div>
          </div>
        </Surface>
      )}
    </div>
  )
}
