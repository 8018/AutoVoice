import { expect, it } from 'vitest'

it('keeps the retired v1 quality dashboard stylesheet and selectors out of telemetry', () => {
  const styles = import.meta.glob<string>('./**/*.css', { query: '?raw', import: 'default', eager: true })
  expect(styles).toHaveProperty(['./index.css'])
  for (const [path, css] of Object.entries(styles)) {
    expect(path).not.toMatch(/\/quality\.css$/i)
    expect(css, path).not.toMatch(/\.(?:qcontrols|qcolumns|qcards|qmetrics)\b/)
  }
})
