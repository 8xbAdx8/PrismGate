export type Turn = { role: 'user' | 'assistant'; content: string; complete?: boolean }

export function buildContext(messages: Turn[], history: boolean, system: string) {
  const context: { role: string; content: string }[] = history
    ? messages.filter(m => m.complete).map(({ role, content }) => ({ role, content }))
    : []
  if (system.trim()) context.unshift({ role: 'system', content: system.trim() })
  return context
}
