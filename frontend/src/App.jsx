/**
 * ActiDuo 主应用组件
 * 包含：前端路由、自定义日历时间选择器、任务 CRUD 与云端提醒同步、AI 助手交互。
 */
import { useState, useEffect, useMemo, useRef, useCallback } from 'react'
import './App.css'
import {
  apiFetch,
  clearStoredAccessToken,
  setStoredAccessToken,
  setUnauthorizedHandler,
} from './api'
import LockScreen from './components/LockScreen'
import ProjectEditModal from './components/ProjectEditModal'
import TrashModal from './components/TrashModal'
import ButlerDrawer from './components/ButlerDrawer'

/** 新建项目时自动轮换的默认图标 */
const PROJECT_ICONS = ['📁', '🚀', '✨', '🎯', '🧩', '📌', '⚡', '🌱']

/** 浏览器 URL 路径与页面标识的映射表（支持前进/后退与直连刷新） */
const ROUTE_TO_PAGE = {
  '/': 'home',
  '/home': 'home',
  '/board': 'board',
  '/timeline': 'timeline',
  '/reminders': 'reminders',
  '/settings': 'settings',
}

/** 根据 pathname 解析当前应渲染的页面标识 */
function getPageFromPath(pathname) {
  return ROUTE_TO_PAGE[pathname] || 'home'
}

