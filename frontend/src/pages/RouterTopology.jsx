import { useLayoutEffect, useRef, useState } from 'react'
import Icon from '../components/ui/Icon'
import AgentGlyph from '../components/ui/AgentGlyph'
import './Router.css'

export const targetId = line => Number(line.split(/[:：]/, 1)[0].trim())
export const targetIds = text => new Set(text.split(/\r?\n/).map(targetId).filter(Boolean))

export default function RouterTopology({ saved, options, onSelect, onConfigure }) {
  const tree = useRef(null)
  const [columns, setColumns] = useState(1)
  useLayoutEffect(() => {
    const observer = new ResizeObserver(([entry]) => {
      setColumns(Math.max(1, Math.min(4, Math.floor(entry.contentRect.width / 274))))
    })
    observer.observe(tree.current)
    return () => observer.disconnect()
  }, [])

  const targets = targetIds(saved.routerTargets || '')
  const linked = options.filter(option => targets.has(option.id))
  const nodes = [...linked, ...options.filter(option => !targets.has(option.id))]
  const groups = Math.min(columns, nodes.length)
  const running = saved.exists && saved.enabled
  const available = running ? linked.filter(option => option.enabled).length : 0

  return (
    <section className="router-map" aria-label="A2A 实例拓扑">
      <div className="router-caption">
        <span>共 {options.length} 个实例　已配置 {linked.length}　可转发 {available}</span>
        <span>选择实例配置转发 · 虚线表示未加入</span>
      </div>
      <button className="router-root" aria-haspopup="dialog" onClick={onConfigure}>
        <span className="router-mark"><Icon name="router" size={27} /></span>
        <span><strong>Super Agent</strong>
          <small>A2A · {running ? '已启用' : saved.exists ? '已停用' : '待配置'}</small>
        </span>
      </button>
      <div className="router-tree" ref={tree}>
        {Array.from({ length: groups }, (_, col) => (
          <div className="router-branch" key={col}>
            {nodes.slice(Math.ceil(col * nodes.length / groups), Math.ceil((col + 1) * nodes.length / groups)).map(option => {
              const selected = targets.has(option.id)
              const active = selected && running && option.enabled
              return (
                <div key={option.id} className={selected ? 'router-leaf linked' : 'router-leaf'}>
                  <button data-router-node={option.id} className="router-node" aria-haspopup="dialog" onClick={() => onSelect(option.id)}>
                    <AgentGlyph id={option.id} name={option.name} size={32} />
                    <span className="router-label">
                      <strong>{option.name || '未命名实例'}</strong>
                      <small>#{option.id} · {selected ? '已配置' : '未加入'} · {option.enabled ? '实例已启用' : '实例已停用'}</small>
                    </span>
                    <span aria-hidden="true" className={active ? 'routable' : ''}><Icon name={selected ? 'check' : 'plus'} size={16} /></span>
                  </button>
                </div>
              )
            })}
          </div>
        ))}
        {!nodes.length && <p>暂无可选实例，请先在实例管理中添加实例。</p>}
      </div>
      {targets.size > linked.length && <p role="status">有 {targets.size - linked.length} 个已配置的实例不存在，请在配置中移除对应 ID。</p>}
    </section>
  )
}
