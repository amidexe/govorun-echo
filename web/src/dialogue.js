// The original stays verbatim. Each row has a UTF-16 start, an optional
// speaker (empty means unknown) and optionally one letter to capitalize.
export function dialogueRows(note) {
  const { text, turns } = note
  if (!Array.isArray(turns) || !turns.length || !text || note.originalName === 'Текст' ||
      turns[0]?.[0] !== 0 || turns[0]?.length < 2) return null
  const rows = []
  for (let i = 0; i < turns.length; i++) {
    const row = turns[i]
    if (!Array.isArray(row) || row.length < 1 || row.length > 3) return null
    const [start, label, upper] = row
    const number = Number.isInteger(label) && label > 0 && label <= 10000 ? label : null
    const name = number ? 'Собеседник ' + number : label
    const end = i + 1 === turns.length ? text.length : turns[i + 1]?.[0]
    if (!Number.isInteger(start) || !Number.isInteger(end) || end <= start || end > text.length ||
        (start && !/\s/u.test(text[start - 1])) ||
        (row.length >= 2 && (typeof name !== 'string' || name.length > 64 || /[\r\n]/.test(name)))) return null
    let body = text.slice(start, end).trimEnd()
    if (row.length === 3) {
      if (!Number.isInteger(upper) || upper < start || upper >= start + body.length) return null
      body = text.slice(start, upper) + text[upper].toUpperCase() + body.slice(upper - start + 1)
    }
    if (!body) return null
    if (name !== undefined) body = body.replace(/^—(?:\s+|$)/u, '')
    rows.push({ name, number, body })
  }
  return rows
}

const escapeLabel = (label) => label.replace(/[\\*_~\[\]<>\x60|&!]/g, '\\$&')
export function dialogueText(note, markdown) {
  return dialogueRows(note)?.map(({ name, body }) => {
    if (name === undefined) return body
    if (!name) return '— ' + body
    const heading = markdown ? '**' + escapeLabel(name) + ':**' : name + ':'
    return heading + ' ' + body
  }).join(markdown ? '\n\n' : '\n')
}
