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
    expect(node.textContent).toContain(kind === 'web' ? '자료 일부 표시' : '일부 결과')
    await act(async () => root.unmount())
  })

  it('keeps web links visible and lets readers expand the original excerpt', async () => {
    const node = document.createElement('div')
    const root = createRoot(node)
    await act(async () => {
      root.render(createElement(ObservedResults, { card: { kind: 'web',
        rows: [{ title: 'Source title', link: 'https://example.com/', excerpt: 'Long original excerpt' }] } }))
    })
    const disclosure = node.querySelector('details')
    expect(disclosure?.open).toBe(false)
    expect(disclosure?.querySelector('summary')?.textContent).toBe('본문 발췌 보기')
    expect(disclosure?.querySelector('p')?.textContent).toBe('Long original excerpt')
    expect(node.querySelector('a')?.closest('details')).toBeNull()
    expect(node.querySelector('a')?.getAttribute('href')).toBe('https://example.com/')
    await act(async () => root.unmount())
  })
})