/** 将 Date 对象格式化为本地输入标准格式 "yyyy-MM-ddTHH:mm" */
function toLocalInputString(date) {
  const pad = (n) => String(n).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`
}

/** 根据快捷芯片类型计算预设时间字符串 */
function getPresetDate(type, baseDueDateStr) {
  const now = new Date()
  if (type === 'plus10m') {
    return toLocalInputString(new Date(now.getTime() + 10 * 60 * 1000))
  }
  if (type === 'tonight20') {
    const d = new Date(now)
    d.setHours(20, 0, 0, 0)
    if (d <= now) d.setDate(d.getDate() + 1)
    return toLocalInputString(d)
  }
  if (type === 'tomorrow9') {
    const d = new Date(now)
    d.setDate(d.getDate() + 1)
    d.setHours(9, 0, 0, 0)
    return toLocalInputString(d)
  }
  if (type === 'plus3d') {
    const d = new Date(now)
    d.setDate(d.getDate() + 3)
    d.setHours(18, 0, 0, 0)
    return toLocalInputString(d)
  }
  if (type === 'before1h' && baseDueDateStr) {
    const due = new Date(baseDueDateStr)
    return toLocalInputString(new Date(due.getTime() - 60 * 60 * 1000))
  }
  return ''
}

/** 计算任务截止时间的紧急程度与语义化展示文案 */
function getDueStatus(dueDateStr, taskStatus, nowMs) {
  if (!dueDateStr) return { type: 'none', text: '无截止时间' }
  const due = new Date(dueDateStr)
  const diffHours = (due.getTime() - nowMs) / (1000 * 60 * 60)

  const formatted = due.toLocaleString('zh-CN', {
    month: 'short',
    day: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  })

  if (taskStatus === 'DONE') return { type: 'done', text: `已完成 · ${formatted}` }
  if (diffHours < 0) return { type: 'overdue', text: `已逾期 · ${formatted}` }
  if (diffHours <= 24) return { type: 'soon', text: `${Math.max(1, Math.ceil(diffHours))}h 内 · ${formatted}` }
  return { type: 'normal', text: `${formatted} 截止` }
}

/** 根据微信提醒状态与当前时间，生成卡片上的提醒徽章样式与文案 */
function getWechatBadgeInfo(task, nowMs) {
  if (!task.wechatRemindAt) return null
  const remindDate = new Date(task.wechatRemindAt)
  const formatted = remindDate.toLocaleString('zh-CN', {
    month: 'short',
    day: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  })

  switch (task.wechatRemindStatus) {
    case 'SCHEDULED':
      if (nowMs && remindDate.getTime() <= nowMs) {
        return { className: 'sent', label: `微信提醒 ${formatted} · 已发送` }
      }
      return { className: 'scheduled', label: `微信提醒 ${formatted} · 已预约` }
    case 'QUEUED_LOCAL':
      return { className: 'queued', label: `微信提醒 ${formatted} · 远期排期(>7天)` }
    case 'CONFIG_MISSING':
      return { className: 'pending-config', label: `微信提醒 ${formatted} · 待配置` }
    case 'PAST_TIME':
      return { className: 'past-time', label: `微信提醒 ${formatted} · 已过期` }
    case 'CANCELLED':
      return { className: 'cancelled', label: `微信提醒 ${formatted} · 已取消` }
    case 'FAILED':
      return { className: 'failed', label: `微信提醒 ${formatted} · 失败` }
    default:
      return { className: 'cancelled', label: `微信提醒 ${formatted}` }
  }
}

/** 计算距离目标提醒时间的倒计时文案（如“15 分钟后提醒”） */
function formatCountdown(targetMs, nowMs) {
  const diffMin = Math.max(1, Math.round((targetMs - nowMs) / 60_000))
  if (diffMin < 60) return `${diffMin} 分钟后提醒`
  const diffHours = Math.round(diffMin / 60)
  if (diffHours < 24) return `${diffHours} 小时后提醒`
  return `${Math.round(diffHours / 24)} 天后提醒`
}

const WEEKDAYS = ['一', '二', '三', '四', '五', '六', '日']
const HOURS = Array.from({ length: 24 }, (_, i) => String(i).padStart(2, '0'))
const MINUTES = ['00', '05', '10', '15', '20', '25', '30', '35', '40', '45', '50', '55']

/**
 * 自定义日期时间选择器组件（替代浏览器原生 datetime-local）。
 * 支持：快捷时间芯片、月历翻页选择、时/分下拉选择，以及浅色/深色主题自适应。
 */
function DateTimePicker({ label, value, onChange, presets = [], fullWidth = false, nowMs }) {
  const [open, setOpen] = useState(false)
  const wrapRef = useRef(null)

  const [viewYear, setViewYear] = useState(() => (value ? new Date(value) : new Date()).getFullYear())
  const [viewMonth, setViewMonth] = useState(() => (value ? new Date(value) : new Date()).getMonth())

  useEffect(() => {
    if (!open) return
    const onDocClick = (e) => {
      if (wrapRef.current && !wrapRef.current.contains(e.target)) {
        setOpen(false)
      }
    }
    document.addEventListener('mousedown', onDocClick)
    return () => document.removeEventListener('mousedown', onDocClick)
  }, [open])

  const selectedDate = value ? new Date(value) : null
  const currentHour = selectedDate ? String(selectedDate.getHours()).padStart(2, '0') : '09'
  const currentMin = selectedDate ? String(selectedDate.getMinutes()).padStart(2, '0') : '00'
  const minuteOptions = MINUTES.includes(currentMin) ? MINUTES : [...MINUTES, currentMin].sort()

  const firstDay = new Date(viewYear, viewMonth, 1)
  const startOffset = (firstDay.getDay() + 6) % 7 // Monday = 0
  const daysInMonth = new Date(viewYear, viewMonth + 1, 0).getDate()
  const prevMonthDays = new Date(viewYear, viewMonth, 0).getDate()

  const cells = []
  for (let i = startOffset - 1; i >= 0; i--) {
    cells.push({ day: prevMonthDays - i, offset: -1 })
  }
  for (let d = 1; d <= daysInMonth; d++) {
    cells.push({ day: d, offset: 0 })
  }
  while (cells.length < 42) {
    cells.push({ day: cells.length - (startOffset + daysInMonth) + 1, offset: 1 })
  }

  const today = new Date(nowMs)

  const commitDateTime = (year, month, day, hourStr, minStr) => {
    const d = new Date(year, month, day, Number(hourStr), Number(minStr), 0, 0)
    onChange(toLocalInputString(d))
  }

  const handleDayClick = (cell) => {
    const target = new Date(viewYear, viewMonth + cell.offset, cell.day)
    setViewYear(target.getFullYear())
    setViewMonth(target.getMonth())
    commitDateTime(target.getFullYear(), target.getMonth(), target.getDate(), currentHour, currentMin)
  }

  const shiftMonth = (delta) => {
    const next = new Date(viewYear, viewMonth + delta, 1)
    setViewYear(next.getFullYear())
    setViewMonth(next.getMonth())
  }

  const parsedDisplay = value ? new Date(value) : null
  const displayValue =
    parsedDisplay && !Number.isNaN(parsedDisplay.getTime())
      ? parsedDisplay.toLocaleString('zh-CN', {
          month: 'short',
          day: 'numeric',
          hour: '2-digit',
          minute: '2-digit',
          hour12: false,
        })
      : '未设置'

  return (
    <div className={`dtp-wrap ${fullWidth ? 'full-width' : ''}`} ref={wrapRef} style={fullWidth ? { width: '100%' } : undefined}>
      <button
        type="button"
        className={`dtp-trigger ${value ? 'has-value' : ''} ${fullWidth ? 'full-width' : ''}`}
        onClick={() => {
          const base = value ? new Date(value) : new Date()
          setViewYear(base.getFullYear())
          setViewMonth(base.getMonth())
          setOpen((prev) => !prev)
        }}
      >
        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
          <svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" strokeWidth="2.1" strokeLinecap="round" strokeLinejoin="round">
            <rect x="3" y="4" width="18" height="18" rx="2" ry="2" />
            <line x1="16" y1="2" x2="16" y2="6" />
            <line x1="8" y1="2" x2="8" y2="6" />
            <line x1="3" y1="10" x2="21" y2="10" />
          </svg>
          <span>{label ? `${label} · ` : ''}{displayValue}</span>
        </span>
        {value && (
          <span
            className="dtp-clear"
            title="清除时间"
            onClick={(e) => {
              e.stopPropagation()
              onChange('')
            }}
          >
            <svg viewBox="0 0 24 24" width="10" height="10" fill="none" stroke="currentColor" strokeWidth="2.5" strokeLinecap="round">
              <line x1="18" y1="6" x2="6" y2="18" />
              <line x1="6" y1="6" x2="18" y2="18" />
            </svg>
          </span>
        )}
      </button>

      {open && (
        <div className="dtp-popover" onClick={(e) => e.stopPropagation()}>
          {presets.length > 0 && (
            <div className="dtp-presets">
              {presets.map((p) => (
                <button
                  key={p.label}
                  type="button"
                  className="chip-btn"
                  onClick={() => {
                    const nextVal = p.getValue()
                    if (nextVal) {
                      onChange(nextVal)
                      const d = new Date(nextVal)
                      setViewYear(d.getFullYear())
                      setViewMonth(d.getMonth())
                    }
                  }}
                >
                  {p.label}
                </button>
              ))}
            </div>
          )}

          <div className="dtp-cal-header">
            <button type="button" className="dtp-cal-nav" onClick={() => shiftMonth(-1)}>‹</button>
            <span>{viewYear}年 {viewMonth + 1}月</span>
            <button type="button" className="dtp-cal-nav" onClick={() => shiftMonth(1)}>›</button>
          </div>

          <div className="dtp-weekdays">
            {WEEKDAYS.map((w) => (
              <span key={w}>{w}</span>
            ))}
          </div>

          <div className="dtp-days-grid">
            {cells.map((cell, idx) => {
              const cellDate = new Date(viewYear, viewMonth + cell.offset, cell.day)
              const isToday =
                cellDate.getFullYear() === today.getFullYear() &&
                cellDate.getMonth() === today.getMonth() &&
                cellDate.getDate() === today.getDate()
              const isSelected =
                selectedDate &&
                cellDate.getFullYear() === selectedDate.getFullYear() &&
                cellDate.getMonth() === selectedDate.getMonth() &&
                cellDate.getDate() === selectedDate.getDate()

              return (
                <button
                  key={idx}
                  type="button"
                  className={`dtp-day ${cell.offset !== 0 ? 'muted' : ''} ${isToday ? 'today' : ''} ${isSelected ? 'selected' : ''}`}
                  onClick={() => handleDayClick(cell)}
                >
                  {cell.day}
                </button>
              )
            })}
          </div>

          <div className="dtp-time-row">
            <div className="dtp-time-selects">
              <select
                className="dtp-time-select"
                value={currentHour}
                onChange={(e) => {
                  const base = selectedDate || new Date(viewYear, viewMonth, today.getDate())
                  commitDateTime(base.getFullYear(), base.getMonth(), base.getDate(), e.target.value, currentMin)
                }}
              >
                {HOURS.map((h) => (
                  <option key={h} value={h}>{h}时</option>
                ))}
              </select>
              <span>:</span>
              <select
                className="dtp-time-select"
                value={currentMin}
                onChange={(e) => {
                  const base = selectedDate || new Date(viewYear, viewMonth, today.getDate())
                  commitDateTime(base.getFullYear(), base.getMonth(), base.getDate(), currentHour, e.target.value)
                }}
              >
                {minuteOptions.map((m) => (
                  <option key={m} value={m}>{m}分</option>
                ))}
              </select>
            </div>
            <button type="button" className="dtp-done-btn" onClick={() => setOpen(false)}>
              确定
            </button>
          </div>
        </div>
      )}
    </div>
  )
}

function App() {
  // ---------- 1. 核心数据与导航状态 ----------
  const [projects, setProjects] = useState([])
  const [tasks, setTasks] = useState([])
  const [activeProjectId, setActiveProjectId] = useState('ALL')
  const [activePage, setActivePage] = useState(() => getPageFromPath(window.location.pathname))

  /** 切换功能页面并同步更新浏览器地址栏（不刷新页面） */
  const navigateTo = (page, path) => {
    setActivePage(page)
    if (path && window.location.pathname !== path) {
      window.history.pushState({}, '', path)
    }
  }

  /** 监听浏览器前进/后退按钮，保持页面视图与 URL 同步 */
  useEffect(() => {
    const onPopState = () => {
      setActivePage(getPageFromPath(window.location.pathname))
    }
    window.addEventListener('popstate', onPopState)
    return () => window.removeEventListener('popstate', onPopState)
  }, [])
  // ---------- 2. 表单、AI 与界面交互状态 ----------
  const [newProjectName, setNewProjectName] = useState('')
  const [newTitle, setNewTitle] = useState('')
  const [newDescription, setNewDescription] = useState('')
  const [newProjectForTask, setNewProjectForTask] = useState('')
  const [newDueDate, setNewDueDate] = useState('')
  const [newWechatRemindAt, setNewWechatRemindAt] = useState('')

  const [reminderConfig, setReminderConfig] = useState({ wechatConfigured: false, wechatProvider: 'pushplus' })
  const [aiStatus, setAiStatus] = useState({ configured: false, model: 'qwen3.8-flash' })
  const [briefingConfig, setBriefingConfig] = useState({ enabled: false, time: '08:30', city: '', cloudReady: false })
  const [briefingPreview, setBriefingPreview] = useState('')
  const [briefingLoading, setBriefingLoading] = useState(false)
  const [briefingSaving, setBriefingSaving] = useState(false)
  const [homeAiPrompt, setHomeAiPrompt] = useState('')
  const [homeImageDataUrl, setHomeImageDataUrl] = useState('')
  const [homeImageName, setHomeImageName] = useState('')
  const [pendingParsedTasks, setPendingParsedTasks] = useState([])
  const [confirmingTasks, setConfirmingTasks] = useState(false)
  const [aiLoading, setAiLoading] = useState(false)
  const [aiBreakdownLoading, setAiBreakdownLoading] = useState(false)
  const [searchQuery, setSearchQuery] = useState('')
  const [urgencyFilter, setUrgencyFilter] = useState('all')
  const [theme, setTheme] = useState(() => localStorage.getItem('actiduo-theme') || 'light')

  const [drawerTask, setDrawerTask] = useState(null)
  const [editingProject, setEditingProject] = useState(null)
  const [trashOpen, setTrashOpen] = useState(false)
  const [trashLoading, setTrashLoading] = useState(false)
  const [trashData, setTrashData] = useState({ projects: [], tasks: [] })
  const [butlerOpen, setButlerOpen] = useState(false)
  const [butlerInitialTab, setButlerInitialTab] = useState('chat')
  const [pendingActionCount, setPendingActionCount] = useState(0)
  const [butlerSending, setButlerSending] = useState(false)
  const [butlerUnread, setButlerUnread] = useState(false)
  const [controlMenuOpen, setControlMenuOpen] = useState(false)
  const [importingBackup, setImportingBackup] = useState(false)
  const [authState, setAuthState] = useState({
    checked: false,
    authRequired: false,
    authenticated: false,
    reason: '',
  })
  const [draggingTaskId, setDraggingTaskId] = useState(null)
  const [dragOverCol, setDragOverCol] = useState(null)

  // 月度日历视图状态（用于时间轴页快速查看整月排期与空闲日）
  const [calYear, setCalYear] = useState(() => new Date().getFullYear())
  const [calMonth, setCalMonth] = useState(() => new Date().getMonth())
  const [selectedCalDate, setSelectedCalDate] = useState(null)
  const [showMonthPicker, setShowMonthPicker] = useState(false)

  const [toast, setToast] = useState('')
  const [toastAction, setToastAction] = useState(null)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [nowMs, setNowMs] = useState(() => Date.now())

  const searchInputRef = useRef(null)
  const newTaskInputRef = useRef(null)
  const homeImageInputRef = useRef(null)
  const backupImportInputRef = useRef(null)
  const controlMenuRef = useRef(null)
  const toastTimerRef = useRef(null)

  /** 弹出底部轻提示（支持可选点击回调，3.6 秒后自动消失） */
  const showToast = useCallback((msg, onClickAction = null) => {
    setToast(msg)
    setToastAction(() => onClickAction)
    if (toastTimerRef.current) clearTimeout(toastTimerRef.current)
    toastTimerRef.current = setTimeout(() => {
      setToast((cur) => (cur === msg ? '' : cur))
      setToastAction(null)
    }, onClickAction ? 4800 : 3200)
  }, [])

  /** 持久化深浅色主题到 localStorage */
  useEffect(() => {
    localStorage.setItem('actiduo-theme', theme)
  }, [theme])

  /** 每 30 秒刷新一次当前时间戳，自动更新“已发送/即将到期/已逾期”状态 */
  useEffect(() => {
    const timer = setInterval(() => setNowMs(Date.now()), 30_000)
    return () => clearInterval(timer)
  }, [])

  /** 注册全局快捷键：⌘K/Ctrl+K 搜索，⌘J/Ctrl+J 开关管家抽屉，N 新建任务，Esc 关闭浮层与弹窗 */
  useEffect(() => {
    const onKeyDown = (e) => {
      const tag = document.activeElement?.tagName
      const typing = tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT'
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault()
        searchInputRef.current?.focus()
      } else if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'j') {
        e.preventDefault()
        setButlerInitialTab('chat')
        setButlerOpen((prev) => {
          if (!prev) setButlerUnread(false)
          return !prev
        })
      } else if (!typing && e.key.toLowerCase() === 'n') {
        e.preventDefault()
        newTaskInputRef.current?.focus()
      } else if (e.key === 'Escape') {
        setDrawerTask(null)
        setEditingProject(null)
        setTrashOpen(false)
        setButlerOpen(false)
        setControlMenuOpen(false)
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [])

  /** 点击快捷控制菜单外部时自动收起 */
  useEffect(() => {
    if (!controlMenuOpen) return
    const handleOutsideClick = (e) => {
      if (controlMenuRef.current && !controlMenuRef.current.contains(e.target)) {
        setControlMenuOpen(false)
      }
    }
    document.addEventListener('mousedown', handleOutsideClick)
    return () => document.removeEventListener('mousedown', handleOutsideClick)
  }, [controlMenuOpen])

  /** 仅刷新活跃项目与任务列表（用于恢复、导入备份后同步） */
  const refreshActiveLists = useCallback(async () => {
    const [projRes, taskRes] = await Promise.all([apiFetch('/projects'), apiFetch('/tasks')])
    if (!projRes.ok || !taskRes.ok) {
      if (projRes.status === 401 || taskRes.status === 401) return
      throw new Error('同步项目与任务列表失败')
    }
    const projData = await projRes.json()
    const taskData = await taskRes.json()
    setProjects(projData)
    setTasks(taskData)
    setNewProjectForTask((prev) => {
      if (prev && projData.some((p) => String(p.id) === String(prev))) return prev
      return projData.length > 0 ? String(projData[0].id) : ''
    })
  }, [])

  /** 并行拉取完整工作区数据 */
  const loadWorkspaceData = useCallback(async () => {
    setError('')
    setLoading(true)
    try {
      const [projRes, taskRes, cfgRes, aiRes, briefRes, pendingRes] = await Promise.all([
        apiFetch('/projects'),
        apiFetch('/tasks'),
        apiFetch('/tasks/reminder-config'),
        apiFetch('/ai/status'),
        apiFetch('/ai/briefing/config'),
        apiFetch('/agent/actions/pending'),
      ])
      if (projRes.status === 401 || taskRes.status === 401) {
        return
      }
      if (!projRes.ok || !taskRes.ok) throw new Error('加载数据失败，请确认后端已启动')
      const projData = await projRes.json()
      const taskData = await taskRes.json()
      if (cfgRes.ok) setReminderConfig(await cfgRes.json())
      if (aiRes.ok) setAiStatus(await aiRes.json())
      if (briefRes.ok) setBriefingConfig(await briefRes.json())
      if (pendingRes.ok) {
        const pendingData = await pendingRes.json()
        setPendingActionCount(Array.isArray(pendingData) ? pendingData.length : 0)
      }
      setProjects(projData)
      setTasks(taskData)
      if (projData.length > 0) setNewProjectForTask(String(projData[0].id))
    } catch (err) {
      setError(err.message)
    } finally {
      setLoading(false)
    }
  }, [])

  /** 注册全局 401 锁定处理函数 */
  useEffect(() => {
    setUnauthorizedHandler(() => {
      setDrawerTask(null)
      setEditingProject(null)
      setTrashOpen(false)
      setButlerOpen(false)
      setLoading(false)
      setAuthState({
        checked: true,
        authRequired: true,
        authenticated: false,
        reason: '访问口令已失效或未通过验证，请重新解锁',
      })
    })
    return () => setUnauthorizedHandler(null)
  }, [])

  /** 页面首次挂载时先检查 /api/auth/status，免密时零打扰直接进入工作区 */
  useEffect(() => {
    let active = true
    const bootstrap = async () => {
      try {
        const res = await apiFetch('/auth/status', { skipAuthLock: true })
        if (!active) return
        if (res.ok) {
          const data = await res.json()
          const authRequired = Boolean(data.authRequired)
          const authenticated = !authRequired || Boolean(data.authenticated)
          setAuthState({ checked: true, authRequired, authenticated, reason: '' })
          if (authenticated) {
            await loadWorkspaceData()
          } else {
            setLoading(false)
          }
          return
        }
      } catch {
        // 回退至直接加载数据，让统一错误提示接管
      }
      if (!active) return
      setAuthState({ checked: true, authRequired: false, authenticated: true, reason: '' })
      await loadWorkspaceData()
    }
    bootstrap()
    return () => {
      active = false
    }
  }, [loadWorkspaceData])

  /** 校验访问口令并解锁工作区 */
  const handleVerifyAccessToken = async (token) => {
    const res = await apiFetch('/auth/verify', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ token }),
      skipAuthLock: true,
    })
    if (!res.ok) return false
    const data = await res.json().catch(() => ({}))
    if (!data.valid) return false
    setStoredAccessToken(token)
    setAuthState({ checked: true, authRequired: true, authenticated: true, reason: '' })
    await loadWorkspaceData()
    return true
  }

  /** 手动锁定工作区（清除本地保存的口令并返回锁屏页） */
  const handleLockWorkspace = () => {
    clearStoredAccessToken()
    setDrawerTask(null)
    setEditingProject(null)
    setTrashOpen(false)
    setButlerOpen(false)
    setAuthState({ checked: true, authRequired: true, authenticated: false, reason: '' })
  }

  /** 打开全局管家抽屉（支持直达对话流或记忆库，同时清除未读提示） */
  const openButlerDrawer = useCallback((tab = 'chat') => {
    setButlerInitialTab(tab)
    setButlerUnread(false)
    setButlerOpen(true)
  }, [])

  /** 管家后台回复完成且抽屉处于关闭状态时的提醒处理 */
  const handleButlerBackgroundReply = useCallback(
    ({ pendingCount = 0 } = {}) => {
      setButlerUnread(true)
      const notice =
        pendingCount > 0
          ? `AI 管家已生成回复（${pendingCount} 项待确认提案）· 点击查看`
          : 'AI 管家已生成回复 · 点击查看'
      showToast(notice, () => openButlerDrawer('chat'))
    },
    [openButlerDrawer, showToast]
  )

  // ---------- 2.5 派生计算数据（按项目、搜索词、时间轴分组过滤） ----------

  /** 项目 ID -> 项目对象的快速查找表 */
  const projectMap = useMemo(() => {
    const m = new Map()
    projects.forEach((p) => m.set(p.id, p))
    return m
  }, [projects])

  const activeProject = activeProjectId === 'ALL' ? null : projectMap.get(activeProjectId)

  /** 当前选中项目范围内的任务（全部项目或单一项目） */
  const scopedTasks = useMemo(
    () => (activeProjectId === 'ALL' ? tasks : tasks.filter((t) => t.projectId === activeProjectId)),
    [tasks, activeProjectId]
  )

  /** 叠加搜索关键词与紧急度筛选后的最终任务列表 */
  const filteredTasks = useMemo(() => {
    const q = searchQuery.trim().toLowerCase()
    return scopedTasks.filter((t) => {
      if (q && !t.title.toLowerCase().includes(q)) return false
      if (urgencyFilter === 'all') return true
      const type = getDueStatus(t.dueDate, t.status, nowMs).type
      if (urgencyFilter === 'urgent') return type === 'overdue' || type === 'soon'
      if (urgencyFilter === 'overdue') return type === 'overdue'
      return true
    })
  }, [scopedTasks, searchQuery, urgencyFilter, nowMs])

  /** 统计当前范围内已逾期或 24 小时内到期的未完成任务数量 */
  const urgentCount = useMemo(
    () =>
      scopedTasks.filter((t) => {
        const type = getDueStatus(t.dueDate, t.status, nowMs).type
        return type === 'overdue' || type === 'soon'
      }).length,
    [scopedTasks, nowMs]
  )

  const doneCount = useMemo(() => scopedTasks.filter((t) => t.status === 'DONE').length, [scopedTasks])
  const progressPct = scopedTasks.length > 0 ? Math.round((doneCount / scopedTasks.length) * 100) : 0
  const pendingTasksCount = useMemo(() => tasks.filter((t) => t.status !== 'DONE').length, [tasks])

  /** 过滤出所有“未完成、已成功云端预约且提醒时间尚未到达”的任务，按时间升序排列 */
  const armedReminders = useMemo(
    () =>
      tasks
        .filter(
          (t) =>
            t.status !== 'DONE' &&
            t.wechatRemindStatus === 'SCHEDULED' &&
            t.wechatRemindAt &&
            new Date(t.wechatRemindAt).getTime() > nowMs
        )
        .sort((a, b) => new Date(a.wechatRemindAt).getTime() - new Date(b.wechatRemindAt).getTime()),
    [tasks, nowMs]
  )

  /** 最近即将触发的一条云端提醒（用于首页 Bento 倒计时展示） */
  const nextReminder = useMemo(() => armedReminders[0] || null, [armedReminders])

  /** 按“已逾期 / 今天 / 7天内 / 1个月内 / 1个月后 / 未设时间”对任务分组（供时间轴页展示） */
  const timelineGroups = useMemo(() => {
    const todayEnd = new Date(nowMs)
    todayEnd.setHours(23, 59, 59, 999)
    const sevenDaysEnd = new Date(todayEnd.getTime() + 7 * 24 * 60 * 60 * 1000)
    const thirtyDaysEnd = new Date(todayEnd.getTime() + 30 * 24 * 60 * 60 * 1000)

    const groups = [
      { key: 'overdue', title: '已逾期', hint: '需要立即处理', dotClass: 'tl-dot-overdue', items: [] },
      { key: 'today', title: '今天', hint: '今日内到期或提醒', dotClass: 'tl-dot-today', items: [] },
      { key: 'week', title: '7 天内', hint: '未来一周排期', dotClass: 'tl-dot-week', items: [] },
      { key: 'month', title: '1 个月内', hint: '8 ~ 30 天内', dotClass: 'tl-dot-month', items: [] },
      { key: 'later', title: '1 个月后', hint: '远期规划', dotClass: 'tl-dot-later', items: [] },
      { key: 'none', title: '未设时间', hint: '暂无日期安排', dotClass: 'tl-dot-none', items: [] },
    ]

    const sorted = [...filteredTasks]
      .filter((t) => t.status !== 'DONE')
      .sort((a, b) => {
        const ta = a.dueDate || a.wechatRemindAt || '9999'
        const tb = b.dueDate || b.wechatRemindAt || '9999'
        return ta.localeCompare(tb)
      })

    sorted.forEach((task) => {
      const refStr = task.dueDate || task.wechatRemindAt
      if (!refStr) {
        groups[5].items.push(task)
        return
      }
      const ms = new Date(refStr).getTime()
      if (ms < nowMs) groups[0].items.push(task)
      else if (ms <= todayEnd.getTime()) groups[1].items.push(task)
      else if (ms <= sevenDaysEnd.getTime()) groups[2].items.push(task)
      else if (ms <= thirtyDaysEnd.getTime()) groups[3].items.push(task)
      else groups[4].items.push(task)
    })

    return groups.filter((g) => g.items.length > 0)
  }, [filteredTasks, nowMs])

  /** 按“YYYY-MM-DD”聚合未完成且有截止日期的任务（供月度日历表标记与筛选） */
  const calendarTasksByDate = useMemo(() => {
    const map = new Map()
    filteredTasks.forEach((task) => {
      if (task.status === 'DONE' || !task.dueDate) return
      const key = task.dueDate.slice(0, 10)
      if (!map.has(key)) map.set(key, [])
      map.get(key).push(task)
    })
    map.forEach((list) => list.sort((a, b) => (a.dueDate || '').localeCompare(b.dueDate || '')))
    return map
  }, [filteredTasks])

  /** 生成当前选中年份/月份的真实月历网格（周一 ~ 周日） */
  const calendarCells = useMemo(() => {
    const firstDayJs = new Date(calYear, calMonth, 1).getDay()
    const leadingBlanks = (firstDayJs + 6) % 7 // 周一=0 .. 周日=6
    const daysInMonth = new Date(calYear, calMonth + 1, 0).getDate()
    const cells = []
    for (let i = 0; i < leadingBlanks; i += 1) {
      cells.push(null)
    }
    const yStr = String(calYear)
    const mStr = String(calMonth + 1).padStart(2, '0')
    for (let d = 1; d <= daysInMonth; d += 1) {
      const dStr = String(d).padStart(2, '0')
      cells.push({ day: d, dateKey: `${yStr}-${mStr}-${dStr}` })
    }
    return cells
  }, [calYear, calMonth])

  const todayDateKey = useMemo(() => {
    const d = new Date(nowMs)
    return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
  }, [nowMs])

  const todayDueCount = useMemo(
    () =>
      tasks.filter((t) => t.status !== 'DONE' && t.dueDate && t.dueDate.slice(0, 10) === todayDateKey).length,
    [tasks, todayDateKey]
  )

  const pushChannelStatusText = useMemo(() => {
    if (reminderConfig.wechatConfigured && reminderConfig.barkConfigured) return '微信 · Bark 双通道就绪'
    if (reminderConfig.wechatConfigured) return '微信推送就绪'
    if (reminderConfig.barkConfigured) return 'Bark 推送就绪'
    return '推送通道待配置'
  }, [reminderConfig])

  /** 直接通过 DOM 更新卡片悬停聚光灯坐标，避免触发 React 重渲染 */
  const handleSpotlightMove = (e) => {
    const rect = e.currentTarget.getBoundingClientRect()
    e.currentTarget.style.setProperty('--spot-x', `${e.clientX - rect.left}px`)
    e.currentTarget.style.setProperty('--spot-y', `${e.clientY - rect.top}px`)
  }

  const shiftCalendarMonth = (delta) => {
    const next = new Date(calYear, calMonth + delta, 1)
    setCalYear(next.getFullYear())
    setCalMonth(next.getMonth())
    setShowMonthPicker(false)
  }

  const jumpCalendarToday = () => {
    const now = new Date()
    setCalYear(now.getFullYear())
    setCalMonth(now.getMonth())
    setSelectedCalDate(null)
    setShowMonthPicker(false)
  }

  const selectedDayTasks = useMemo(
    () => (selectedCalDate ? calendarTasksByDate.get(selectedCalDate) || [] : []),
    [selectedCalDate, calendarTasksByDate]
  )

  const formatDateWithWeekday = (dateKey) => {
    if (!dateKey) return ''
    const [y, m, d] = dateKey.split('-').map(Number)
    const wNames = ['星期天', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六']
    const wd = wNames[new Date(y, m - 1, d).getDay()]
    return `${dateKey} ${wd}`
  }

  // ---------- 3. 项目与任务 CRUD 操作 ----------

  /** 新建项目空间 */
  const handleAddProject = async (e) => {
    e.preventDefault()
    if (!newProjectName.trim()) return
    setError('')
    try {
      const icon = PROJECT_ICONS[projects.length % PROJECT_ICONS.length]
      const res = await apiFetch('/projects', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ name: newProjectName.trim(), icon }),
      })
      if (!res.ok) throw new Error('新建项目失败')
      const created = await res.json()
      setProjects((prev) => [...prev, created])
      setActiveProjectId(created.id)
      setNewProjectForTask(String(created.id))
      setNewProjectName('')
      showToast(`已创建项目「${created.name}」`)
    } catch (err) {
      setError(err.message)
    }
  }

  /** 更新项目名称与图标（PUT /api/projects/{id}） */
  const handleUpdateProject = async (projectId, payload) => {
    setError('')
    try {
      const res = await apiFetch(`/projects/${projectId}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      if (!res.ok) throw new Error('更新项目失败')
      const saved = await res.json()
      setProjects((prev) => prev.map((p) => (p.id === projectId ? saved : p)))
      showToast(`已更新项目「${saved.name}」`)
      return true
    } catch (err) {
      setError(err.message)
      return false
    }
  }

  /** 手动创建新任务（若设置了微信提醒时间，后端会同步向云端预约） */
  const handleAddTask = async (e) => {
    e.preventDefault()
    const targetProjectId = activeProjectId === 'ALL' ? Number(newProjectForTask || projects[0]?.id) : activeProjectId
    if (!newTitle.trim() || !targetProjectId) return
    setError('')
    try {
      const res = await apiFetch('/tasks', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          title: newTitle.trim(),
          description: newDescription || null,
          status: 'TODO',
          dueDate: newDueDate || null,
          wechatRemindAt: newWechatRemindAt || null,
          emailRemindAt: null,
          projectId: targetProjectId,
        }),
      })
      if (!res.ok) throw new Error('新增任务失败')
      const created = await res.json()
      setTasks((prev) => [...prev, created])
      setNewTitle('')
      setNewDescription('')
      setNewDueDate('')
      setNewWechatRemindAt('')
      if (created.wechatRemindStatus === 'SCHEDULED') {
        showToast('已创建任务，并预约 ActiDuo 云端提醒')
      } else {
        showToast('已创建新任务')
      }
    } catch (err) {
      setError(err.message)
    }
  }

  /** 通用任务更新函数（同步更新本地列表、详情弹窗与云端提醒） */
  const updateTaskRecord = async (taskId, payload, toastMsg) => {
    setError('')
    try {
      const res = await apiFetch(`/tasks/${taskId}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      if (!res.ok) throw new Error('更新任务失败')
      const saved = await res.json()
      setTasks((prev) => prev.map((t) => (t.id === taskId ? saved : t)))
      if (drawerTask?.id === taskId) setDrawerTask(saved)
      if (toastMsg) showToast(toastMsg)
      return saved
    } catch (err) {
      setError(err.message)
      return null
    }
  }

  /** 跨列流转任务状态（使用无损 PATCH /api/tasks/{id}，绝不覆盖未提交字段） */
  const moveTask = async (id, nextStatus) => {
    const task = tasks.find((t) => t.id === id)
    if (!task || task.status === nextStatus) return
    setError('')
    try {
      const res = await apiFetch(`/tasks/${id}`, {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ status: nextStatus }),
      })
      if (!res.ok) throw new Error('更新任务状态失败')
      const saved = await res.json()
      setTasks((prev) => prev.map((t) => (t.id === id ? saved : t)))
      if (drawerTask?.id === id) setDrawerTask(saved)
      if (nextStatus === 'DONE' && task.wechatRemindStatus === 'SCHEDULED') {
        showToast('任务已完成，已自动撤回云端提醒')
      } else if (saved.wechatRemindStatus === 'SCHEDULED' && task.status === 'DONE') {
        showToast('已重新激活任务并预约云端提醒')
      }
    } catch (err) {
      setError(err.message)
    }
  }

  /** 无损撤回云端提醒（DELETE /api/tasks/{id}/reminder，100% 保留原有 description 备注） */
  const cancelTaskReminder = async (id) => {
    setError('')
    try {
      const res = await apiFetch(`/tasks/${id}/reminder`, { method: 'DELETE' })
      if (!res.ok) throw new Error('撤回云端提醒失败')
      const saved = await res.json()
      setTasks((prev) => prev.map((t) => (t.id === id ? saved : t)))
      if (drawerTask?.id === id) setDrawerTask(saved)
      showToast('已撤回该云端提醒')
    } catch (err) {
      setError(err.message)
    }
  }

  /** 软删除任务（移入回收站，后端同步撤回云端提醒） */
  const deleteTask = async (id) => {
    setError('')
    try {
      const res = await apiFetch(`/tasks/${id}`, { method: 'DELETE' })
      if (!res.ok) throw new Error('移入回收站失败')
      setTasks((prev) => prev.filter((t) => t.id !== id))
      if (drawerTask?.id === id) setDrawerTask(null)
      showToast('任务已移入回收站，可随时找回')
    } catch (err) {
      setError(err.message)
    }
  }

  /** 软删除项目（移入回收站） */
  const handleDeleteProject = async (id) => {
    const proj = projectMap.get(id)
    if (!proj) return
    if (!window.confirm(`确定将项目「${proj.name}」及其任务移入回收站吗？后续可在回收站恢复。`)) return
    setError('')
    try {
      const res = await apiFetch(`/projects/${id}`, { method: 'DELETE' })
      if (!res.ok) throw new Error('移入回收站失败')
      const remaining = projects.filter((p) => p.id !== id)
      setProjects(remaining)
      setTasks((prev) => prev.filter((t) => t.projectId !== id))
      if (activeProjectId === id) setActiveProjectId('ALL')
      showToast(`已将项目「${proj.name}」移入回收站`)
    } catch (err) {
      setError(err.message)
    }
  }

  // ---------- 3.5 回收站（Trash）操作 ----------

  const loadTrash = async () => {
    setTrashLoading(true)
    try {
      const res = await apiFetch('/trash')
      if (!res.ok) {
        if (res.status === 401) return
        throw new Error('加载回收站失败')
      }
      const data = await res.json()
      setTrashData({
        projects: Array.isArray(data.projects) ? data.projects : [],
        tasks: Array.isArray(data.tasks) ? data.tasks : [],
      })
    } catch (err) {
      setError(err.message)
    } finally {
      setTrashLoading(false)
    }
  }

  const openTrashModal = () => {
    setTrashOpen(true)
    loadTrash()
  }

  const handleRestoreProject = async (proj) => {
    setError('')
    try {
      const res = await apiFetch(`/projects/${proj.id}/restore`, { method: 'POST' })
      if (!res.ok) throw new Error('恢复项目失败')
      await Promise.all([refreshActiveLists(), loadTrash()])
      showToast(`已恢复项目「${proj.name}」`)
    } catch (err) {
      setError(err.message)
    }
  }

  const handlePermanentDeleteProject = async (proj) => {
    setError('')
    try {
      const res = await apiFetch(`/projects/${proj.id}/permanent`, { method: 'DELETE' })
      if (!res.ok) throw new Error('永久删除项目失败')
      await loadTrash()
      showToast(`已永久删除项目「${proj.name}」`)
    } catch (err) {
      setError(err.message)
    }
  }

  const handleRestoreTask = async (task) => {
    setError('')
    try {
      const res = await apiFetch(`/tasks/${task.id}/restore`, { method: 'POST' })
      if (!res.ok) throw new Error('恢复任务失败')
      await Promise.all([refreshActiveLists(), loadTrash()])
      showToast(`已恢复任务「${task.title}」`)
    } catch (err) {
      setError(err.message)
    }
  }

  const handlePermanentDeleteTask = async (task) => {
    setError('')
    try {
      const res = await apiFetch(`/tasks/${task.id}/permanent`, { method: 'DELETE' })
      if (!res.ok) throw new Error('永久删除任务失败')
      await loadTrash()
      showToast(`已永久删除任务「${task.title}」`)
    } catch (err) {
      setError(err.message)
    }
  }

  // ---------- 4. AI 助手、拍照识图与数据备份 ----------

  /** 浏览器本地将照片等比压缩至最大 1280px JPEG Base64（不占云端存储、加快移动端上传） */
  const compressImageFile = (file) =>
    new Promise((resolve, reject) => {
      if (!file || !file.type.startsWith('image/')) {
        reject(new Error('请选择有效的图片文件'))
        return
      }
      const reader = new FileReader()
      reader.onerror = () => reject(new Error('读取图片失败'))
      reader.onload = () => {
        const img = new Image()
        img.onerror = () => reject(new Error('无法解码该图片格式'))
        img.onload = () => {
          const maxEdge = 1280
          let { width, height } = img
          if (width > maxEdge || height > maxEdge) {
            if (width >= height) {
              height = Math.round((height * maxEdge) / width)
              width = maxEdge
            } else {
              width = Math.round((width * maxEdge) / height)
              height = maxEdge
            }
          }
          const canvas = document.createElement('canvas')
          canvas.width = width
          canvas.height = height
          const ctx = canvas.getContext('2d')
          ctx.drawImage(img, 0, 0, width, height)
          resolve(canvas.toDataURL('image/jpeg', 0.84))
        }
        img.src = reader.result
      }
      reader.readAsDataURL(file)
    })

  const handleSelectHomeImage = async (file) => {
    if (!file) return
    setError('')
    try {
      const dataUrl = await compressImageFile(file)
      setHomeImageDataUrl(dataUrl)
      setHomeImageName(file.name || '已选图片')
    } catch (err) {
      setError(err.message)
    }
  }

  const handleHomePaste = (e) => {
    const items = e.clipboardData?.items
    if (!items) return
    for (const item of items) {
      if (item.type && item.type.startsWith('image/')) {
        const file = item.getAsFile()
        if (file) {
          e.preventDefault()
          handleSelectHomeImage(file)
          showToast('已粘贴截图，点击解析即可提取日程')
          break
        }
      }
    }
  }

  /** 第一步：解析文字或照片（电影票/车票/预约单等），展开可编辑确认预览卡 */
  const handleHomeAiCreate = async (e) => {
    e.preventDefault()
    if (!homeAiPrompt.trim() && !homeImageDataUrl) return
    setError('')
    setAiLoading(true)
    try {
      const payload = {}
      if (homeAiPrompt.trim()) payload.prompt = homeAiPrompt.trim()
      if (homeImageDataUrl) payload.image = homeImageDataUrl

      const parseRes = await apiFetch('/ai/parse-task', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      const data = await parseRes.json()
      if (!parseRes.ok) throw new Error(data.error || 'AI 解析失败')

      const parsedList = Array.isArray(data.tasks) ? data.tasks : [data]
      if (parsedList.length === 0) throw new Error('未能识别出有效任务，请补充说明或换一张清晰图片')

      const defaultProjId = projects[0]?.id || ''
      const drafts = parsedList.map((item, idx) => ({
        _uid: `${Date.now()}-${idx}`,
        title: item.title || homeAiPrompt.trim() || '新日程',
        description: item.description || '',
        dueDate: item.dueDate || '',
        wechatRemindAt: item.wechatRemindAt || '',
        projectId: item.projectId || defaultProjId,
      }))
      setPendingParsedTasks(drafts)
    } catch (err) {
      setError(err.message)
    } finally {
      setAiLoading(false)
    }
  }

  const updatePendingTaskField = (uid, field, value) => {
    setPendingParsedTasks((prev) =>
      prev.map((item) => (item._uid === uid ? { ...item, [field]: value } : item))
    )
  }

  const removePendingTask = (uid) => {
    setPendingParsedTasks((prev) => prev.filter((item) => item._uid !== uid))
  }

  /** 第二步：确认预览卡修改无误后，正式批量写入看板并预约云端提醒 */
  const handleConfirmParsedTasks = async () => {
    if (pendingParsedTasks.length === 0) return
    setError('')
    setConfirmingTasks(true)
    try {
      const createdList = []
      for (const draft of pendingParsedTasks) {
        if (!draft.title.trim()) continue
        const targetProjectId = Number(draft.projectId) || projects[0]?.id
        if (!targetProjectId) throw new Error('请先在看板创建一个项目')

        const createRes = await apiFetch('/tasks', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            title: draft.title.trim(),
            description: draft.description.trim() || null,
            status: 'TODO',
            dueDate: draft.dueDate || null,
            wechatRemindAt: draft.wechatRemindAt || null,
            emailRemindAt: null,
            projectId: targetProjectId,
          }),
        })
        if (!createRes.ok) throw new Error('创建任务失败')
        createdList.push(await createRes.json())
      }

      if (createdList.length === 0) throw new Error('任务标题不能为空')
      setTasks((prev) => [...prev, ...createdList])
      setPendingParsedTasks([])
      setHomeAiPrompt('')
      setHomeImageDataUrl('')
      setHomeImageName('')

      const scheduledCount = createdList.filter((t) => t.wechatRemindStatus === 'SCHEDULED').length
      if (createdList.length === 1) {
        const only = createdList[0]
        showToast(
          only.wechatRemindStatus === 'SCHEDULED'
            ? `已创建「${only.title}」并排入云端提醒队列`
            : `已创建任务「${only.title}」`
        )
      } else {
        showToast(`已创建 ${createdList.length} 项任务（${scheduledCount} 项已预约云端提醒）`)
      }
    } catch (err) {
      setError(err.message)
    } finally {
      setConfirmingTasks(false)
    }
  }

  /** 详情弹窗内 AI 自动拆解大任务为可执行步骤 */
  const handleAiBreakdown = async () => {
    if (!drawerTask?.title?.trim()) return
    setError('')
    setAiBreakdownLoading(true)
    try {
      const res = await apiFetch('/ai/breakdown', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          title: drawerTask.title.trim(),
          description: drawerTask.description || '',
        }),
      })
      const data = await res.json()
      if (!res.ok) throw new Error(data.error || 'AI 拆解失败')
      setDrawerTask((prev) => ({
        ...prev,
        description: prev.description ? `${prev.description}\n\n${data.steps}` : data.steps,
      }))
      showToast('已生成执行步骤，点击「保存更改」即可同步到备注与提醒')
    } catch (err) {
      setError(err.message)
    } finally {
      setAiBreakdownLoading(false)
    }
  }

  /** 将全部项目与任务导出为本地 JSON 备份文件 */
  const handleExportBackup = () => {
    const payload = {
      exportedAt: new Date().toISOString(),
      projects,
      tasks,
    }
    const blob = new Blob([JSON.stringify(payload, null, 2)], { type: 'application/json' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `actiduo-backup-${new Date().toISOString().slice(0, 10)}.json`
    a.click()
    URL.revokeObjectURL(url)
    showToast('已导出全部项目与任务 JSON 备份')
  }

  /** 从本地 JSON 备份文件导入项目与任务（POST /api/backup/import） */
  const handleImportBackupFile = async (e) => {
    const file = e.target.files?.[0]
    e.target.value = ''
    if (!file) return
    setError('')
    setImportingBackup(true)
    try {
      const text = await file.text()
      let parsed
      try {
        parsed = JSON.parse(text)
      } catch {
        throw new Error('备份文件格式无效，请选择有效的 JSON 文件')
      }
      if (!parsed || typeof parsed !== 'object' || (!Array.isArray(parsed.projects) && !Array.isArray(parsed.tasks))) {
        throw new Error('JSON 备份缺少 projects 或 tasks 字段')
      }
      const res = await apiFetch('/backup/import', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          projects: Array.isArray(parsed.projects) ? parsed.projects : [],
          tasks: Array.isArray(parsed.tasks) ? parsed.tasks : [],
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok) throw new Error(data.error || '导入备份失败')
      await refreshActiveLists()
      showToast(`已导入 ${data.importedProjects ?? 0} 个项目、${data.importedTasks ?? 0} 项任务`)
    } catch (err) {
      setError(err.message)
    } finally {
      setImportingBackup(false)
    }
  }

  /** 保存每日 AI 早报开关、发送时间与天气城市（同步创建或撤回云端 Cron 调度） */
  const handleSaveBriefingConfig = async (nextEnabled, nextTime, nextCity) => {
    setError('')
    setBriefingSaving(true)
    try {
      const res = await apiFetch('/ai/briefing/config', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ enabled: nextEnabled, time: nextTime, city: nextCity || '' }),
      })
      const data = await res.json()
      if (!res.ok) throw new Error(data.error || '保存每日早报设置失败')
      setBriefingConfig(data)
      showToast(data.enabled ? `已开启每日 ${data.time} 云端 AI 管家早报` : '已关闭每日 AI 早报')
    } catch (err) {
      setError(err.message)
    } finally {
      setBriefingSaving(false)
    }
  }

  /** 立即生成今日 AI 管家早报预览，可选同时试发到微信 */
  const handleRunBriefingNow = async (sendToWechat) => {
    setError('')
    setBriefingLoading(true)
    try {
      const res = await apiFetch('/ai/briefing/run', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ sendToWechat, city: briefingConfig.city || '' }),
      })
      const data = await res.json()
      if (!res.ok) throw new Error(data.error || '生成早报失败')
      setBriefingPreview(data.content || '')
      if (sendToWechat) {
        showToast(data.sent ? '已生成今日早报并试发到微信' : '已生成预览，但微信试发失败，请检查配置')
      } else {
        showToast('已生成今日 AI 早报预览')
      }
    } catch (err) {
      setError(err.message)
    } finally {
      setBriefingLoading(false)
    }
  }

  const columns = [
    { key: 'TODO', label: '待办', dotClass: 'dot-todo' },
    { key: 'IN_PROGRESS', label: '进行中', dotClass: 'dot-progress' },
    { key: 'DONE', label: '已完成', dotClass: 'dot-done' },
  ]

  const ringRadius = 19
  const ringCircumference = 2 * Math.PI * ringRadius
  const ringOffset = ringCircumference * (1 - progressPct / 100)

  if (authState.checked && authState.authRequired && !authState.authenticated) {
    return (
      <LockScreen
        theme={theme}
        onToggleTheme={() => setTheme((prev) => (prev === 'light' ? 'dark' : 'light'))}
        onVerify={handleVerifyAccessToken}
        initialError={authState.reason}
      />
    )
  }

  if (loading || !authState.checked) {
    return (
      <div className="studio-shell" data-theme={theme}>
        <p className="status-msg">正在同步工作区...</p>
      </div>
    )
  }

  return (
    <div className="studio-shell" data-theme={theme}>
      <div className="app-shell-wrap">
        {/* 顶部悬浮导航栏 */}
        <header className="top-navbar">
          <div className="brand-logo" onClick={() => navigateTo('home', '/')}>
            <span className="brand-mark" style={{ padding: 0, overflow: 'hidden', background: '#111311' }}>
              <img
                src="/actiduo-icon.png"
                alt="ActiDuo"
                style={{ width: '100%', height: '100%', objectFit: 'cover', display: 'block' }}
              />
            </span>
            <span className="brand-name">ActiDuo</span>
          </div>

          <nav className="top-nav-tabs" aria-label="主导航">
            <button
              type="button"
              className={`top-nav-tab ${activePage === 'home' ? 'active' : ''}`}
              onClick={() => navigateTo('home', '/')}
            >
              主页
            </button>
            <button
              type="button"
              className={`top-nav-tab ${activePage === 'board' ? 'active' : ''}`}
              onClick={() => navigateTo('board', '/board')}
            >
              看板
            </button>
            <button
              type="button"
              className={`top-nav-tab ${activePage === 'timeline' ? 'active' : ''}`}
              onClick={() => navigateTo('timeline', '/timeline')}
            >
              时间轴
            </button>
            <button
              type="button"
              className={`top-nav-tab ${activePage === 'reminders' ? 'active' : ''}`}
              onClick={() => navigateTo('reminders', '/reminders')}
            >
              提醒中心
              {armedReminders.length > 0 && <span className="nav-count-badge">{armedReminders.length}</span>}
            </button>
            <button
              type="button"
              className={`top-nav-tab ${activePage === 'settings' ? 'active' : ''}`}
              onClick={() => navigateTo('settings', '/settings')}
            >
              设置
            </button>
          </nav>

          <div className="navbar-right">
            <button
              type="button"
              className={`butler-trigger-btn ${butlerOpen ? 'active' : ''} ${!butlerOpen && butlerSending ? 'thinking' : ''}`}
              onClick={() => {
                setControlMenuOpen(false)
                if (butlerOpen) setButlerOpen(false)
                else openButlerDrawer('chat')
              }}
              title="打开 AI 私人管家（⌘J / Ctrl+J）"
            >
              <svg className="butler-trigger-icon" viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                <path d="M12 3l1.9 5.8a2 2 0 0 0 1.3 1.3L21 12l-5.8 1.9a2 2 0 0 0-1.3 1.3L12 21l-1.9-5.8a2 2 0 0 0-1.3-1.3L3 12l5.8-1.9a2 2 0 0 0 1.3-1.3L12 3z" />
              </svg>
              <span className="butler-label-full">{!butlerOpen && butlerSending ? '思考中' : 'AI 管家'}</span>
              <span className="butler-label-short">{!butlerOpen && butlerSending ? '思考中' : '管家'}</span>
              {pendingActionCount > 0 ? (
                <span className="butler-pending-badge">{pendingActionCount}</span>
              ) : (
                !butlerOpen && butlerUnread && <span className="butler-unread-dot" aria-label="有未读回复" />
              )}
            </button>

            <div className="control-menu-wrap" ref={controlMenuRef}>
              <button
                type="button"
                className={`icon-btn control-menu-trigger ${controlMenuOpen ? 'open' : ''}`}
                aria-label="打开快捷控制菜单"
                aria-haspopup="menu"
                aria-expanded={controlMenuOpen}
                title="快捷控制"
                onClick={() => setControlMenuOpen((prev) => !prev)}
              >
                <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                  <line x1="4" y1="8" x2="20" y2="8" />
                  <circle cx="9" cy="8" r="2.2" fill="var(--bg-canvas)" />
                  <line x1="4" y1="16" x2="20" y2="16" />
                  <circle cx="15" cy="16" r="2.2" fill="var(--bg-canvas)" />
                </svg>
                <span
                  className={`control-status-dot ${reminderConfig.wechatConfigured ? 'ready' : 'warn'}`}
                  aria-hidden="true"
                />
              </button>

              {controlMenuOpen && (
                <div className="control-popover" role="menu" aria-label="快捷控制">
                  <button
                    type="button"
                    role="menuitem"
                    className="control-popover-item"
                    onClick={() => {
                      setControlMenuOpen(false)
                      navigateTo('reminders', '/reminders')
                    }}
                  >
                    <span className="control-item-icon" aria-hidden="true">
                      <span className={`radar-dot ${reminderConfig.wechatConfigured ? 'ready' : ''}`} />
                    </span>
                    <span className="control-item-copy">
                      <span className="control-item-title">
                        {reminderConfig.wechatConfigured ? '云端调度正常' : '待配置提醒'}
                      </span>
                      <span className="control-item-sub">查看定时提醒与每日早报</span>
                    </span>
                  </button>

                  <button
                    type="button"
                    role="menuitem"
                    className="control-popover-item"
                    onClick={() => {
                      setTheme((prev) => (prev === 'light' ? 'dark' : 'light'))
                      setControlMenuOpen(false)
                    }}
                  >
                    <span className="control-item-icon" aria-hidden="true">
                      {theme === 'light' ? (
                        <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                          <path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z" />
                        </svg>
                      ) : (
                        <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                          <circle cx="12" cy="12" r="5" />
                          <line x1="12" y1="1" x2="12" y2="3" />
                          <line x1="12" y1="21" x2="12" y2="23" />
                          <line x1="4.22" y1="4.22" x2="5.64" y2="5.64" />
                          <line x1="18.36" y1="18.36" x2="19.78" y2="19.78" />
                          <line x1="1" y1="12" x2="3" y2="12" />
                          <line x1="21" y1="12" x2="23" y2="12" />
                          <line x1="4.22" y1="19.78" x2="5.64" y2="18.36" />
                          <line x1="18.36" y1="5.64" x2="19.78" y2="4.22" />
                        </svg>
                      )}
                    </span>
                    <span className="control-item-copy">
                      <span className="control-item-title">外观主题</span>
                      <span className="control-item-sub">当前：{theme === 'light' ? '浅色主题' : '深色主题'}</span>
                    </span>
                    <span className="control-item-badge">{theme === 'light' ? '切深色' : '切浅色'}</span>
                  </button>

                  <button
                    type="button"
                    role="menuitem"
                    className="control-popover-item"
                    onClick={() => {
                      setControlMenuOpen(false)
                      openTrashModal()
                    }}
                  >
                    <span className="control-item-icon" aria-hidden="true">
                      <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                        <polyline points="3 6 5 6 21 6" />
                        <path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6" />
                        <path d="M10 11v6" />
                        <path d="M14 11v6" />
                        <path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2" />
                      </svg>
                    </span>
                    <span className="control-item-copy">
                      <span className="control-item-title">回收站</span>
                      <span className="control-item-sub">打开回收站恢复或清理</span>
                    </span>
                  </button>

                  {authState.authRequired && (
                    <>
                      <div className="control-popover-divider" />
                      <button
                        type="button"
                        role="menuitem"
                        className="control-popover-item danger"
                        onClick={() => {
                          setControlMenuOpen(false)
                          handleLockWorkspace()
                        }}
                      >
                        <span className="control-item-icon" aria-hidden="true">
                          <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                            <rect x="3" y="11" width="18" height="11" rx="2" ry="2" />
                            <path d="M7 11V7a5 5 0 0 1 10 0v4" />
                          </svg>
                        </span>
                        <span className="control-item-copy">
                          <span className="control-item-title">锁定工作区</span>
                          <span className="control-item-sub">退出当前会话并返回锁屏</span>
                        </span>
                      </button>
                    </>
                  )}
                </div>
              )}
            </div>
          </div>
        </header>

        <main className="studio-main">
          {(activePage === 'board' || activePage === 'timeline') && (
            <div className="project-pills-bar">
              <div
                className={`project-pill ${activeProjectId === 'ALL' ? 'active' : ''}`}
                onClick={() => setActiveProjectId('ALL')}
              >
                <span>✨</span>
                <span>全部项目</span>
                <span className="project-count">{tasks.filter((t) => t.status !== 'DONE').length}</span>
              </div>

              {projects.map((proj) => {
                const count = tasks.filter((t) => t.projectId === proj.id && t.status !== 'DONE').length
                return (
                  <div
                    key={proj.id}
                    className={`project-pill ${proj.id === activeProjectId ? 'active' : ''}`}
                    onClick={() => {
                      setActiveProjectId(proj.id)
                      setNewProjectForTask(String(proj.id))
                    }}
                  >
                    <span>{proj.icon}</span>
                    <span>{proj.name}</span>
                    {count > 0 && <span className="project-count">{count}</span>}
                    <button
                      type="button"
                      className="project-pill-edit"
                      title="编辑项目"
                      onClick={(e) => {
                        e.stopPropagation()
                        setEditingProject(proj)
                      }}
                    >
                      <svg viewBox="0 0 24 24" width="11" height="11" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
                        <path d="M12 20h9" />
                        <path d="M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4Z" />
                      </svg>
                    </button>
                    <button
                      type="button"
                      className="project-pill-delete"
                      title="移入回收站"
                      onClick={(e) => {
                        e.stopPropagation()
                        handleDeleteProject(proj.id)
                      }}
                    >
                      <svg viewBox="0 0 24 24" width="11" height="11" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round">
                        <line x1="18" y1="6" x2="6" y2="18" />
                        <line x1="6" y1="6" x2="18" y2="18" />
                      </svg>
                    </button>
                  </div>
                )
              })}

              <form onSubmit={handleAddProject} className="new-project-pill-form">
                <svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" strokeWidth="2.3" strokeLinecap="round">
                  <line x1="12" y1="5" x2="12" y2="19" />
                  <line x1="5" y1="12" x2="19" y2="12" />
                </svg>
                <input
                  type="text"
                  placeholder="新建项目，回车..."
                  value={newProjectName}
                  onChange={(e) => setNewProjectName(e.target.value)}
                />
              </form>
            </div>
          )}

          {error && <p className="status-msg error">出错了：{error}</p>}

          {activePage === 'reminders' ? (
            <div key="reminders" className="page-transition">
              <section className="briefing-card">
                <div className="briefing-header">
                  <div className="briefing-title-group">
                    <h3>☀️ 每日早报</h3>
                    <p>按设定时间从云端汇总当日天气与待办状态，离线定时推送。</p>
                  </div>
                  <span className={`wechat-badge ${briefingConfig.enabled ? 'scheduled' : 'cancelled'}`} style={{ marginBottom: 0 }}>
                    {briefingConfig.enabled ? `已启用 · 每日 ${briefingConfig.time}` : '未启用'}
                  </span>
                </div>

                <div className="briefing-controls">
                  <input
                    type="time"
                    className="briefing-time-input"
                    value={briefingConfig.time}
                    onChange={(e) => setBriefingConfig((prev) => ({ ...prev, time: e.target.value }))}
                  />
                  <input
                    type="text"
                    className="briefing-time-input"
                    style={{ width: 132, fontWeight: 500 }}
                    placeholder="城市（如：香港）"
                    value={briefingConfig.city || ''}
                    onChange={(e) => setBriefingConfig((prev) => ({ ...prev, city: e.target.value }))}
                  />
                  <button
                    type="button"
                    className="primary-btn"
                    disabled={briefingSaving}
                    onClick={() => handleSaveBriefingConfig(!briefingConfig.enabled, briefingConfig.time, briefingConfig.city)}
                  >
                    {briefingSaving
                      ? '同步中...'
                      : briefingConfig.enabled
                        ? '关闭每日早报'
                        : '开启每日早报'}
                  </button>
                  {briefingConfig.enabled && (
                    <button
                      type="button"
                      className="pill-action-btn primary-pill"
                      disabled={briefingSaving}
                      onClick={() => handleSaveBriefingConfig(true, briefingConfig.time, briefingConfig.city)}
                    >
                      保存时间与城市
                    </button>
                  )}
                  <button
                    type="button"
                    className="ai-btn"
                    disabled={briefingLoading}
                    onClick={() => handleRunBriefingNow(false)}
                  >
                    {briefingLoading ? '生成中...' : '生成预览'}
                  </button>
                  <button
                    type="button"
                    className="pill-action-btn"
                    disabled={briefingLoading}
                    onClick={() => handleRunBriefingNow(true)}
                  >
                    立即推送测试
                  </button>
                </div>

                {briefingPreview && <div className="briefing-preview-box">{briefingPreview}</div>}
              </section>

              <section className="timeline-section">
                <div className="timeline-section-header">
                  <span className="timeline-section-title">待发送队列</span>
                  <span className="column-badge">{armedReminders.length}</span>
                </div>
                {armedReminders.length === 0 ? (
                  <div className="empty-column-hint">暂无待发送的云端提醒，可在任务看板中为任务设置提醒时间</div>
                ) : (
                  <div className="timeline-items">
                    {armedReminders.map((task) => {
                      const proj = projectMap.get(task.projectId)
                      const wechatInfo = getWechatBadgeInfo(task, nowMs)
                      return (
                        <div key={task.id} className="timeline-row" onClick={() => setDrawerTask(task)}>
                          <div className="timeline-row-left">
                            <span className="status-dot dot-done" />
                            <span className="card-title" style={{ marginBottom: 0 }}>{task.title}</span>
                          </div>
                          <div className="timeline-row-right">
                            {proj && <span className="card-project-tag">{proj.icon} {proj.name}</span>}
                            {wechatInfo && <span className={`wechat-badge ${wechatInfo.className}`} style={{ marginBottom: 0 }}>{wechatInfo.label}</span>}
                            <button
                              type="button"
                              className="pill-action-btn"
                              onClick={(e) => {
                                e.stopPropagation()
                                cancelTaskReminder(task.id)
                              }}
                            >
                              撤回提醒
                            </button>
                          </div>
                        </div>
                      )
                    })}
                  </div>
                )}
              </section>

              <section className="timeline-section">
                <div className="timeline-section-header">
                  <span className="timeline-section-title">本地待入云队列（&gt;7天）</span>
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                    <button
                      type="button"
                      className="pill-action-btn primary-pill"
                      onClick={async () => {
                        try {
                          const res = await apiFetch('/tasks/sync-reminders', { method: 'POST' })
                          const data = await res.json()
                          const taskRes = await apiFetch('/tasks')
                          if (taskRes.ok) setTasks(await taskRes.json())
                          showToast(
                            data.promoted > 0
                              ? `已将 ${data.promoted} 条提醒推进至云端队列`
                              : '已检查完毕，暂无新进入 7 天窗口的提醒'
                          )
                        } catch {
                          setError('同步远期提醒失败')
                        }
                      }}
                    >
                      立即检查同步
                    </button>
                    <span className="column-badge">
                      {tasks.filter((t) => t.status !== 'DONE' && t.wechatRemindStatus === 'QUEUED_LOCAL').length}
                    </span>
                  </div>
                </div>
                {tasks.filter((t) => t.status !== 'DONE' && t.wechatRemindStatus === 'QUEUED_LOCAL').length === 0 ? (
                  <div className="empty-column-hint">暂无超过 7 天的远期排期</div>
                ) : (
                  <div className="timeline-items">
                    {tasks
                      .filter((t) => t.status !== 'DONE' && t.wechatRemindStatus === 'QUEUED_LOCAL')
                      .map((task) => {
                        const wechatInfo = getWechatBadgeInfo(task, nowMs)
                        return (
                          <div key={task.id} className="timeline-row" onClick={() => setDrawerTask(task)}>
                            <div className="timeline-row-left">
                              <span className="status-dot dot-progress" />
                              <span className="card-title" style={{ marginBottom: 0 }}>{task.title}</span>
                            </div>
                            <div className="timeline-row-right">
                              {wechatInfo && <span className={`wechat-badge ${wechatInfo.className}`} style={{ marginBottom: 0 }}>{wechatInfo.label}</span>}
                            </div>
                          </div>
                        )
                      })}
                  </div>
                )}
              </section>

              <section className="timeline-section">
                <div className="timeline-section-header">
                  <span className="timeline-section-title">已发送 / 已取消 / 过期记录</span>
                  <span className="column-badge">
                    {
                      tasks.filter(
                        (t) =>
                          t.wechatRemindAt &&
                          t.wechatRemindStatus !== 'QUEUED_LOCAL' &&
                          (t.wechatRemindStatus !== 'SCHEDULED' || new Date(t.wechatRemindAt).getTime() <= nowMs)
                      ).length
                    }
                  </span>
                </div>
                <div className="timeline-items">
                  {tasks
                    .filter(
                      (t) =>
                        t.wechatRemindAt &&
                        t.wechatRemindStatus !== 'QUEUED_LOCAL' &&
                        (t.wechatRemindStatus !== 'SCHEDULED' || new Date(t.wechatRemindAt).getTime() <= nowMs)
                    )
                    .map((task) => {
                      const wechatInfo = getWechatBadgeInfo(task, nowMs)
                      return (
                        <div key={task.id} className="timeline-row" onClick={() => setDrawerTask(task)}>
                          <div className="timeline-row-left">
                            <span className="card-title" style={{ marginBottom: 0 }}>{task.title}</span>
                          </div>
                          <div className="timeline-row-right">
                            {wechatInfo && <span className={`wechat-badge ${wechatInfo.className}`} style={{ marginBottom: 0 }}>{wechatInfo.label}</span>}
                          </div>
                        </div>
                      )
                    })}
                </div>
              </section>
            </div>
          ) : activePage === 'settings' ? (
            <div key="settings" className="page-transition settings-grid">
              <div className="settings-card">
                <h3>外观与偏好</h3>
                <p className="settings-desc">主题配置保存在当前浏览器，刷新后保持不变。</p>
                <div className="settings-kv">
                  <span>当前主题</span>
                  <button
                    type="button"
                    className="pill-action-btn primary-pill"
                    onClick={() => setTheme((prev) => (prev === 'light' ? 'dark' : 'light'))}
                  >
                    {theme === 'light' ? '浅色主题' : '深色主题'}
                  </button>
                </div>
                <div className="settings-kv">
                  <span>快捷键</span>
                  <span>N 新建 · ⌘K 搜索 · ⌘J 管家 · Esc 关闭</span>
                </div>
                <div className="settings-kv">
                  <span>管家记忆库</span>
                  <button type="button" className="pill-action-btn" onClick={() => openButlerDrawer('memories')}>
                    管理长期记忆
                  </button>
                </div>
                <div className="settings-kv">
                  <span>回收站</span>
                  <button type="button" className="pill-action-btn" onClick={openTrashModal}>
                    打开回收站
                  </button>
                </div>
                {authState.authRequired && (
                  <div className="settings-kv">
                    <span>访问口令保护</span>
                    <button type="button" className="pill-action-btn trash-danger-pill" onClick={handleLockWorkspace}>
                      锁定工作区
                    </button>
                  </div>
                )}
              </div>

              <div className="settings-card">
                <h3>推送通道与服务状态</h3>
                <p className="settings-desc">云端队列独立运行，设备离线或关闭页面后仍按时触发。</p>
                <div className="settings-kv">
                  <span>微信推送</span>
                  <span className={`wechat-badge ${reminderConfig.wechatConfigured ? 'scheduled' : 'pending-config'}`} style={{ marginBottom: 0 }}>
                    {reminderConfig.wechatConfigured ? '已就绪' : '未配置'}
                  </span>
                </div>
                <div className="settings-kv">
                  <span>Bark 推送（iOS）</span>
                  <span className={`wechat-badge ${reminderConfig.barkConfigured ? 'scheduled' : 'pending-config'}`} style={{ marginBottom: 0 }}>
                    {reminderConfig.barkConfigured ? '已就绪' : '未配置'}
                  </span>
                </div>
                <div className="settings-kv">
                  <span>多通道同步</span>
                  <span
                    className={`wechat-badge ${reminderConfig.wechatConfigured && reminderConfig.barkConfigured ? 'scheduled' : 'cancelled'}`}
                    style={{ marginBottom: 0 }}
                  >
                    {reminderConfig.wechatConfigured && reminderConfig.barkConfigured ? '微信 + Bark 并行' : '单通道'}
                  </span>
                </div>
                <div className="settings-kv">
                  <span>邮件推送</span>
                  <span className="wechat-badge cancelled" style={{ marginBottom: 0 }}>未接入</span>
                </div>
                <div className="settings-kv">
                  <span>AI 解析与早报</span>
                  <span className={`wechat-badge ${aiStatus.configured ? 'scheduled' : 'pending-config'}`} style={{ marginBottom: 0 }}>
                    {aiStatus.configured ? '已就绪' : '未配置'}
                  </span>
                </div>
                <div className="settings-kv">
                  <span>数据备份</span>
                  <div className="settings-btn-group">
                    <input
                      ref={backupImportInputRef}
                      type="file"
                      accept=".json,application/json"
                      style={{ display: 'none' }}
                      onChange={handleImportBackupFile}
                    />
                    <button
                      type="button"
                      className="pill-action-btn"
                      disabled={importingBackup}
                      onClick={() => backupImportInputRef.current?.click()}
                    >
                      {importingBackup ? '导入中...' : '导入 JSON'}
                    </button>
                    <button type="button" className="pill-action-btn primary-pill" onClick={handleExportBackup}>
                      导出 JSON
                    </button>
                  </div>
                </div>
              </div>
            </div>
          ) : activePage === 'home' ? (
            <div key="home" className="page-transition">
              <section className="home-hero">
                <div className="home-hero-top">
                  <div className="home-hero-copy">
                    <span className="home-hero-badge">ActiDuo Workspace</span>
                    <h2>快速录入日程，自动同步看板与提醒</h2>
                    <p>
                      输入事项、时间与备注，自动拆解建单并排入云端提醒，也可随时在看板中精细调整。
                    </p>
                  </div>
                  <button
                    type="button"
                    className="pill-action-btn primary-pill home-board-link"
                    onClick={() => navigateTo('board', '/board')}
                  >
                    打开看板 →
                  </button>
                </div>

                <form onSubmit={handleHomeAiCreate} className="home-ai-box">
                  <svg className="home-ai-leading-icon" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                    <path d="M12 3l1.9 5.8a2 2 0 0 0 1.3 1.3L21 12l-5.8 1.9a2 2 0 0 0-1.3 1.3L12 21l-1.9-5.8a2 2 0 0 0-1.3-1.3L3 12l5.8-1.9a2 2 0 0 0 1.3-1.3L12 3z" />
                  </svg>
                  <input
                    type="text"
                    className="home-ai-input"
                    placeholder={homeImageDataUrl ? '可补充一句说明（如：提前 1.5 小时提醒），或直接点右侧解析...' : '输入日程或粘贴票据截图，支持右侧拍照/传图识别...'}
                    value={homeAiPrompt}
                    onChange={(e) => setHomeAiPrompt(e.target.value)}
                    onPaste={handleHomePaste}
                  />
                  <input
                    ref={homeImageInputRef}
                    type="file"
                    accept="image/*"
                    style={{ display: 'none' }}
                    onChange={(e) => {
                      const f = e.target.files?.[0]
                      if (f) handleSelectHomeImage(f)
                      e.target.value = ''
                    }}
                  />
                  <button
                    type="button"
                    className="pill-action-btn home-upload-btn"
                    title="拍照或上传票据/预约截图"
                    onClick={() => homeImageInputRef.current?.click()}
                  >
                    <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                      <path d="M14.5 4h-5L7 7H4a2 2 0 0 0-2 2v9a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2V9a2 2 0 0 0-2-2h-3l-2.5-3z" />
                      <circle cx="12" cy="13" r="3" />
                    </svg>
                    <span>识图</span>
                  </button>
                  <button type="submit" className="primary-btn" disabled={aiLoading || (!homeAiPrompt.trim() && !homeImageDataUrl)}>
                    {aiLoading ? '解析中...' : '解析预览'}
                  </button>
                </form>

                {homeImageDataUrl && (
                  <div className="home-image-preview-bar">
                    <img src={homeImageDataUrl} alt="待解析图片" className="home-image-thumb" />
                    <span className="home-image-name">{homeImageName || '已选票据/图片'}</span>
                    <button
                      type="button"
                      className="pill-action-btn"
                      onClick={() => {
                        setHomeImageDataUrl('')
                        setHomeImageName('')
                      }}
                    >
                      移除图片
                    </button>
                  </div>
                )}

                <div className="home-ai-examples">
                  <span style={{ fontSize: 12, color: 'var(--text-muted)' }}>快捷示例：</span>
                  {[
                    '明晚8点交数据库作业，提前1小时提醒',
                    '12月30日早上10点团队周会，9点半提醒',
                    '后天晚上7点去健身房练腿',
                  ].map((example) => (
                    <button
                      key={example}
                      type="button"
                      className="chip-btn"
                      onClick={() => setHomeAiPrompt(example)}
                    >
                      {example}
                    </button>
                  ))}
                </div>
              </section>

              {pendingParsedTasks.length > 0 && (
                <section className="parsed-preview-card">
                  <div className="parsed-preview-header">
                    <div>
                      <h3>待确认日程（{pendingParsedTasks.length}）</h3>
                      <p>核对或微调下方信息，点击「确认创建」后正式写入看板并预约云端提醒。</p>
                    </div>
                  </div>

                  <div className="parsed-draft-list">
                    {pendingParsedTasks.map((draft, idx) => (
                      <div key={draft._uid} className="parsed-draft-item">
                        <div className="parsed-draft-row-top">
                          <input
                            type="text"
                            className="drawer-input parsed-title-input"
                            placeholder="事项标题"
                            value={draft.title}
                            onChange={(e) => updatePendingTaskField(draft._uid, 'title', e.target.value)}
                          />
                          <select
                            className="project-select parsed-project-select"
                            value={draft.projectId}
                            onChange={(e) => updatePendingTaskField(draft._uid, 'projectId', Number(e.target.value))}
                          >
                            {projects.map((p) => (
                              <option key={p.id} value={p.id}>
                                {p.icon} {p.name}
                              </option>
                            ))}
                          </select>
                          {pendingParsedTasks.length > 1 && (
                            <button
                              type="button"
                              className="pill-action-btn"
                              title={`移除第 ${idx + 1} 项`}
                              onClick={() => removePendingTask(draft._uid)}
                            >
                              移除
                            </button>
                          )}
                        </div>

                        <div className="parsed-draft-time-row">
                          <DateTimePicker
                            label="截止"
                            value={draft.dueDate}
                            onChange={(val) => updatePendingTaskField(draft._uid, 'dueDate', val)}
                            nowMs={nowMs}
                            presets={[
                              { label: '今晚 20:00', getValue: () => getPresetDate('tonight20') },
                              { label: '明早 09:00', getValue: () => getPresetDate('tomorrow9') },
                              { label: '3天后', getValue: () => getPresetDate('plus3d') },
                            ]}
                          />
                          <DateTimePicker
                            label="云端提醒"
                            value={draft.wechatRemindAt}
                            onChange={(val) => updatePendingTaskField(draft._uid, 'wechatRemindAt', val)}
                            nowMs={nowMs}
                            presets={[
                              { label: '+10分钟', getValue: () => getPresetDate('plus10m') },
                              { label: '明早 09:00', getValue: () => getPresetDate('tomorrow9') },
                              ...(draft.dueDate
                                ? [{ label: '截止前 1h', getValue: () => getPresetDate('before1h', draft.dueDate) }]
                                : []),
                            ]}
                          />
                        </div>

                        <input
                          type="text"
                          className="drawer-input parsed-desc-input"
                          placeholder="备注（可选，如：地点：英皇戏院 ｜ 座位：3号厅 F排08座）"
                          value={draft.description}
                          onChange={(e) => updatePendingTaskField(draft._uid, 'description', e.target.value)}
                        />
                      </div>
                    ))}
                  </div>

                  <div className="parsed-preview-footer">
                    <button
                      type="button"
                      className="pill-action-btn"
                      disabled={confirmingTasks}
                      onClick={() => setPendingParsedTasks([])}
                    >
                      取消
                    </button>
                    <button
                      type="button"
                      className="primary-btn"
                      disabled={confirmingTasks}
                      onClick={handleConfirmParsedTasks}
                    >
                      {confirmingTasks ? '创建中...' : `确认创建${pendingParsedTasks.length > 1 ? `（${pendingParsedTasks.length} 项）` : ''}`}
                    </button>
                  </div>
                </section>
              )}

              <section className="bento-strip">
                <div className="bento-card spotlight-card clickable" onMouseMove={handleSpotlightMove} onClick={() => navigateTo('board', '/board')}>
                  <div>
                    <div className="bento-label">总体完成度</div>
                    <div className="bento-value">{doneCount} / {scopedTasks.length}</div>
                    <div className="bento-sub">查看全部任务进度</div>
                  </div>
                  <div className="ring-wrap">
                    <svg width="48" height="48" viewBox="0 0 48 48">
                      <circle cx="24" cy="24" r={ringRadius} fill="none" stroke="var(--surface-subtle-hover)" strokeWidth="4.5" />
                      <circle
                        cx="24"
                        cy="24"
                        r={ringRadius}
                        fill="none"
                        stroke="var(--accent)"
                        strokeWidth="4.5"
                        strokeLinecap="round"
                        strokeDasharray={ringCircumference}
                        strokeDashoffset={ringOffset}
                        transform="rotate(-90 24 24)"
                      />
                    </svg>
                    <span className="ring-text">{progressPct}%</span>
                  </div>
                </div>

                <div className="bento-card spotlight-card clickable" onMouseMove={handleSpotlightMove} onClick={() => navigateTo('reminders', '/reminders')}>
                  <div>
                    <div className="bento-label">下一条云端提醒</div>
                    <div className="bento-value">
                      {nextReminder ? formatCountdown(new Date(nextReminder.wechatRemindAt).getTime(), nowMs) : '暂无排期'}
                    </div>
                    <div className="bento-sub">{nextReminder ? nextReminder.title : '暂无待发提醒，前往排期'}</div>
                  </div>
                  <span className="bento-pill-icon emerald">
                    <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                      <path d="M18 8A6 6 0 0 0 6 8c0 7-3 9-3 9h18s-3-2-3-9" />
                      <path d="M13.73 21a2 2 0 0 1-3.46 0" />
                    </svg>
                  </span>
                </div>

                <div
                  className="bento-card spotlight-card clickable"
                  onMouseMove={handleSpotlightMove}
                  onClick={() => {
                    setUrgencyFilter('urgent')
                    navigateTo('board', '/board')
                  }}
                >
                  <div>
                    <div className="bento-label">紧急 / 即将到期</div>
                    <div className="bento-value">{urgentCount} 项</div>
                    <div className="bento-sub">查看已逾期与即将到期项</div>
                  </div>
                  <span className="bento-pill-icon crimson">
                    <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                      <circle cx="12" cy="12" r="10" />
                      <line x1="12" y1="8" x2="12" y2="12" />
                      <line x1="12" y1="16" x2="12.01" y2="16" />
                    </svg>
                  </span>
                </div>
              </section>

              <section className="home-feature-grid">
                <div className="feature-portal-card spotlight-card" onMouseMove={handleSpotlightMove} onClick={() => navigateTo('board', '/board')}>
                  <div className="feature-portal-top">
                    <span className="feature-icon-box">
                      <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                        <rect x="3" y="3" width="18" height="18" rx="2" />
                        <line x1="9" y1="3" x2="9" y2="21" />
                        <line x1="15" y1="3" x2="15" y2="21" />
                      </svg>
                    </span>
                    <span className="feature-arrow" aria-hidden="true">→</span>
                  </div>
                  <div className="feature-portal-body">
                    <h3>任务看板</h3>
                    <p>按待办、进行中、已完成拖拽流转，支持按项目与状态筛选。</p>
                  </div>
                  <span className="feature-status-text">
                    <span className={`feature-status-dot ${pendingTasksCount > 0 ? 'accent' : 'ready'}`} />
                    {pendingTasksCount > 0 ? `${pendingTasksCount} 项未完成任务` : '当前任务已全部完成'}
                  </span>
                </div>

                <div className="feature-portal-card spotlight-card" onMouseMove={handleSpotlightMove} onClick={() => navigateTo('timeline', '/timeline')}>
                  <div className="feature-portal-top">
                    <span className="feature-icon-box">
                      <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                        <line x1="8" y1="6" x2="21" y2="6" />
                        <line x1="8" y1="12" x2="21" y2="12" />
                        <line x1="8" y1="18" x2="21" y2="18" />
                        <line x1="3" y1="6" x2="3.01" y2="6" />
                        <line x1="3" y1="12" x2="3.01" y2="12" />
                        <line x1="3" y1="18" x2="3.01" y2="18" />
                      </svg>
                    </span>
                    <span className="feature-arrow" aria-hidden="true">→</span>
                  </div>
                  <div className="feature-portal-body">
                    <h3>时间轴</h3>
                    <p>按逾期、今日、明日与远期自动分组，快速核对截止节点。</p>
                  </div>
                  <span className="feature-status-text">
                    <span className={`feature-status-dot ${todayDueCount > 0 ? 'warn' : 'muted'}`} />
                    {todayDueCount > 0 ? `今日 ${todayDueCount} 项截止` : '今日暂无截止任务'}
                  </span>
                </div>

                <div className="feature-portal-card spotlight-card" onMouseMove={handleSpotlightMove} onClick={() => navigateTo('reminders', '/reminders')}>
                  <div className="feature-portal-top">
                    <span className="feature-icon-box">
                      <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                        <path d="M18 8A6 6 0 0 0 6 8c0 7-3 9-3 9h18s-3-2-3-9" />
                        <path d="M13.73 21a2 2 0 0 1-3.46 0" />
                      </svg>
                    </span>
                    <span className="feature-arrow" aria-hidden="true">→</span>
                  </div>
                  <div className="feature-portal-body">
                    <h3>提醒中心</h3>
                    <p>管理云端定时提醒与每日早报，支持随时改期或撤回。</p>
                  </div>
                  <span className="feature-status-text">
                    <span className={`feature-status-dot ${briefingConfig.enabled ? 'ready' : 'muted'}`} />
                    {briefingConfig.enabled ? `每日早报已开启 · ${briefingConfig.time}` : '每日早报未开启'}
                  </span>
                </div>

                <div className="feature-portal-card spotlight-card" onMouseMove={handleSpotlightMove} onClick={() => navigateTo('settings', '/settings')}>
                  <div className="feature-portal-top">
                    <span className="feature-icon-box">
                      <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                        <circle cx="12" cy="12" r="3" />
                        <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 0 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 0 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 0 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 0 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 0 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z" />
                      </svg>
                    </span>
                    <span className="feature-arrow" aria-hidden="true">→</span>
                  </div>
                  <div className="feature-portal-body">
                    <h3>系统设置</h3>
                    <p>外观主题、推送通道状态与数据导出。</p>
                  </div>
                  <span className="feature-status-text">
                    <span className={`feature-status-dot ${reminderConfig.wechatConfigured || reminderConfig.barkConfigured ? 'ready' : 'warn'}`} />
                    {pushChannelStatusText}
                  </span>
                </div>
              </section>
            </div>
          ) : (
            <div key={activePage} className="page-transition">

          {/* 智能创建栏 + 一键快捷时间芯片 */}
          <form onSubmit={handleAddTask} className="composer-card">
            <div className="composer-top">
              <div className="composer-input-wrap">
                <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" strokeWidth="2.1" strokeLinecap="round">
                  <circle cx="12" cy="12" r="9" />
                  <line x1="12" y1="8" x2="12" y2="16" />
                  <line x1="8" y1="12" x2="16" y2="12" />
                </svg>
                <input
                  ref={newTaskInputRef}
                  type="text"
                  className="task-input-title"
                  placeholder={activeProject ? `在「${activeProject.name}」中添加新任务...` : '输入任务标题，回车快速创建...'}
                  value={newTitle}
                  onChange={(e) => setNewTitle(e.target.value)}
                />
              </div>

              {activeProjectId === 'ALL' && projects.length > 0 && (
                <select
                  className="project-select"
                  value={newProjectForTask}
                  onChange={(e) => setNewProjectForTask(e.target.value)}
                >
                  {projects.map((p) => (
                    <option key={p.id} value={p.id}>
                      {p.icon} {p.name}
                    </option>
                  ))}
                </select>
              )}

              <button type="submit" className="primary-btn">
                <svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" strokeWidth="2.4" strokeLinecap="round">
                  <line x1="12" y1="5" x2="12" y2="19" />
                  <line x1="5" y1="12" x2="19" y2="12" />
                </svg>
                创建任务
              </button>
            </div>

            <div className="composer-bottom">
              <div className="time-group">
                <DateTimePicker
                  label="截止"
                  value={newDueDate}
                  onChange={setNewDueDate}
                  nowMs={nowMs}
                  presets={[
                    { label: '今晚 20:00', getValue: () => getPresetDate('tonight20') },
                    { label: '明早 09:00', getValue: () => getPresetDate('tomorrow9') },
                    { label: '3天后', getValue: () => getPresetDate('plus3d') },
                  ]}
                />
                <button type="button" className="chip-btn" onClick={() => setNewDueDate(getPresetDate('tonight20'))}>今晚 20:00</button>
                <button type="button" className="chip-btn" onClick={() => setNewDueDate(getPresetDate('tomorrow9'))}>明早 09:00</button>
              </div>

              <div className="time-group">
                <DateTimePicker
                  label="云端提醒"
                  value={newWechatRemindAt}
                  onChange={setNewWechatRemindAt}
                  nowMs={nowMs}
                  presets={[
                    { label: '+10分钟', getValue: () => getPresetDate('plus10m') },
                    { label: '明早 09:00', getValue: () => getPresetDate('tomorrow9') },
                    ...(newDueDate ? [{ label: '截止前 1h', getValue: () => getPresetDate('before1h', newDueDate) }] : []),
                  ]}
                />
                <button type="button" className="chip-btn" onClick={() => setNewWechatRemindAt(getPresetDate('plus10m'))}>+10分钟</button>
                {newDueDate && (
                  <button type="button" className="chip-btn" onClick={() => setNewWechatRemindAt(getPresetDate('before1h', newDueDate))}>
                    截止前 1h
                  </button>
                )}
              </div>
            </div>
          </form>

          {/* 搜索与过滤条 */}
          <div className="filter-bar">
            <div className="search-box">
              <svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                <circle cx="11" cy="11" r="8" />
                <line x1="21" y1="21" x2="16.65" y2="16.65" />
              </svg>
              <input
                ref={searchInputRef}
                type="text"
                placeholder="搜索任务标题..."
                value={searchQuery}
                onChange={(e) => setSearchQuery(e.target.value)}
              />
              <span className="kbd-hint">⌘K</span>
            </div>

            <div className="segmented-control">
              <button type="button" className={`seg-btn ${urgencyFilter === 'all' ? 'active' : ''}`} onClick={() => setUrgencyFilter('all')}>
                全部
              </button>
              <button type="button" className={`seg-btn ${urgencyFilter === 'urgent' ? 'active' : ''}`} onClick={() => setUrgencyFilter('urgent')}>
                紧急
              </button>
              <button type="button" className={`seg-btn ${urgencyFilter === 'overdue' ? 'active' : ''}`} onClick={() => setUrgencyFilter('overdue')}>
                已逾期
              </button>
            </div>
          </div>

          {activePage === 'board' ? (
            <div className="kanban-grid">
              {columns.map((col) => {
                const colTasks = filteredTasks
                  .filter((t) => t.status === col.key)
                  .sort((a, b) => {
                    if (!a.dueDate && !b.dueDate) return 0
                    if (!a.dueDate) return 1
                    if (!b.dueDate) return -1
                    return a.dueDate.localeCompare(b.dueDate)
                  })
                return (
                  <div
                    key={col.key}
                    className={`kanban-column ${dragOverCol === col.key ? 'drag-over' : ''}`}
                    onDragOver={(e) => {
                      e.preventDefault()
                      if (dragOverCol !== col.key) setDragOverCol(col.key)
                    }}
                    onDragLeave={() => {
                      if (dragOverCol === col.key) setDragOverCol(null)
                    }}
                    onDrop={(e) => {
                      e.preventDefault()
                      setDragOverCol(null)
                      if (draggingTaskId != null) {
                        moveTask(draggingTaskId, col.key)
                        setDraggingTaskId(null)
                      }
                    }}
                  >
                    <div className="column-header">
                      <div className="column-title-wrap">
                        <span className={`status-dot ${col.dotClass}`} />
                        <h2>{col.label}</h2>
                      </div>
                      <span className="column-badge">{colTasks.length}</span>
                    </div>

                    <div className="card-stack">
                      {colTasks.length === 0 ? (
                        <div className="empty-column-hint">暂无任务，可新建或拖入卡片</div>
                      ) : (
                        colTasks.map((task) => {
                          const dueInfo = getDueStatus(task.dueDate, task.status, nowMs)
                          const wechatInfo = getWechatBadgeInfo(task, nowMs)
                          const proj = projectMap.get(task.projectId)
                          const accentClass =
                            task.status === 'DONE'
                              ? 'accent-done'
                              : dueInfo.type === 'overdue'
                                ? 'accent-overdue'
                                : dueInfo.type === 'soon'
                                  ? 'accent-soon'
                                  : task.wechatRemindStatus === 'SCHEDULED'
                                    ? 'accent-scheduled'
                                    : ''

                          return (
                            <div
                              key={task.id}
                              className={`task-card ${accentClass} ${draggingTaskId === task.id ? 'dragging' : ''}`}
                              draggable
                              onDragStart={() => setDraggingTaskId(task.id)}
                              onDragEnd={() => {
                                setDraggingTaskId(null)
                                setDragOverCol(null)
                              }}
                              onClick={() => setDrawerTask(task)}
                            >
                              <div className="card-top">
                                <span className={`due-badge due-${dueInfo.type}`}>{dueInfo.text}</span>
                                {activeProjectId === 'ALL' && proj && (
                                  <span className="card-project-tag">{proj.icon} {proj.name}</span>
                                )}
                              </div>

                              <p className={`card-title ${task.status === 'DONE' ? 'title-done' : ''}`}>{task.title}</p>

                              {task.description && <p className="card-note-preview">{task.description}</p>}

                              {wechatInfo && <div className={`wechat-badge ${wechatInfo.className}`}>{wechatInfo.label}</div>}

                              <div className="card-footer" onClick={(e) => e.stopPropagation()}>
                                <button type="button" className="pill-action-btn" onClick={() => setDrawerTask(task)}>
                                  编辑
                                </button>
                                <div className="card-footer-actions">
                                  {col.key !== 'TODO' && (
                                    <button
                                      type="button"
                                      className="pill-action-btn"
                                      onClick={() => moveTask(task.id, col.key === 'DONE' ? 'IN_PROGRESS' : 'TODO')}
                                    >
                                      ← 回退
                                    </button>
                                  )}
                                  {col.key !== 'DONE' && (
                                    <button
                                      type="button"
                                      className="pill-action-btn primary-pill"
                                      onClick={() => moveTask(task.id, col.key === 'TODO' ? 'IN_PROGRESS' : 'DONE')}
                                    >
                                      {col.key === 'TODO' ? '开始 →' : '完成 ✓'}
                                    </button>
                                  )}
                                </div>
                              </div>
                            </div>
                          )
                        })
                      )}
                    </div>
                  </div>
                )
              })}
            </div>
          ) : (
            <div className="timeline-list">
              {/* 月度日历表：一眼查看整月哪天有截止任务 / 哪天有空 */}
              <section className="calendar-card">
                <div className="calendar-header">
                  <div className="calendar-title-wrap">
                    <button
                      type="button"
                      className="calendar-ym-btn"
                      onClick={() => setShowMonthPicker((v) => !v)}
                      title="点击选择年份和月份"
                    >
                      <span>{calYear}年 {calMonth + 1}月</span>
                      <span className="calendar-caret">{showMonthPicker ? '▴' : '▾'}</span>
                    </button>
                    <span className="calendar-legend">
                      <span className="cal-legend-dot has-task" /> 有截止任务
                    </span>
                  </div>

                  <div className="calendar-nav-btns">
                    <button type="button" className="pill-action-btn" onClick={() => shiftCalendarMonth(-1)}>
                      ‹ 上个月
                    </button>
                    <button type="button" className="pill-action-btn" onClick={jumpCalendarToday}>
                      本月
                    </button>
                    <button type="button" className="pill-action-btn" onClick={() => shiftCalendarMonth(1)}>
                      下个月 ›
                    </button>
                  </div>
                </div>

                {showMonthPicker && (
                  <div className="calendar-ym-picker">
                    <div className="calendar-year-bar">
                      <button type="button" className="pill-action-btn" onClick={() => setCalYear((y) => y - 1)}>
                        ‹ {calYear - 1}
                      </button>
                      <span className="calendar-year-label">{calYear} 年</span>
                      <button type="button" className="pill-action-btn" onClick={() => setCalYear((y) => y + 1)}>
                        {calYear + 1} ›
                      </button>
                    </div>
                    <div className="calendar-month-grid">
                      {Array.from({ length: 12 }, (_, idx) => (
                        <button
                          key={idx}
                          type="button"
                          className={`calendar-month-btn ${calMonth === idx ? 'active' : ''}`}
                          onClick={() => {
                            setCalMonth(idx)
                            setShowMonthPicker(false)
                          }}
                        >
                          {idx + 1}月
                        </button>
                      ))}
                    </div>
                  </div>
                )}

                <div className="calendar-weekdays">
                  {['一', '二', '三', '四', '五', '六', '日'].map((w) => (
                    <span key={w} className="calendar-weekday-cell">周{w}</span>
                  ))}
                </div>

                <div className="calendar-days-grid">
                  {calendarCells.map((cell, idx) => {
                    if (!cell) {
                      return <div key={`blank-${idx}`} className="calendar-day-cell empty" />
                    }
                    const dayTasks = calendarTasksByDate.get(cell.dateKey) || []
                    const hasOverdue = dayTasks.some((t) => new Date(t.dueDate).getTime() < nowMs)
                    const isToday = cell.dateKey === todayDateKey
                    const isSelected = selectedCalDate === cell.dateKey
                    return (
                      <button
                        key={cell.dateKey}
                        type="button"
                        className={`calendar-day-cell ${isToday ? 'today' : ''} ${isSelected ? 'selected' : ''} ${dayTasks.length > 0 ? 'busy' : 'free'}`}
                        onClick={() => setSelectedCalDate((prev) => (prev === cell.dateKey ? null : cell.dateKey))}
                      >
                        <div className="calendar-day-top">
                          <span className="calendar-day-num">{cell.day}</span>
                          {dayTasks.length > 0 && (
                            <span className={`calendar-day-count ${hasOverdue ? 'overdue' : ''}`}>
                              {dayTasks.length}
                            </span>
                          )}
                        </div>
                        {dayTasks.length > 0 && (
                          <div className="calendar-day-preview">
                            <span className={`cal-dot ${hasOverdue ? 'overdue' : ''}`} />
                            <span className="cal-preview-title">{dayTasks[0].title}</span>
                          </div>
                        )}
                      </button>
                    )
                  })}
                </div>
              </section>

              {selectedCalDate ? (
                <section className="timeline-section">
                  <div className="timeline-section-header">
                    <span className="timeline-section-title">
                      <span className={`status-dot ${selectedDayTasks.length > 0 ? 'tl-dot-today' : 'tl-dot-none'}`} />
                      {formatDateWithWeekday(selectedCalDate)}
                      <span className="timeline-section-hint">
                        {selectedDayTasks.length > 0 ? `${selectedDayTasks.length} 项截止任务` : '当天暂无截止任务（空闲）'}
                      </span>
                    </span>
                    <button type="button" className="pill-action-btn" onClick={() => setSelectedCalDate(null)}>
                      查看全部
                    </button>
                  </div>
                  {selectedDayTasks.length === 0 ? (
                    <div className="empty-column-hint">这一天没有截止任务，时间很宽裕</div>
                  ) : (
                    <div className="timeline-items">
                      {selectedDayTasks.map((task) => {
                        const dueInfo = getDueStatus(task.dueDate, task.status, nowMs)
                        const wechatInfo = getWechatBadgeInfo(task, nowMs)
                        const proj = projectMap.get(task.projectId)
                        return (
                          <div key={task.id} className="timeline-row" onClick={() => setDrawerTask(task)}>
                            <div className="timeline-row-left">
                              <button
                                type="button"
                                className="status-check-btn"
                                title="标记为已完成"
                                onClick={(e) => {
                                  e.stopPropagation()
                                  moveTask(task.id, 'DONE')
                                }}
                              />
                              <span className="card-title" style={{ marginBottom: 0 }}>
                                {task.title}
                              </span>
                            </div>
                            <div className="timeline-row-right">
                              {proj && <span className="card-project-tag">{proj.icon} {proj.name}</span>}
                              {wechatInfo && <span className={`wechat-badge ${wechatInfo.className}`} style={{ marginBottom: 0 }}>{wechatInfo.label}</span>}
                              <span className={`due-badge due-${dueInfo.type}`}>{dueInfo.text}</span>
                            </div>
                          </div>
                        )
                      })}
                    </div>
                  )}
                </section>
              ) : timelineGroups.length === 0 ? (
                <div className="empty-column-hint">当前筛选条件下无未完成任务</div>
              ) : (
                timelineGroups.map((group) => (
                  <section key={group.key} className="timeline-section">
                    <div className="timeline-section-header">
                      <span className="timeline-section-title">
                        <span className={`status-dot ${group.dotClass}`} />
                        {group.title}
                        <span className="timeline-section-hint">{group.hint}</span>
                      </span>
                      <span className="column-badge">{group.items.length}</span>
                    </div>
                    <div className="timeline-items">
                      {group.items.map((task) => {
                        const dueInfo = getDueStatus(task.dueDate, task.status, nowMs)
                        const wechatInfo = getWechatBadgeInfo(task, nowMs)
                        const proj = projectMap.get(task.projectId)
                        return (
                          <div key={task.id} className="timeline-row" onClick={() => setDrawerTask(task)}>
                            <div className="timeline-row-left">
                              <button
                                type="button"
                                className={`status-check-btn ${task.status === 'DONE' ? 'done' : ''}`}
                                title={task.status === 'DONE' ? '标记为待办' : '标记为已完成'}
                                onClick={(e) => {
                                  e.stopPropagation()
                                  moveTask(task.id, task.status === 'DONE' ? 'TODO' : 'DONE')
                                }}
                              >
                                {task.status === 'DONE' && (
                                  <svg viewBox="0 0 24 24" width="12" height="12" fill="none" stroke="currentColor" strokeWidth="3" strokeLinecap="round" strokeLinejoin="round">
                                    <polyline points="20 6 9 17 4 12" />
                                  </svg>
                                )}
                              </button>
                              <span className={`card-title ${task.status === 'DONE' ? 'title-done' : ''}`} style={{ marginBottom: 0 }}>
                                {task.title}
                              </span>
                            </div>

                            <div className="timeline-row-right">
                              {proj && <span className="card-project-tag">{proj.icon} {proj.name}</span>}
                              {wechatInfo && <span className={`wechat-badge ${wechatInfo.className}`} style={{ marginBottom: 0 }}>{wechatInfo.label}</span>}
                              <span className={`due-badge due-${dueInfo.type}`}>{dueInfo.text}</span>
                            </div>
                          </div>
                        )
                      })}
                    </div>
                  </section>
                ))
              )}
            </div>
          )}
            </div>
          )}
        </main>
      </div>

      {/* 中央弹出 Spotlight 任务详情卡片 */}
      {drawerTask && (
        <div className="modal-backdrop" onClick={() => setDrawerTask(null)}>
          <div className="spotlight-modal" onClick={(e) => e.stopPropagation()}>
            <div className="modal-header">
              <div className="modal-title-wrap">
                <h3>任务详情</h3>
                <span className="modal-badge">
                  {projectMap.get(drawerTask.projectId)?.icon} {projectMap.get(drawerTask.projectId)?.name || '任务'}
                </span>
              </div>
              <button type="button" className="icon-btn" onClick={() => setDrawerTask(null)}>
                <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
                  <line x1="18" y1="6" x2="6" y2="18" />
                  <line x1="6" y1="6" x2="18" y2="18" />
                </svg>
              </button>
            </div>

            <div className="drawer-field">
              <label className="drawer-label">任务标题</label>
              <input
                type="text"
                className="drawer-input"
                value={drawerTask.title}
                onChange={(e) => setDrawerTask({ ...drawerTask, title: e.target.value })}
              />
            </div>

            <div className="drawer-field">
              <div className="label-row-between">
                <label className="drawer-label">备注（推送提醒时附带）</label>
                <button
                  type="button"
                  className="chip-btn"
                  disabled={aiBreakdownLoading}
                  onClick={handleAiBreakdown}
                >
                  {aiBreakdownLoading ? '✨ 拆解中...' : '✨ AI 拆解步骤'}
                </button>
              </div>
              <textarea
                className="drawer-input drawer-textarea"
                placeholder="写下具体步骤、链接或注意事项..."
                value={drawerTask.description || ''}
                onChange={(e) => setDrawerTask({ ...drawerTask, description: e.target.value })}
              />
            </div>

            <div className="modal-grid-2">
              <div className="drawer-field">
                <label className="drawer-label">当前状态</label>
                <select
                  className="drawer-input"
                  value={drawerTask.status}
                  onChange={(e) => setDrawerTask({ ...drawerTask, status: e.target.value })}
                >
                  <option value="TODO">待办 (To Do)</option>
                  <option value="IN_PROGRESS">进行中 (In Progress)</option>
                  <option value="DONE">已完成 (Done)</option>
                </select>
              </div>

              <div className="drawer-field">
                <label className="drawer-label">所属项目</label>
                <select
                  className="drawer-input"
                  value={drawerTask.projectId || ''}
                  onChange={(e) => setDrawerTask({ ...drawerTask, projectId: Number(e.target.value) })}
                >
                  {projects.map((p) => (
                    <option key={p.id} value={p.id}>
                      {p.icon} {p.name}
                    </option>
                  ))}
                </select>
              </div>
            </div>

            <div className="drawer-field">
              <label className="drawer-label">截止时间</label>
              <DateTimePicker
                fullWidth
                value={drawerTask.dueDate || ''}
                onChange={(val) => setDrawerTask({ ...drawerTask, dueDate: val })}
                nowMs={nowMs}
                presets={[
                  { label: '今晚 20:00', getValue: () => getPresetDate('tonight20') },
                  { label: '明早 09:00', getValue: () => getPresetDate('tomorrow9') },
                  { label: '3天后', getValue: () => getPresetDate('plus3d') },
                ]}
              />
            </div>

            <div className="drawer-field">
              <label className="drawer-label">定时提醒</label>
              <DateTimePicker
                fullWidth
                value={drawerTask.wechatRemindAt || ''}
                onChange={(val) => setDrawerTask({ ...drawerTask, wechatRemindAt: val })}
                nowMs={nowMs}
                presets={[
                  { label: '+10分钟', getValue: () => getPresetDate('plus10m') },
                  { label: '明早 09:00', getValue: () => getPresetDate('tomorrow9') },
                  ...(drawerTask.dueDate
                    ? [{ label: '截止前 1h', getValue: () => getPresetDate('before1h', drawerTask.dueDate) }]
                    : []),
                ]}
              />
            </div>

            <div className="modal-footer">
              <button type="button" className="danger-btn" onClick={() => deleteTask(drawerTask.id)}>
                删除任务
              </button>
              <button
                type="button"
                className="primary-btn"
                onClick={async () => {
                  if (!drawerTask.title.trim()) return
                  const saved = await updateTaskRecord(
                    drawerTask.id,
                    {
                      title: drawerTask.title.trim(),
                      description: drawerTask.description || null,
                      status: drawerTask.status,
                      dueDate: drawerTask.dueDate || null,
                      wechatRemindAt: drawerTask.wechatRemindAt || null,
                      emailRemindAt: drawerTask.emailRemindAt || null,
                      projectId: drawerTask.projectId,
                    },
                    '已保存任务更新'
                  )
                  if (saved) setDrawerTask(null)
                }}
              >
                保存更改
              </button>
            </div>
          </div>
        </div>
      )}

      <ProjectEditModal
        key={editingProject ? `edit-proj-${editingProject.id}` : 'edit-proj-closed'}
        project={editingProject}
        iconOptions={PROJECT_ICONS}
        onClose={() => setEditingProject(null)}
        onSave={handleUpdateProject}
      />

      <TrashModal
        open={trashOpen}
        loading={trashLoading}
        trashData={trashData}
        projectMap={projectMap}
        onClose={() => setTrashOpen(false)}
        onRefresh={loadTrash}
        onRestoreProject={handleRestoreProject}
        onPermanentDeleteProject={handlePermanentDeleteProject}
        onRestoreTask={handleRestoreTask}
        onPermanentDeleteTask={handlePermanentDeleteTask}
      />

      <ButlerDrawer
        open={butlerOpen}
        activeTab={butlerInitialTab}
        onTabChange={setButlerInitialTab}
        modelName={aiStatus.model}
        projectMap={projectMap}
        nowMs={nowMs}
        onClose={() => setButlerOpen(false)}
        onWorkspaceMutated={refreshActiveLists}
        onPendingCountChange={setPendingActionCount}
        onSendingChange={setButlerSending}
        onBackgroundReply={handleButlerBackgroundReply}
        onToast={showToast}
      />

      {toast && (
        <div
          className={`toast-pill ${toastAction ? 'clickable' : ''}`}
          role={toastAction ? 'button' : 'status'}
          tabIndex={toastAction ? 0 : undefined}
          onClick={() => {
            if (toastAction) {
              toastAction()
              setToast('')
              setToastAction(null)
            }
          }}
        >
          {toast}
        </div>
      )}
    </div>
  )
}

export default App
