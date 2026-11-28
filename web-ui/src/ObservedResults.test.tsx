import { act, createElement } from 'react'
import { createRoot } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ObservedResults } from './ObservedResults'
import { RESULT_KINDS } from './bridge'

describe('observed result cards', () => {
  beforeEach(() => vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true))
  afterEach(() => vi.unstubAllGlobals())

  it.each(RESULT_KINDS)('shows host facts for %s', async kind => {
    const node = document.createElement('div')
    const root = createRoot(node)
    await act(async () => {
      root.render(createElement(ObservedResults, { card: { kind, partial: true,
        rows: [{ title: '테스트 자료', detail: '번호 끝 5678', excerpt: '<script>내용</script>' }] } }))
    })
    expect(node.querySelector('section')?.classList.contains(`observed-results--${kind}`)).toBe(true)
    expect(node.querySelector('li')?.textContent).toContain('번호 끝 5678')
    expect(node.querySelector('script')).toBeNull()
    expect(node.textContent).toContain('일부 결과')
    await act(async () => root.unmount())
  })
})
