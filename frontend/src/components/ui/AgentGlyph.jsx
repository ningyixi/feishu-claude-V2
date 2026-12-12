import './AgentGlyph.css'

// Use the useful part of "feishu-..." and keep the same identity in Router.
function initials(name) {
  const text = name?.trim().replace(/^feishu[-_ ]*/i, '')
  if (!text) return '?'
  const first = Array.from(text)[0]
  if (!/^[a-z0-9]/i.test(first)) return first
  const words = text.split(/[-_ .]+|(?<=[a-z])(?=[A-Z])/)
  return (first + (words[1]?.[0] || text[1] || '')).toUpperCase()
}

export default function AgentGlyph({ id, name, size = 36 }) {
  return <span className="agent-glyph" aria-hidden="true" data-hue={Number(id) % 6}
    style={{ width: size, height: size, fontSize: size * .39 }}>{initials(name)}</span>
}
