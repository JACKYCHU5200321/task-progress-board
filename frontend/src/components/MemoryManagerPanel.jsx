import { useState } from 'react'

const MEMORY_CATEGORIES = [
  { key: 'ALL', label: '全部' },
  { key: 'HABIT', label: '习惯' },
  { key: 'PREFERENCE', label: '偏好' },
  { key: 'SCHEDULE', label: '日程' },
  { key: 'GENERAL', label: '常规' },
]

const CATEGORY_LABEL_MAP = {
  HABIT: '习惯',
  PREFERENCE: '偏好',
  SCHEDULE: '日程',
  GENERAL: '常规',
}

/**
 * 长期偏好记忆管理面板（MemoryManagerPanel）
 * 白盒展示管家记住的习惯与偏好，支持分类筛选、手动新增与一键删除。
 */
export default function MemoryManagerPanel({
  memories,
  loading,
  onAddMemory,
  onDeleteMemory,
}) {
  const [filterCat, setFilterCat] = useState('ALL')
  const [newCategory, setNewCategory] = useState('PREFERENCE')
  const [newContent, setNewContent] = useState('')
  const [saving, setSaving] = useState(false)
  const [deletingId, setDeletingId] = useState(null)

  const filtered =
    filterCat === 'ALL'
      ? memories
      : memories.filter((m) => (m.category || 'GENERAL').toUpperCase() === filterCat)

  const handleSubmit = async (e) => {
    e.preventDefault()
    if (!newContent.trim() || saving) return
    setSaving(true)
    try {
      const ok = await onAddMemory(newCategory, newContent.trim())
      if (ok) setNewContent('')
    } finally {
      setSaving(false)
    }
  }

  const handleDelete = async (id) => {
    setDeletingId(id)
    try {
      await onDeleteMemory(id)
    } finally {
      setDeletingId(null)
    }
  }

  return (
    <div className="memory-panel">
      <p className="memory-intro">
        管家会在对话与日程建议中自动参考以下偏好，你可以随时补充或删除不准确的记录。
      </p>

      <form onSubmit={handleSubmit} className="memory-add-form">
        <div className="memory-add-top">
          <select
            className="project-select memory-cat-select"
            value={newCategory}
            onChange={(e) => setNewCategory(e.target.value)}
            aria-label="记忆分类"
          >
            <option value="PREFERENCE">偏好</option>
            <option value="HABIT">习惯</option>
            <option value="SCHEDULE">日程</option>
            <option value="GENERAL">常规</option>
          </select>
          <input
            type="text"
            className="drawer-input memory-add-input"
            placeholder="例如：周五下午尽量不排深度开发任务..."
            value={newContent}
            maxLength={300}
            onChange={(e) => setNewContent(e.target.value)}
          />
        </div>
        <button
          type="submit"
          className="primary-btn memory-add-btn"
          disabled={saving || !newContent.trim()}
        >
          {saving ? '保存中...' : '添加记忆'}
        </button>
      </form>

      <div className="memory-filter-row">
        {MEMORY_CATEGORIES.map((cat) => {
          const count =
            cat.key === 'ALL'
              ? memories.length
              : memories.filter((m) => (m.category || 'GENERAL').toUpperCase() === cat.key).length
          return (
            <button
              key={cat.key}
              type="button"
              className={`memory-filter-pill ${filterCat === cat.key ? 'active' : ''}`}
              onClick={() => setFilterCat(cat.key)}
            >
              <span>{cat.label}</span>
              <span className="memory-filter-count">{count}</span>
            </button>
          )
        })}
      </div>

      {loading ? (
        <div className="empty-column-hint">正在加载记忆库...</div>
      ) : filtered.length === 0 ? (
        <div className="empty-column-hint">
          {filterCat === 'ALL' ? '暂无长期记忆，可在上方手动添加或通过对话自动学习' : '该分类下暂无记忆'}
        </div>
      ) : (
        <div className="memory-list">
          {filtered.map((mem) => {
            const catKey = (mem.category || 'GENERAL').toUpperCase()
            const catLabel = CATEGORY_LABEL_MAP[catKey] || catKey
            return (
              <div key={mem.id} className="memory-item">
                <div className="memory-item-main">
                  <div className="memory-item-meta">
                    <span className={`memory-cat-badge cat-${catKey.toLowerCase()}`}>{catLabel}</span>
                    <span className="memory-source-tag">
                      {mem.source === 'USER_CHAT' ? '对话学习' : '手动添加'}
                    </span>
                  </div>
                  <p className="memory-item-content">{mem.content}</p>
                </div>
                <button
                  type="button"
                  className="icon-btn memory-delete-btn"
                  title="删除该条记忆"
                  aria-label="删除记忆"
                  disabled={deletingId === mem.id}
                  onClick={() => handleDelete(mem.id)}
                >
                  <svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
                    <line x1="18" y1="6" x2="6" y2="18" />
                    <line x1="6" y1="6" x2="18" y2="18" />
                  </svg>
                </button>
              </div>
            )
          })}
        </div>
      )}
    </div>
  )
}
