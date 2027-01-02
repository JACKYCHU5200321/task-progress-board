/**
 * 内联两阶段 Diff 确认卡片（PendingActionCard）
 * 解析 beforeJson / afterJson 关键字段差异，提供「确认执行」与「取消」操作。
 */

const ACTION_META = {
  CREATE_TASK: { label: '新建任务', tone: 'emerald' },
  UPDATE_TASK: { label: '修改任务', tone: 'accent' },
  COMPLETE_TASK: { label: '完成任务', tone: 'emerald' },
  TRASH_TASK: { label: '移入回收站', tone: 'crimson' },
  UPDATE_PROJECT: { label: '修改项目', tone: 'accent' },
  TRASH_PROJECT: { label: '项目移入回收站', tone: 'crimson' },
}

const STATUS_LABELS = {
  TODO: '待办',
  IN_PROGRESS: '进行中',
  DONE: '已完成',
}

const FIELD_LABELS = {
  title: '标题',
  name: '项目名',
  icon: '图标',
  status: '状态',
  projectId: '所属项目',
  dueDate: '截止时间',
  wechatRemindAt: '云端提醒',
  description: '备注',
}

const DIFF_FIELDS = ['title', 'name', 'icon', 'status', 'projectId', 'dueDate', 'wechatRemindAt', 'description']

function safeParseJson(str) {
  if (!str) return null
  try {
    const parsed = JSON.parse(str)
    return parsed && typeof parsed === 'object' ? parsed : null
  } catch {
    return null
  }
}

function formatFieldValue(field, value, projectMap) {
  if (value === null || value === undefined || value === '') return '未设置'
  if (field === 'status') return STATUS_LABELS[value] || String(value)
  if (field === 'projectId') {
    const proj = projectMap?.get(Number(value))
    return proj ? `${proj.icon} ${proj.name}` : `项目 #${value}`
  }
  if (field === 'dueDate' || field === 'wechatRemindAt') {
    const d = new Date(value)
    if (!Number.isNaN(d.getTime())) {
      return d.toLocaleString('zh-CN', {
        month: 'short',
        day: 'numeric',
        hour: '2-digit',
        minute: '2-digit',
        hour12: false,
      })
    }
  }
  return String(value)
}

function formatRemainingTtl(expiresAtStr, nowMs) {
  if (!expiresAtStr) return ''
  const expMs = new Date(expiresAtStr).getTime()
  if (Number.isNaN(expMs)) return ''
  const diffMin = Math.ceil((expMs - nowMs) / 60_000)
  if (diffMin <= 0) return '即将过期'
  return `${diffMin} 分钟内有效`
}

export default function PendingActionCard({
  action,
  projectMap,
  nowMs,
  busy,
  onConfirm,
  onReject,
}) {
  const meta = ACTION_META[action.actionType] || { label: '变更提案', tone: 'accent' }
  const beforeObj = safeParseJson(action.beforeJson)
  const afterObj = safeParseJson(action.afterJson)
  const ttlText = formatRemainingTtl(action.expiresAt, nowMs)

  const diffRows = []
  for (const field of DIFF_FIELDS) {
    const hasBefore = beforeObj && Object.prototype.hasOwnProperty.call(beforeObj, field)
    const hasAfter = afterObj && Object.prototype.hasOwnProperty.call(afterObj, field)
    if (!hasBefore && !hasAfter) continue

    const bVal = hasBefore ? beforeObj[field] : null
    const aVal = hasAfter ? afterObj[field] : null

    if (action.actionType === 'CREATE_TASK') {
      if (aVal !== null && aVal !== undefined && aVal !== '') {
        diffRows.push({
          field,
          label: FIELD_LABELS[field] || field,
          beforeText: null,
          afterText: formatFieldValue(field, aVal, projectMap),
        })
      }
      continue
    }

    if (action.actionType === 'TRASH_TASK' || action.actionType === 'TRASH_PROJECT') {
      if (bVal !== null && bVal !== undefined && bVal !== '') {
        diffRows.push({
          field,
          label: FIELD_LABELS[field] || field,
          beforeText: formatFieldValue(field, bVal, projectMap),
          afterText: '移入回收站',
        })
      }
      continue
    }

    const bFormatted = formatFieldValue(field, bVal, projectMap)
    const aFormatted = formatFieldValue(field, aVal, projectMap)
    if (bFormatted !== aFormatted) {
      diffRows.push({
        field,
        label: FIELD_LABELS[field] || field,
        beforeText: bFormatted,
        afterText: aFormatted,
      })
    }
  }

  return (
    <div className={`diff-card tone-${meta.tone}`}>
      <div className="diff-card-header">
        <span className={`diff-type-badge tone-${meta.tone}`}>{meta.label}</span>
        {ttlText && <span className="diff-ttl">{ttlText}</span>}
      </div>

      <p className="diff-summary">{action.summary}</p>

      {diffRows.length > 0 && (
        <div className="diff-rows">
          {diffRows.map((row) => (
            <div key={row.field} className="diff-row">
              <span className="diff-field-label">{row.label}</span>
              <div className="diff-values">
                {row.beforeText !== null && (
                  <>
                    <span className="diff-before">{row.beforeText}</span>
                    <span className="diff-arrow" aria-hidden="true">→</span>
                  </>
                )}
                <span className="diff-after">{row.afterText}</span>
              </div>
            </div>
          ))}
        </div>
      )}

      <div className="diff-card-actions">
        <button
          type="button"
          className="pill-action-btn"
          disabled={busy}
          onClick={() => onReject(action.id)}
        >
          取消
        </button>
        <button
          type="button"
          className="primary-btn diff-confirm-btn"
          disabled={busy}
          onClick={() => onConfirm(action.id)}
        >
          {busy ? '执行中...' : '确认执行'}
        </button>
      </div>
    </div>
  )
}
