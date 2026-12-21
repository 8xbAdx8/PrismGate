// Node 24. One streaming measurement per endpoint, without printing prompt or response.
import { performance } from 'node:perf_hooks'

async function measure(label, base, model, apiKey) {
  const start = performance.now()
  const response = await fetch(new URL('/v1/chat/completions', base), {
    method: 'POST',
    signal: AbortSignal.timeout(60_000),
    redirect: 'error',
    headers: {
      'Content-Type': 'application/json',
      ...(apiKey ? {Authorization: 'Bearer ' + apiKey} : {})
    },
    body: JSON.stringify({ model, stream: true, temperature: 0.8,
      messages: [{ role: 'user', content: 'PrismGate streaming benchmark' }] })
  })
  if (!response.ok) throw new Error(label + ' HTTP ' + response.status)
  const headersMs = performance.now() - start
  let rest = '', ttftMs, done = false
  for await (const data of response.body.pipeThrough(new TextDecoderStream())) {
    const lines = (rest + data).split(/\r?\n/)
    rest = lines.pop()
    for (const line of lines) {
      if (!line.startsWith('data:')) continue
      const payload = line.slice(5).trim()
      if (!payload) continue
      if (payload === '[DONE]') { done = true; continue }
      const delta = JSON.parse(payload).choices?.[0]?.delta
      if (delta?.content || delta?.reasoning_content || delta?.tool_calls?.length)
        ttftMs ??= performance.now() - start
    }
  }
  if (!done || ttftMs == null) throw new Error(label + ' incomplete SSE')
  return { label, headersMs, ttftMs, totalMs: performance.now() - start }
}
const { GATEWAY_URL, MOCK_PRIMARY_URL, API_KEY } = process.env
if (!API_KEY) throw new Error('Set API_KEY for the local test tenant')
console.table([
  await measure('direct', MOCK_PRIMARY_URL || 'http://127.0.0.1:9001', 'mock-gpt-4o-mini-primary'),
  await measure('gateway', GATEWAY_URL || 'http://127.0.0.1:3000', 'gpt-4o-mini', API_KEY)
])
