import { useState } from 'react'

/**
 * Apple Liquid Glass 全屏访问解锁页
 * 当后端开启 APP_ACCESS_TOKEN 鉴权且当前会话未通过校验时展示。
 */
export default function LockScreen({ theme, onToggleTheme, onVerify, initialError = '' }) {
  const [token, setToken] = useState('')
  const [submitting, setSubmitting] = useState(false)
  const [errorMsg, setErrorMsg] = useState(initialError)

  const handleSubmit = async (e) => {
    e.preventDefault()
    if (!token.trim() || submitting) return
    setErrorMsg('')
    setSubmitting(true)
    try {
      const ok = await onVerify(token.trim())
      if (!ok) {
        setErrorMsg('访问口令不正确，请重新输入')
      }
    } catch (err) {
      setErrorMsg(err?.message || '验证服务暂不可用，请稍后重试')
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <div className="studio-shell lock-screen-shell" data-theme={theme}>
      <div className="lock-screen-topbar">
        <div className="brand-logo" style={{ cursor: 'default' }}>
          <span className="brand-mark" style={{ padding: 0, overflow: 'hidden', background: '#111311' }}>
            <img
              src="/actiduo-icon.png"
              alt="ActiDuo"
              style={{ width: '100%', height: '100%', objectFit: 'cover', display: 'block' }}
            />
          </span>
          <span className="brand-name">ActiDuo</span>
        </div>

        <button
          type="button"
          className="icon-btn"
          title={theme === 'light' ? '切换深色模式' : '切换浅色模式'}
          onClick={onToggleTheme}
        >
          {theme === 'light' ? (
            <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
              <path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z" />
            </svg>
          ) : (
            <svg viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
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
        </button>
      </div>

      <main className="lock-screen-center">
        <div className="lock-card">
          <div className="lock-icon-badge" aria-hidden="true">
            <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
              <rect x="3" y="11" width="18" height="11" rx="2" ry="2" />
              <path d="M7 11V7a5 5 0 0 1 10 0v4" />
            </svg>
          </div>

          <div className="lock-header-copy">
            <h1>工作区已受口令保护</h1>
            <p>输入访问口令以解锁 ActiDuo 日程看板与云端提醒服务。</p>
          </div>

          <form onSubmit={handleSubmit} className="lock-form">
            <div className="home-ai-box lock-input-box">
              <svg className="home-ai-leading-icon" viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                <circle cx="7.5" cy="15.5" r="4.5" />
                <path d="m21 2-9.6 9.6" />
                <path d="m15.5 7.5 3 3L22 7l-3-3" />
              </svg>
              <input
                type="password"
                className="home-ai-input"
                placeholder="请输入访问口令..."
                value={token}
                autoFocus
                autoComplete="current-password"
                onChange={(e) => {
                  setToken(e.target.value)
                  if (errorMsg) setErrorMsg('')
                }}
              />
            </div>

            {errorMsg && <div className="lock-error-msg" role="alert">{errorMsg}</div>}

            <button
              type="submit"
              className="primary-btn lock-submit-btn"
              disabled={submitting || !token.trim()}
            >
              {submitting ? '正在验证...' : '解锁工作区'}
            </button>
          </form>
        </div>
      </main>
    </div>
  )
}
