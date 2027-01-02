import { useState } from 'react'

function formatDeletedAt(isoStr) {
  if (!isoStr) return ''
  const d = new Date(isoStr)
  if (Number.isNaN(d.getTime())) return ''
  return d.toLocaleString('zh-CN', {
    month: 'short',
    day: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  })
}

/**
 * Apple Liquid Glass 回收站弹窗
 * 展示已软删除的项目与任务，支持一键恢复或二次确认永久删除。
 */
export default function TrashModal({
  open,
  loading,
  trashData,
  projectMap,
  onClose,
  onRefresh,
  onRestoreProject,
  onPermanentDeleteProject,
  onRestoreTask,
  onPermanentDeleteTask,
}) {
  const [busyKey, setBusyKey] = useState('')

  if (!open) return null

  const deletedProjects = trashData?.projects || []
  const deletedTasks = trashData?.tasks || []
  const totalCount = deletedProjects.length + deletedTasks.length

  const runAction = async (key, fn) => {
    setBusyKey(key)
    try {
      await fn()
    } finally {
      setBusyKey('')
    }
  }

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="spotlight-modal trash-modal" onClick={(e) => e.stopPropagation()}>
        <div className="modal-header">
          <div className="modal-title-wrap">
            <h3>回收站</h3>
            <span className="modal-badge trash-count-badge">{totalCount} 项</span>
          </div>
          <div className="trash-header-actions">
            <button
              type="button"
              className="icon-btn"
              title="刷新回收站"
              disabled={loading}
              onClick={onRefresh}
            >
              <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                <path d="M21 12a9 9 0 1 1-9-9c2.52 0 4.93 1 6.74 2.74L21 8" />
                <path d="M21 3v5h-5" />
              </svg>
            </button>
            <button type="button" className="icon-btn" onClick={onClose} aria-label="关闭">
              <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round">
                <line x1="18" y1="6" x2="6" y2="18" />
                <line x1="6" y1="6" x2="18" y2="18" />
              </svg>
            </button>
          </div>
        </div>

        <p className="trash-subtitle">
          已删除的项目与任务将暂存于此，可随时恢复至工作区，或彻底清除。
        </p>

        {loading ? (
          <div className="empty-column-hint">正在加载回收站...</div>
        ) : totalCount === 0 ? (
          <div className="empty-column-hint">回收站为空</div>
        ) : (
          <div className="trash-sections">
            {deletedProjects.length > 0 && (
              <div className="trash-group">
                <div className="trash-group-header">
                  <span>已删除项目</span>
                  <span className="column-badge">{deletedProjects.length}</span>
                </div>
                <div className="trash-list">
                  {deletedProjects.map((proj) => {
                    const key = `proj-${proj.id}`
                    const isBusy = busyKey === key
                    return (
                      <div key={proj.id} className="trash-row">
                        <div className="trash-row-info">
                          <span className="trash-row-title">{proj.icon} {proj.name}</span>
                          {proj.deletedAt && (
                            <span className="trash-row-meta">删除于 {formatDeletedAt(proj.deletedAt)}</span>
                          )}
                        </div>
                        <div className="trash-row-actions">
                          <button
                            type="button"
                            className="pill-action-btn primary-pill"
                            disabled={isBusy}
                            onClick={() => runAction(key, () => onRestoreProject(proj))}
                          >
                            恢复
                          </button>
                          <button
                            type="button"
                            className="pill-action-btn trash-danger-pill"
                            disabled={isBusy}
                            onClick={() => {
                              if (!window.confirm(`确定要永久删除项目「${proj.name}」及其关联任务吗？此操作不可撤销。`)) return
                              runAction(key, () => onPermanentDeleteProject(proj))
                            }}
                          >
                            永久删除
                          </button>
                        </div>
                      </div>
                    )
                  })}
                </div>
              </div>
            )}

            {deletedTasks.length > 0 && (
              <div className="trash-group">
                <div className="trash-group-header">
                  <span>已删除任务</span>
                  <span className="column-badge">{deletedTasks.length}</span>
                </div>
                <div className="trash-list">
                  {deletedTasks.map((task) => {
                    const key = `task-${task.id}`
                    const isBusy = busyKey === key
                    const proj = projectMap.get(task.projectId)
                    return (
                      <div key={task.id} className="trash-row">
                        <div className="trash-row-info">
                          <span className="trash-row-title">{task.title}</span>
                          <span className="trash-row-meta">
                            {proj ? `${proj.icon} ${proj.name} · ` : ''}
                            {task.deletedAt ? `删除于 ${formatDeletedAt(task.deletedAt)}` : '已移入回收站'}
                          </span>
                        </div>
                        <div className="trash-row-actions">
                          <button
                            type="button"
                            className="pill-action-btn primary-pill"
                            disabled={isBusy}
                            onClick={() => runAction(key, () => onRestoreTask(task))}
                          >
                            恢复
                          </button>
                          <button
                            type="button"
                            className="pill-action-btn trash-danger-pill"
                            disabled={isBusy}
                            onClick={() => {
                              if (!window.confirm(`确定要永久删除任务「${task.title}」吗？此操作不可撤销。`)) return
                              runAction(key, () => onPermanentDeleteTask(task))
                            }}
                          >
                            永久删除
                          </button>
                        </div>
                      </div>
                    )
                  })}
                </div>
              </div>
            )}
          </div>
        )}
      </div>
    </div>
  )
}
