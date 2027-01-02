/**
 * 纯 React 节点轻量 Markdown 渲染器（零 dangerouslySetInnerHTML，100% 防 XSS）
 * 支持：GFM 表格、标题（# ~ ####）、无序/有序列表、围栏代码块、行内代码与加粗。
 */

function renderInline(text, keyPrefix) {
  if (!text) return null
  const nodes = []
  // 匹配行内代码 `...` 或加粗 **...**
  const tokenRegex = /(`[^`]+`|\*\*[^*]+\*\*)/g
  let lastIndex = 0
  let match
  let idx = 0

  while ((match = tokenRegex.exec(text)) !== null) {
    if (match.index > lastIndex) {
      nodes.push(text.slice(lastIndex, match.index))
    }
    const token = match[0]
    if (token.startsWith('`') && token.endsWith('`')) {
      nodes.push(
        <code key={`${keyPrefix}-c-${idx}`} className="butler-md-inline-code">
          {token.slice(1, -1)}
        </code>
      )
    } else if (token.startsWith('**') && token.endsWith('**')) {
      nodes.push(
        <strong key={`${keyPrefix}-b-${idx}`}>
          {token.slice(2, -2)}
        </strong>
      )
    }
    lastIndex = match.index + token.length
    idx += 1
  }

  if (lastIndex < text.length) {
    nodes.push(text.slice(lastIndex))
  }
  return nodes.length > 0 ? nodes : text
}

function splitTableRow(line) {
  const trimmed = line.trim().replace(/^\|/, '').replace(/\|$/, '')
  return trimmed.split('|').map((cell) => cell.trim())
}

function isTableSeparator(line) {
  const trimmed = line.trim()
  if (!trimmed.includes('|')) return false
  const cells = splitTableRow(trimmed)
  return cells.length > 0 && cells.every((c) => /^:?-{2,}:?$/.test(c))
}

function isTableRow(line) {
  const trimmed = line.trim()
  return trimmed.includes('|') && splitTableRow(trimmed).length >= 2
}

export default function MarkdownMessage({ content }) {
  if (!content) return null
  const lines = String(content).replace(/\r\n/g, '\n').split('\n')
  const blocks = []
  let i = 0
  let blockKey = 0

  while (i < lines.length) {
    const line = lines[i]
    const trimmed = line.trim()

    // 空行跳过
    if (!trimmed) {
      i += 1
      continue
    }

    // 1. 围栏代码块 ```
    if (trimmed.startsWith('```')) {
      const lang = trimmed.slice(3).trim()
      const codeLines = []
      i += 1
      while (i < lines.length && !lines[i].trim().startsWith('```')) {
        codeLines.push(lines[i])
        i += 1
      }
      if (i < lines.length) i += 1
      blocks.push(
        <pre key={`code-${blockKey++}`} className="butler-md-pre">
          {lang && <span className="butler-md-code-lang">{lang}</span>}
          <code>{codeLines.join('\n')}</code>
        </pre>
      )
      continue
    }

    // 2. GFM 表格（表头行 + 分隔行）
    if (isTableRow(line) && i + 1 < lines.length && isTableSeparator(lines[i + 1])) {
      const headers = splitTableRow(line)
      const bodyRows = []
      i += 2
      while (i < lines.length && lines[i].trim() && isTableRow(lines[i])) {
        bodyRows.push(splitTableRow(lines[i]))
        i += 1
      }
      const key = `tbl-${blockKey++}`
      blocks.push(
        <div key={key} className="butler-md-table-wrap">
          <table className="butler-md-table">
            <thead>
              <tr>
                {headers.map((h, ci) => (
                  <th key={`${key}-h-${ci}`}>{renderInline(h, `${key}-h-${ci}`)}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {bodyRows.map((row, ri) => (
                <tr key={`${key}-r-${ri}`}>
                  {headers.map((_, ci) => (
                    <td key={`${key}-c-${ri}-${ci}`}>
                      {renderInline(row[ci] ?? '', `${key}-c-${ri}-${ci}`)}
                    </td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )
      continue
    }

    // 3. 标题 # ~ ####
    const headingMatch = trimmed.match(/^(#{1,4})\s+(.+)$/)
    if (headingMatch) {
      const level = headingMatch[1].length
      const text = headingMatch[2]
      const key = `h-${blockKey++}`
      blocks.push(
        <div key={key} className={`butler-md-heading level-${level}`}>
          {renderInline(text, key)}
        </div>
      )
      i += 1
      continue
    }

    // 4. 无序列表 (- / * / •)
    if (/^[-*•]\s+/.test(trimmed)) {
      const items = []
      while (i < lines.length && /^[-*•]\s+/.test(lines[i].trim())) {
        items.push(lines[i].trim().replace(/^[-*•]\s+/, ''))
        i += 1
      }
      const key = `ul-${blockKey++}`
      blocks.push(
        <ul key={key} className="butler-md-list">
          {items.map((item, idx) => (
            <li key={`${key}-${idx}`}>{renderInline(item, `${key}-${idx}`)}</li>
          ))}
        </ul>
      )
      continue
    }

    // 5. 有序列表 (1. / 2.)
    if (/^\d+\.\s+/.test(trimmed)) {
      const items = []
      while (i < lines.length && /^\d+\.\s+/.test(lines[i].trim())) {
        items.push(lines[i].trim().replace(/^\d+\.\s+/, ''))
        i += 1
      }
      const key = `ol-${blockKey++}`
      blocks.push(
        <ol key={key} className="butler-md-list ordered">
          {items.map((item, idx) => (
            <li key={`${key}-${idx}`}>{renderInline(item, `${key}-${idx}`)}</li>
          ))}
        </ol>
      )
      continue
    }

    // 6. 普通段落（合并相邻非特殊行）
    const paraLines = []
    while (
      i < lines.length &&
      lines[i].trim() &&
      !lines[i].trim().startsWith('```') &&
      !/^#{1,4}\s+/.test(lines[i].trim()) &&
      !/^[-*•]\s+/.test(lines[i].trim()) &&
      !/^\d+\.\s+/.test(lines[i].trim()) &&
      !(isTableRow(lines[i]) && i + 1 < lines.length && isTableSeparator(lines[i + 1]))
    ) {
      paraLines.push(lines[i])
      i += 1
    }
    const key = `p-${blockKey++}`
    blocks.push(
      <p key={key} className="butler-md-p">
        {paraLines.map((pLine, idx) => (
          <span key={`${key}-${idx}`}>
            {idx > 0 && <br />}
            {renderInline(pLine, `${key}-${idx}`)}
          </span>
        ))}
      </p>
    )
  }

  return <div className="butler-md">{blocks}</div>
}
