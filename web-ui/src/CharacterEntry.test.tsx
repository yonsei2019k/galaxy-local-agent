import { act } from 'react'
import { createRoot } from 'react-dom/client'
import type { Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import App from './App'
import { SNAPSHOT_EVENT, postIntent } from './bridge'
import type { Snapshot } from './bridge'

const base: Snapshot = {
  threadId: 'thread-a', branchId: 'branch-a', ready: true, draft: '', busy: false, singleConversation: true,
  status: '', modelId: 'auto', modelLabel: '자동 선택', composerEpoch: 0,
  activeRunId: null, actionEpoch: 1, messages: [], tasks: [],
  threads: [{ id: 'thread-a', title: '대화 A', selected: true }],
  models: [{ id: 'auto', label: '자동 선택' }],
  character: { variant: 'bear', color: 'butter', expr: 'basic' },
}

const postMessage = vi.fn<(message: string) => void>()
let host: HTMLDivElement
let root: Root
const requests = () => postMessage.mock.calls.map(([message]) => JSON.parse(message))
const show = (value: Partial<Snapshot> = {}) =>
  act(() => { window.dispatchEvent(new CustomEvent(SNAPSHOT_EVENT, { detail: { ...base, ...value } })) })
const picker = () => host.querySelector<HTMLDialogElement>('dialog.character-sheet')!
const menu = () => host.querySelector<HTMLDialogElement>('dialog.zu-sheet[aria-label$=" 메뉴"]')!
const byText = (text: string) => [...host.querySelectorAll('button')].find(item => item.textContent?.trim() === text)
const shownAcks = () => requests().filter(item => item.action === 'characterPickerShown')

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true)
  vi.stubGlobal('matchMedia', vi.fn((media: string) => ({ matches: false, media, addEventListener: vi.fn(), removeEventListener: vi.fn() })))
  host = document.createElement('div')
  document.body.append(host)
  root = createRoot(host)
  window.ziphapNative = { postMessage }
  act(() => { root.render(<App />) })
})

afterEach(() => {
  act(() => root.unmount())
  host.remove()
  delete window.ziphapNative
  postMessage.mockReset()
  vi.unstubAllGlobals()
})

