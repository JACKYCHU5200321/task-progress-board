import { useState } from 'react'

/**
 * 轻量液态玻璃项目编辑弹窗
 * 支持修改项目名称与图标，提交后调用 PUT /api/projects/{id}。
 */
export default function ProjectEditModal({ project, iconOptions, onClose, onSave }) {
  const [name, setName] = useState(project?.name || '')
  const [icon, setIcon] = useState(project?.icon || iconOptions[0])
  const [saving, setSaving] = useState(false)

  if (!project) return null

  const handleSubmit = async (e) => {
    e.preventDefault()
    if (!name.trim() || saving) return
    setSaving(true)
    try {
      const ok = await onSave(project.id, { name: name.trim(), icon })
      if (ok) onClose()
    } finally {
      setSaving(false)
    }
  }

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="spotlight-modal project-edit-modal" onClick={(e) => e.stopPropagation()}>
        <div className="modal-header">
          <div className="modal-title-wrap">
            <h3>编辑项目</h3>
            <span className="modal-badge">{icon} {name || project.name}</span>
          </div>
          <button type="button" className="icon-btn" onClick={onClose} aria-label="关闭">
            <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round">
              <line x1="18" y1="6" x2="6" y2="18" />
              <line x1="6" y1="6" x2="18" y2="18" />
            </svg>
          </button>
        </div>

        <form onSubmit={handleSubmit} className="project-edit-form">
          <div className="drawer-field">
            <label className="drawer-label" htmlFor="edit-project-name">项目名称</label>
            <input
              id="edit-project-name"
              type="text"
              className="drawer-input"
              value={name}
              autoFocus
              maxLength={40}
              placeholder="输入项目名称"
              onChange={(e) => setName(e.target.value)}
            />
          </div>

          <div className="drawer-field">
            <span className="drawer-label">项目图标</span>
            <div className="icon-picker-grid">
              {iconOptions.map((item) => (
                <button
                  key={item}
                  type="button"
                  className={`icon-picker-cell ${icon === item ? 'selected' : ''}`}
                  onClick={() => setIcon(item)}
                >
                  {item}
                </button>
              ))}
            </div>
          </div>

          <div className="modal-footer">
            <button type="button" className="pill-action-btn" onClick={onClose}>
              取消
            </button>
            <button type="submit" className="primary-btn" disabled={saving || !name.trim()}>
              {saving ? '保存中...' : '保存更改'}
            </button>
          </div>
        </form>
      </div>
    </div>
  )
}
