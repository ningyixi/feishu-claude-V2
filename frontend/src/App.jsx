import { useState, useEffect, useRef } from 'react'
import { createBrowserRouter, RouterProvider, Routes, Route, NavLink, useLocation } from 'react-router-dom'
import Instances from './pages/Instances'
import E2ETest from './pages/E2ETest'
import Hooks from './pages/Hooks'
import Supplier from './pages/Supplier'
import EvalLoop from './pages/EvalLoop'
import QuickProbe from './pages/QuickProbe'
import AdHoc from './pages/AdHoc'
import Verify from './pages/Verify'
import Loop from './pages/Loop'
import Employees from './pages/Employees'
import KbCatalogs from './pages/KbCatalogs'
import Router from './pages/Router'
import Icon from './components/ui/Icon'
import Appearance from './components/ui/Appearance'
import { NavigationGuard } from './components/ui/FloatingUI'

const GROUPS = [
  {
    title: '智能体',
    items: [
      { to: '/', icon: 'instances', title: '实例管理' },
      { to: '/router', icon: 'router', title: 'Router' },
      { to: '/employees', icon: 'employees', title: '数字员工' },
    ],
  },
  {
    title: '工作区',
    items: [
      { to: '/loop', icon: 'loop', title: 'Loop' },
      { to: '/supplier', icon: 'supplier', title: '供应商工作台' },
      { to: '/ad-hoc', icon: 'adhoc', title: '临时需求' },
      { to: '/kb-catalogs', icon: 'kb', title: '知识库列表' },
    ],
  },
  {
    title: '开发工具',
    items: [
      { to: '/verify', icon: 'verify', title: 'verify' },
      { to: '/e2e', icon: 'e2e', title: '协同测试' },
      { to: '/eval-loop', icon: 'eval', title: '代码质量测评' },
      { to: '/quick-probe', icon: 'probe', title: '接口建档' },
      { to: '/hooks', icon: 'hooks', title: 'Skill 维护' },
    ],
  },
]
const router = createBrowserRouter([{ path: '*', element: <Panel />, errorElement: <WorkspaceError /> }])
function WorkspaceError() { return <main className="workspace-error"><div className="brand-mark"><Icon name="logo"/></div><h1>页面暂时无法打开</h1><p>请重新加载页面，或返回工作空间继续操作。</p><div className="surface-actions"><a className="btn" href="/">返回工作空间</a><button className="btn btn-primary" onClick={() => window.location.reload()}>重新加载</button></div></main> }
export default function App() { return <RouterProvider router={router} /> }

function Panel() {
  const [empUnread, setEmpUnread] = useState(0)
  const location = useLocation()
  const [expanded, setExpanded] = useState(false)
  const menu = useRef(null)
  const sidebar = useRef(null)

  useEffect(() => {
    setExpanded(false)
    const page = GROUPS.flatMap(group => group.items).find(item => item.to === location.pathname)
    document.title = page ? page.title + ' · 协作工作台' : '协作工作台'
  }, [location.pathname])

  useEffect(() => {
    if (!expanded) return
    const dismiss = event => {
      if (!sidebar.current?.contains(event.target)) setExpanded(false)
    }
    const escape = event => {
      if (event.key === 'Escape') {
        setExpanded(false)
        menu.current?.focus()
      }
    }
    document.addEventListener('pointerdown', dismiss)
    document.addEventListener('focusin', dismiss)
    document.addEventListener('keydown', escape)
    return () => {
      document.removeEventListener('pointerdown', dismiss)
      document.removeEventListener('focusin', dismiss)
      document.removeEventListener('keydown', escape)
    }
  }, [expanded])

  useEffect(() => {
    const load = () => fetch('/api/employees/messages/unread').then(r => r.ok ? r.json() : { total: 0 }).then(d => setEmpUnread(d.total || 0)).catch(() => {})
    load(); const timer = setInterval(load, 15000); return () => clearInterval(timer)
  }, [])
  return <div className="app">
    <NavigationGuard />
    <a className="workspace-skip" href="#workspace-main">跳到主要内容</a>
    <aside className="sidebar" ref={sidebar}>
      <header className="workspace-header">
        <button type="button" ref={menu} className="workspace-menu" aria-label="主导航"
          aria-expanded={expanded} aria-controls="workspace-nav" onClick={() => setExpanded(open => !open)}>
          <Icon name={expanded ? 'close' : 'sidebar'} size={22}/>
        </button>
        <NavLink to="/" className="workspace-brand" aria-label="协作工作台首页" onClick={() => setExpanded(false)}>
          <span className="brand-mark"><Icon name="logo" size={21}/></span>
          协作工作台
        </NavLink>
      </header>
      <nav id="workspace-nav" className="workspace-nav" aria-label="主导航" data-expanded={expanded}>
        {GROUPS.map(group => (
          <div className="nav-group" key={group.title} role="group" aria-label={group.title}>
            <div className="nav-section-label" aria-hidden="true">{group.title}</div>
            {group.items.map(item => {
              const unread = item.to === '/employees' ? empUnread : 0
              return (
                <NavLink key={item.to} to={item.to} end={item.to === '/'} onClick={() => setExpanded(false)}
                  className={({ isActive }) => 'nav-item' + (isActive ? ' active' : '')}
                  aria-label={unread ? `${item.title}，${unread} 条未读上报` : item.title}>
                  <span className="nav-icon"><Icon name={item.icon} size={19}/></span>
                  <span className="nav-label">{item.title}</span>
                  {unread > 0 && <span className="workspace-unread">{unread}</span>}
                </NavLink>
              )
            })}
          </div>
        ))}
      </nav>
      <div className="workspace-footer"><Appearance /></div>
    </aside>
    <div className="workspace-content">
      <main id="workspace-main" className="main" tabIndex={-1}><Routes><Route path="/" element={<Instances/>}/><Route path="/e2e" element={<E2ETest/>}/><Route path="/verify" element={<Verify/>}/><Route path="/hooks" element={<Hooks/>}/><Route path="/supplier" element={<Supplier/>}/><Route path="/loop" element={<Loop/>}/><Route path="/eval-loop" element={<EvalLoop/>}/><Route path="/quick-probe" element={<QuickProbe/>}/><Route path="/ad-hoc" element={<AdHoc/>}/><Route path="/kb-catalogs" element={<KbCatalogs/>}/><Route path="/router" element={<Router/>}/><Route path="/employees" element={<Employees/>}/></Routes></main>
    </div>
  </div>
}