describe('character entry points', () => {
  it('opens the character menu from the header 집순이 and the picker from its 모습·이름 바꾸기 pill', () => {
    show()
    const button = host.querySelector<HTMLButtonElement>('.character-button')!
    expect(button.getAttribute('aria-label')).toBe('집순이 메뉴 열기')
    // The pencil badge is gone; the sheet has an explicit pill instead.
    expect(button.querySelector('.character-edit-badge')).toBeNull()
    expect(menu().hasAttribute('open')).toBe(false)
    act(() => { button.click() })
    expect(menu().hasAttribute('open')).toBe(true)
    expect(menu().querySelector('.character-menu-name')?.textContent).toBe('집순이')
    act(() => { byText('모습·이름 바꾸기')!.click() })
    expect(menu().hasAttribute('open')).toBe(false)
    expect(picker().hasAttribute('open')).toBe(true)
    expect(picker().getAttribute('aria-label')).toBe('집순이 모습·이름 바꾸기')
  })

  it('opens the same picker from the empty chat button', () => {
    show()
    const change = byText('모습·이름 바꾸기')!
    expect(change.classList.contains('welcome-character-change')).toBe(true)
    act(() => { change.click() })
    expect(picker().hasAttribute('open')).toBe(true)
    expect(host.querySelectorAll('dialog.character-sheet')).toHaveLength(1)
  })

  it('opens the picker once from the native flag and acknowledges it so the host clears it', () => {
    show()
    expect(picker().hasAttribute('open')).toBe(false)
    show({ openCharacterPicker: 3 })
    expect(picker().hasAttribute('open')).toBe(true)
    expect(shownAcks()).toEqual([expect.objectContaining({ action: 'characterPickerShown', payload: { epoch: 3 } })])
    show({ openCharacterPicker: 3 })
    expect(shownAcks()).toHaveLength(1)
    // Host cleared the flag: the picker stays as the owner left it, and nothing is sent again.
    show()
    expect(shownAcks()).toHaveLength(1)
    act(() => { picker().dispatchEvent(new Event('close')) })
    expect(picker().hasAttribute('open')).toBe(false)
    show({ openCharacterPicker: 4 })
    expect(picker().hasAttribute('open')).toBe(true)
    expect(shownAcks().at(-1)?.payload).toEqual({ epoch: 4 })
  })

  it('renames the character through setCharacter with a validated name and shows it everywhere', () => {
    show({ messages: [{ id: 'a1', role: 'assistant', text: '안녕하세요.' }] })
    act(() => { host.querySelector<HTMLButtonElement>('.character-button')!.click() })
    act(() => { byText('모습·이름 바꾸기')!.click() })
    const field = picker().querySelector<HTMLInputElement>('.character-name input')!
    expect(picker().querySelector('.character-name label')?.textContent).toBe('이름')
    expect(field.placeholder).toBe('집순이')
    const type = (value: string) => act(() => {
      const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!
      setter.call(field, value)
      field.dispatchEvent(new Event('input', { bubbles: true }))
    })
    const save = picker().querySelector<HTMLButtonElement>('.character-name button[type="submit"]')!
    // Rejected: too long, quotes, control characters, emoji, double spaces. Nothing is sent and the hint says why.
    for (const bad of ['열세글자가넘는아주긴이름이에요', '"콩이"', '콩\u0007이', '콩이🐻', '콩  이']) {
      type(bad)
      expect(field.getAttribute('aria-invalid')).toBe('true')
      expect(save.disabled).toBe(true)
      act(() => { picker().querySelector('form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true })) })
    }
    expect(requests().filter(item => item.action === 'setCharacter')).toEqual([])
    // Live preview, then trimmed and saved through the existing setCharacter path.
    type('  콩이 2호 ')
    expect(picker().querySelector('.character-name-preview')?.textContent).toBe('콩이 2호')
    act(() => { save.click() })
    expect(requests().filter(item => item.action === 'setCharacter')).toEqual([
      expect.objectContaining({ action: 'setCharacter', payload: { field: 'name', value: '콩이 2호' } })])
    // The host echoes the saved name: header button, header title, empty state face and answer author use it.
    show({ threads: [{ id: 'thread-a', title: '콩이 2호', selected: true }], character: { ...base.character!, name: '콩이 2호' },
      messages: [{ id: 'a1', role: 'assistant', text: '안녕하세요.' }] })
    expect(host.querySelector('.character-button')?.getAttribute('aria-label')).toBe('콩이 2호 메뉴 열기')
    expect(host.querySelector('.topbar-title')?.textContent).toBe('콩이 2호')
    expect(host.querySelector('.message-label')?.textContent?.trim()).toBe('콩이 2호')
    expect(host.querySelector('[aria-label="콩이 2호 답변"]')).not.toBeNull()
  })

  it('shows the name on the empty state face and the drawer card, and falls back to 집순이 without one', () => {
    show({ character: { ...base.character!, name: '모모' } })
    expect(host.querySelector('.welcome-hero svg.character')?.getAttribute('aria-label')).toBe('모모')
    expect(host.querySelector('.desktop-sidebar [data-testid="drawer-me-card"]')?.textContent).toContain('모모')
    show()
    expect(host.querySelector('.welcome-hero svg.character')?.getAttribute('aria-label')).toBe('집순이')
    expect(host.querySelector('.desktop-sidebar [data-testid="drawer-me-card"]')?.textContent).toContain('집순이')
  })

  it('rejects a name the host would refuse before it reaches the bridge', () => {
    for (const value of ['', ' ', 'a'.repeat(13), '이름\n둘', "it's", '콩이🐻', '콩  이', ' 콩이']) {
      expect(postIntent(base, { action: 'setCharacter', payload: { field: 'name', value } })).toBe(false)
    }
  })

  it('rejects an acknowledgement for another epoch', () => {
    expect(postIntent({ ...base, openCharacterPicker: 5 }, { action: 'characterPickerShown', payload: { epoch: 4 } })).toBe(false)
    expect(postIntent(base, { action: 'characterPickerShown', payload: { epoch: 5 } })).toBe(false)
  })
})
