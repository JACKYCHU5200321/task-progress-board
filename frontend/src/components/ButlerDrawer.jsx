import { useState, useEffect, useRef, useCallback } from 'react'
import { apiFetch } from '../api'
import PendingActionCard from './PendingActionCard'
import MemoryManagerPanel from './MemoryManagerPanel'
import MarkdownMessage from './MarkdownMessage'

const QUICK_PROMPTS = [
  '今天下午有日程冲突吗？',
  '总结我的任务完成习惯',
  '帮我把逾期任务顺延到明早',
  '查看本周未完成任务',
]

function formatMsgTime(isoStr) {
  if (!isoStr) return ''
  const d = new Date(isoStr)
  if (Number.isNaN(d.getTime())) return ''
  return d.toLocaleTimeString('zh-CN', {
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  })
}

/**
 * 全局右侧滑出式私人管家抽屉（ButlerDrawer）
 * 支持：跨端统一对话流、内联两阶段 Diff 确认卡、长期记忆管理面板，以及实时工作区同步。
 */
export default function ButlerDrawer({
  open,
  activeTab = 'chat',
  onTabChange,
  modelName = '',
  projectMap,
  nowMs,
  onClose,
  onWorkspaceMutated,
  onPendingCountChange,
  onSendingChange,
  onBackgroundReply,
  onToast,
}) {
  const [messages, setMessages] = useState([])
  const [pendingActions, setPendingActions] = useState([])
  const [memories, setMemories] = useState([])

  const [loadingChat, setLoadingChat] = useState(false)
  const [loadingMemories, setLoadingMemories] = useState(false)
  const [sending, setSending] = useState(false)
  const [busyActionId, setBusyActionId] = useState(null)
  const [inputText, setInputText] = useState('')
  const [drawerError, setDrawerError] = useState('')

  const messagesEndRef = useRef(null)
  const inputRef = useRef(null)
  const tempMsgSeqRef = useRef(0)
  const openRef = useRef(open)
  const sendingRef = useRef(false)

  useEffect(() => {
    openRef.current = open
  }, [open])

  const updateSending = useCallback(
    (next) => {
      sendingRef.current = next
      setSending(next)
      onSendingChange?.(next)
    },
    [onSendingChange]
  )

  const syncPendingActions = useCallback(
    (list) => {
      const normalized = Array.isArray(list) ? list : []
      const onlyPending = normalized.filter((a) => a.status === 'PENDING')
      setPendingActions(onlyPending)
      if (typeof onPendingCountChange === 'function') {
        onPendingCountChange(onlyPending.length)
      }
    },
    [onPendingCountChange]
  )

  const loadChatHistory = useCallback(async () => {
    setLoadingChat(true)
    setDrawerError('')
    try {
      const res = await apiFetch('/agent/messages?limit=50')
      if (!res.ok) {
        if (res.status === 401) return
        throw new Error('加载管家对话记录失败')
      }
      const data = await res.json()
      setMessages(Array.isArray(data.messages) ? data.messages : [])
      syncPendingActions(data.pendingActions)
    } catch (err) {
      setDrawerError(err.message)
    } finally {
      setLoadingChat(false)
    }
  }, [syncPendingActions])

  const loadMemories = useCallback(async () => {
    setLoadingMemories(true)
    setDrawerError('')
    try {
      const res = await apiFetch('/agent/memories')
      if (!res.ok) {
        if (res.status === 401) return
        throw new Error('加载记忆库失败')
      }
      const data = await res.json()
      setMemories(Array.isArray(data) ? data : [])
    } catch (err) {
      setDrawerError(err.message)
    } finally {
      setLoadingMemories(false)
    }
  }, [])

  useEffect(() => {
    if (!open || sendingRef.current) return
    let cancelled = false
    const syncAll = async () => {
      try {
        const [msgRes, memRes] = await Promise.all([
          apiFetch('/agent/messages?limit=50'),
          apiFetch('/agent/memories'),
        ])
        if (cancelled || sendingRef.current) return
        if (msgRes.ok) {
          const msgData = await msgRes.json()
          if (!cancelled && !sendingRef.current) {
            setMessages(Array.isArray(msgData.messages) ? msgData.messages : [])
            syncPendingActions(msgData.pendingActions)
          }
        }
        if (memRes.ok) {
          const memData = await memRes.json()
          if (!cancelled) {
            setMemories(Array.isArray(memData) ? memData : [])
          }
        }
      } catch (err) {
        if (!cancelled) setDrawerError(err.message)
      }
    }
    syncAll()
    return () => {
      cancelled = true
    }
  }, [open, syncPendingActions])

  useEffect(() => {
    if (open && activeTab === 'chat') {
      messagesEndRef.current?.scrollIntoView({ behavior: 'smooth' })
    }
  }, [open, activeTab, messages.length, pendingActions.length, sending])

  useEffect(() => {
    if (open && activeTab === 'chat') {
      const timer = setTimeout(() => inputRef.current?.focus(), 160)
      return () => clearTimeout(timer)
    }
  }, [open, activeTab])

  const handleSendMessage = async (textOverride) => {
    const content = (typeof textOverride === 'string' ? textOverride : inputText).trim()
    if (!content || sendingRef.current) return
    setDrawerError('')
    updateSending(true)
    setInputText('')

    tempMsgSeqRef.current += 1
    const optimisticMsg = {
      id: `temp-${tempMsgSeqRef.current}`,
      role: 'USER',
      content,
      channel: 'WEB',
      createdAt: null,
    }
    setMessages((prev) => [...prev, optimisticMsg])

    try {
      const res = await apiFetch('/agent/chat', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ message: content, channel: 'WEB' }),
      })
      const data = await res.json().catch(() => ({}))

      if (res.status === 409) {
        setDrawerError(data.error || '提案状态已变更或已过期，已刷新最新状态')
        await loadChatHistory()
        return
      }
      if (!res.ok) {
        if (res.status === 401) return
        throw new Error(data.error || '管家回复失败')
      }

      setMessages((prev) => {
        const withoutTemp = prev.filter((m) => m.id !== optimisticMsg.id)
        const next = [...withoutTemp]
        if (data.userMessage) next.push(data.userMessage)
        if (data.assistantMessage) next.push(data.assistantMessage)
        return next
      })

      let pendingCount = 0
      if (Array.isArray(data.pendingActions)) {
        pendingCount = data.pendingActions.filter((a) => a.status === 'PENDING').length
        syncPendingActions(data.pendingActions)
      }

      if (data.resolvedAction) {
        await onWorkspaceMutated?.()
        if (data.resolvedAction.status === 'CONFIRMED') {
          onToast?.('管家提案已确认执行，工作区已实时同步')
        }
      }

      if (!openRef.current) {
        onBackgroundReply?.({ pendingCount })
      }
      loadMemories()
    } catch (err) {
      setMessages((prev) => prev.filter((m) => m.id !== optimisticMsg.id))
      setDrawerError(err.message)
      setInputText(content)
      if (!openRef.current) {
        onToast?.(`AI 管家请求失败：${err.message}`)
      }
    } finally {
      updateSending(false)
    }
  }

  const handleConfirmAction = async (actionId) => {
    setBusyActionId(actionId)
    setDrawerError('')
    try {
      const res = await apiFetch(`/agent/actions/${actionId}/confirm`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ channel: 'WEB' }),
      })
      const data = await res.json().catch(() => ({}))

      if (res.status === 409) {
        setDrawerError(data.error || '该提案已过期或已在其他终端处理，已同步最新状态')
        await loadChatHistory()
        return
      }
      if (!res.ok) {
        if (res.status === 401) return
        throw new Error(data.error || '执行提案失败')
      }

      syncPendingActions(pendingActions.filter((a) => a.id !== actionId))
      if (data.assistantMessage) {
        setMessages((prev) => [...prev, data.assistantMessage])
      }
      await onWorkspaceMutated?.()
      onToast?.('已确认执行变更，看板与时间轴已同步更新')
    } catch (err) {
      setDrawerError(err.message)
    } finally {
      setBusyActionId(null)
    }
  }

  const handleRejectAction = async (actionId) => {
    setBusyActionId(actionId)
    setDrawerError('')
    try {
      const res = await apiFetch(`/agent/actions/${actionId}/reject`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ channel: 'WEB' }),
      })
      const data = await res.json().catch(() => ({}))

      if (res.status === 409) {
        setDrawerError(data.error || '该提案已过期或已在其他终端处理，已同步最新状态')
        await loadChatHistory()
        return
      }
      if (!res.ok) {
        if (res.status === 401) return
        throw new Error(data.error || '取消提案失败')
      }

      syncPendingActions(pendingActions.filter((a) => a.id !== actionId))
      if (data.assistantMessage) {
        setMessages((prev) => [...prev, data.assistantMessage])
      }
      onToast?.('已取消该变更提案')
    } catch (err) {
      setDrawerError(err.message)
    } finally {
      setBusyActionId(null)
    }
  }

  const handleClearMessages = async () => {
    if (messages.length === 0) return
    if (!window.confirm('确定清空当前管家对话记录吗？长期记忆库与待确认提案不会受影响。')) return
    setDrawerError('')
    try {
      const res = await apiFetch('/agent/messages', { method: 'DELETE' })
      if (!res.ok) {
        if (res.status === 401) return
        throw new Error('清空对话失败')
      }
      setMessages([])
      onToast?.('已清空管家对话记录')
    } catch (err) {
      setDrawerError(err.message)
    }
  }

  const handleAddMemory = async (category, content) => {
    setDrawerError('')
    try {
      const res = await apiFetch('/agent/memories', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ category, content }),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok) {
        if (res.status === 401) return false
        throw new Error(data.error || '保存记忆失败')
      }
      await loadMemories()
      onToast?.('已添加到管家长期记忆库')
      return true
    } catch (err) {
      setDrawerError(err.message)
      return false
    }
  }

  const handleDeleteMemory = async (id) => {
    setDrawerError('')
    try {
      const res = await apiFetch(`/agent/memories/${id}`, { method: 'DELETE' })
      if (!res.ok) {
        if (res.status === 401) return
        throw new Error('删除记忆失败')
      }
      setMemories((prev) => prev.filter((m) => m.id !== id))
      onToast?.('已删除该条记忆')
    } catch (err) {
      setDrawerError(err.message)
    }
  }

  if (!open) return null

  const pendingById = new Map(pendingActions.map((a) => [a.id, a]))
  const renderedActionIds = new Set()

  return (
    <div className="drawer-backdrop" onClick={onClose}>
      <aside className="butler-drawer" onClick={(e) => e.stopPropagation()} aria-label="AI 私人管家">
        <header className="butler-drawer-header">
          <div className="butler-title-group">
            <span className="butler-avatar" aria-hidden="true">
              <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                <path d="M12 3l1.9 5.8a2 2 0 0 0 1.3 1.3L21 12l-5.8 1.9a2 2 0 0 0-1.3 1.3L12 21l-1.9-5.8a2 2 0 0 0-1.3-1.3L3 12l5.8-1.9a2 2 0 0 0 1.3-1.3L12 3z" />
              </svg>
            </span>
            <div>
              <div className="butler-title-row">
                <h3>AI 管家</h3>
                <span className="kbd-hint">⌘J</span>
              </div>
              <span className="butler-subtitle">
                {modelName ? `${modelName} · 跨端同步` : '跨端同步 · 变更两阶段确认'}
              </span>
            </div>
          </div>

          <div className="butler-header-actions">
            {activeTab === 'chat' && messages.length > 0 && (
              <button
                type="button"
                className="icon-btn"
                title="清空对话记录"
                aria-label="清空对话记录"
                onClick={handleClearMessages}
              >
                <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                  <polyline points="3 6 5 6 21 6" />
                  <path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6" />
                  <path d="M10 11v6" />
                  <path d="M14 11v6" />
                </svg>
              </button>
            )}
            <button type="button" className="icon-btn" onClick={onClose} aria-label="关闭管家抽屉">
              <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round">
                <line x1="18" y1="6" x2="6" y2="18" />
                <line x1="6" y1="6" x2="18" y2="18" />
              </svg>
            </button>
          </div>
        </header>

        <div className="butler-tabs-bar">
          <div className="segmented-control butler-segmented">
            <button
              type="button"
              className={`seg-btn ${activeTab === 'chat' ? 'active' : ''}`}
              onClick={() => onTabChange?.('chat')}
            >
              对话流
              {pendingActions.length > 0 && (
                <span className="butler-tab-badge">{pendingActions.length}</span>
              )}
            </button>
            <button
              type="button"
              className={`seg-btn ${activeTab === 'memories' ? 'active' : ''}`}
              onClick={() => onTabChange?.('memories')}
            >
              记忆库
              <span className="butler-tab-badge muted">{memories.length}</span>
            </button>
          </div>
        </div>

        {drawerError && (
          <div className="butler-error-banner" role="alert">
            <span>{drawerError}</span>
            <button type="button" className="butler-error-close" onClick={() => setDrawerError('')} aria-label="关闭提示">
              ×
            </button>
          </div>
        )}

        {activeTab === 'memories' ? (
          <div className="butler-drawer-body">
            <MemoryManagerPanel
              memories={memories}
              loading={loadingMemories}
              onAddMemory={handleAddMemory}
              onDeleteMemory={handleDeleteMemory}
            />
          </div>
        ) : (
          <>
            <div className="butler-drawer-body butler-chat-stream">
              {loadingChat ? (
                <div className="empty-column-hint">正在同步对话上下文...</div>
              ) : messages.length === 0 && pendingActions.length === 0 ? (
                <div className="butler-empty-state">
                  <div className="butler-empty-icon" aria-hidden="true">
                    <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                      <path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z" />
                    </svg>
                  </div>
                  <h4>随时向 ActiDuo 管家提问</h4>
                  <p>可查询日程冲突、分析拖延与完成习惯，或委托改期与建单（所有写操作均需你确认后生效）。</p>
                </div>
              ) : (
                <div className="butler-messages-list">
                  {messages.map((msg) => {
                    const isUser = msg.role === 'USER'
                    const linkedAction =
                      !isUser && msg.pendingActionId ? pendingById.get(msg.pendingActionId) : null
                    if (linkedAction) renderedActionIds.add(linkedAction.id)

                    return (
                      <div key={msg.id} className={`chat-turn ${isUser ? 'user' : 'assistant'}`}>
                        <div className={`chat-bubble ${isUser ? 'user' : 'assistant'}`}>
                          <div className="chat-bubble-meta">
                            <span className="chat-role-label">{isUser ? '你' : 'AI 管家'}</span>
                            <span className={`chat-channel-tag ${msg.channel === 'WECHAT' ? 'wechat' : 'web'}`}>
                              {msg.channel === 'WECHAT' ? '微信' : 'Web'}
                            </span>
                            {msg.createdAt && (
                              <span className="chat-time">{formatMsgTime(msg.createdAt)}</span>
                            )}
                          </div>
                          <div className="chat-bubble-content">
                            {isUser ? msg.content : <MarkdownMessage content={msg.content} />}
                          </div>
                        </div>

                        {linkedAction && (
                          <PendingActionCard
                            action={linkedAction}
                            projectMap={projectMap}
                            nowMs={nowMs}
                            busy={busyActionId === linkedAction.id}
                            onConfirm={handleConfirmAction}
                            onReject={handleRejectAction}
                          />
                        )}
                      </div>
                    )
                  })}

                  {pendingActions
                    .filter((a) => !renderedActionIds.has(a.id))
                    .map((action) => (
                      <div key={`pending-${action.id}`} className="chat-turn assistant">
                        <PendingActionCard
                          action={action}
                          projectMap={projectMap}
                          nowMs={nowMs}
                          busy={busyActionId === action.id}
                          onConfirm={handleConfirmAction}
                          onReject={handleRejectAction}
                        />
                      </div>
                    ))}

                  {sending && (
                    <div className="chat-turn assistant">
                      <div className="chat-bubble assistant thinking">
                        <span className="thinking-dots" aria-hidden="true">
                          <span />
                          <span />
                          <span />
                        </span>
                        <span>管家正在检索日程并思考...</span>
                      </div>
                    </div>
                  )}
                  <div ref={messagesEndRef} />
                </div>
              )}
            </div>

            <footer className="butler-composer-area">
              <div className="butler-quick-chips">
                {QUICK_PROMPTS.map((prompt) => (
                  <button
                    key={prompt}
                    type="button"
                    className="chip-btn butler-quick-chip"
                    disabled={sending}
                    onClick={() => handleSendMessage(prompt)}
                  >
                    {prompt}
                  </button>
                ))}
              </div>

              <form
                className="home-ai-box butler-input-box"
                onSubmit={(e) => {
                  e.preventDefault()
                  handleSendMessage()
                }}
              >
                <input
                  ref={inputRef}
                  type="text"
                  className="home-ai-input"
                  placeholder="问问管家，或输入「1」确认 /「2」取消提案..."
                  value={inputText}
                  disabled={sending}
                  onChange={(e) => setInputText(e.target.value)}
                />
                <button
                  type="submit"
                  className="primary-btn butler-send-btn"
                  disabled={sending || !inputText.trim()}
                >
                  {sending ? '思考中' : '发送'}
                </button>
              </form>
            </footer>
          </>
        )}
      </aside>
    </div>
  )
}
