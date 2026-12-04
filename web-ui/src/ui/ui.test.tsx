import { act } from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { renderToStaticMarkup } from 'react-dom/server'
import { afterEach, beforeEach, expect, test, vi } from 'vitest'
import { ComponentPreview } from './ComponentPreview'
import { ScreenMirror, mirrorScreens } from './ScreenMirrors'
import { LargeTitle, ListGroup, ListRow, Pill, Sheet, StatusChip, TopBar, TopBarTitle } from '.'

let host: HTMLDivElement
let root: Root

beforeEach(() => {
  ;(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  host = document.createElement('div')
  document.body.append(host)
  root = createRoot(host)
})

afterEach(() => {
  act(() => root.unmount())
  host.remove()
})

function render(node: React.ReactNode) {
  act(() => root.render(node))
}

test('top bar has a named left button, a centre slot and at most one action', () => {
  const onLeading = vi.fn()
  render(<TopBar leading="menu" leadingLabel="메뉴" onLeading={onLeading} center={<TopBarTitle>대화</TopBarTitle>}
    action={<Pill kind="secondary" size="small">수동 설정</Pill>} />)
  const left = host.querySelector<HTMLButtonElement>('.zu-iconbutton')!
  expect(left.getAttribute('aria-label')).toBe('메뉴')
  expect(left.querySelector('[data-icon="menu"]')).not.toBeNull()
  act(() => left.click())
  expect(onLeading).toHaveBeenCalledOnce()
  expect(host.querySelector('.zu-topbar-center h1')?.textContent).toBe('대화')
  expect(host.querySelectorAll('.zu-topbar-end > *')).toHaveLength(1)
  render(<TopBar leading="back" leadingLabel="뒤로" onLeading={() => {}} />)
  expect(host.querySelector('[data-icon="back"]')).not.toBeNull()
})

test('large title is one heading with optional secondary text', () => {
  const html = renderToStaticMarkup(<LargeTitle subtitle="모습 · 한 일">나의 집순이</LargeTitle>)
  expect(html).toContain('<h1>나의 집순이</h1>')
  expect(html).toContain('<p>모습 · 한 일</p>')
})

test('list rows lead with a clay icon and show at most one trailing item', () => {
  const onClick = vi.fn()
  render(<ListGroup label="보관함">
    <ListRow clay="pdf" title="이수증.pdf" secondary="어제 · 교육 영상" onClick={onClick} />
    <ListRow clay="computer" title="내 컴퓨터" trailing={{ chip: { label: '연결됨', tone: 'ok' } }} />
    <ListRow clay="update" title="업데이트" trailing={{ value: '0.2.85' }} />
    <ListRow clay="voice" title="음성" disabled onClick={onClick} />
  </ListGroup>)
  const rows = [...host.querySelectorAll<HTMLElement>('.zu-row')]
  expect(rows).toHaveLength(4)
  for (const row of rows) expect(row.firstElementChild?.getAttribute('data-clay')).toBeTruthy()
  expect(rows[0].tagName).toBe('BUTTON')
  expect(rows[0].querySelector('.zu-row-chevron')).not.toBeNull()
  expect(rows[0].querySelector('.zu-row-secondary')?.textContent).toBe('어제 · 교육 영상')
  expect(rows[1].tagName).toBe('DIV')
  expect(rows[1].querySelector('.zu-chip--ok')?.textContent).toBe('연결됨')
  expect(rows[1].querySelector('.zu-row-chevron')).toBeNull()
  expect(rows[2].querySelector('.zu-row-value')?.textContent).toBe('0.2.85')
  act(() => rows[0].click())
  expect(onClick).toHaveBeenCalledOnce()
  expect((rows[3] as HTMLButtonElement).disabled).toBe(true)
  expect(host.querySelector('.zu-group-label')?.textContent).toBe('보관함')
})

test('status chips have the three tones', () => {
  for (const tone of ['ok', 'attention', 'neutral'] as const) {
    expect(renderToStaticMarkup(<StatusChip label="상태" tone={tone} />)).toContain(`zu-chip zu-chip--${tone}`)
  }
  expect(renderToStaticMarkup(<StatusChip label="상태" />)).toContain('zu-chip--neutral')
})

test('pills are primary or secondary, regular or small, and plain buttons', () => {
  const primary = renderToStaticMarkup(<Pill icon="plus">새 대화</Pill>)
  expect(primary).toContain('type="button"')
  expect(primary).toContain('class="zu-pill zu-pill--primary"')
  expect(primary).toContain('data-icon="plus"')
  const small = renderToStaticMarkup(<Pill kind="secondary" size="small" fullWidth disabled>접기</Pill>)
  expect(small).toContain('class="zu-pill zu-pill--secondary zu-pill--small zu-pill--full"')
  expect(small).toContain('disabled=""')
})

test('sheet opens with a handle, a title and rows, and the handle closes it', () => {
  const onClose = vi.fn()
  render(<Sheet open title="집순이" onClose={onClose}><ListRow clay="newChat" title="새 대화" onClick={() => {}} /></Sheet>)
  const dialog = host.querySelector('dialog.zu-sheet')!
  expect(dialog.hasAttribute('open')).toBe(true)
  expect(dialog.getAttribute('aria-labelledby')).toBe(dialog.querySelector('.zu-sheet-title')?.id)
  expect(dialog.querySelector('.zu-group-rows .zu-row')).not.toBeNull()
  const handle = dialog.querySelector<HTMLButtonElement>('.zu-sheet-handle')!
  expect(handle.getAttribute('aria-label')).toBe('닫기')
  act(() => handle.click())
  expect(onClose).toHaveBeenCalledOnce()
  render(<Sheet open={false} title="집순이" onClose={onClose}><ListRow title="새 대화" /></Sheet>)
  expect(host.querySelector('dialog.zu-sheet')?.hasAttribute('open')).toBe(false)
})

test('sheet starts focus on its title (or a quiet marker), never on the handle', () => {
  render(<Sheet open title="집순이" onClose={() => {}}><ListRow clay="newChat" title="새 대화" onClick={() => {}} /></Sheet>)
  const titled = host.querySelector('dialog.zu-sheet')!
  expect(document.activeElement).toBe(titled.querySelector('.zu-sheet-title'))
  expect(document.activeElement?.classList.contains('zu-sheet-handle')).toBe(false)
  render(null)
  render(<Sheet open label="메뉴" onClose={() => {}}><ListRow title="새 대화" onClick={() => {}} /></Sheet>)
  const plain = host.querySelector('dialog.zu-sheet')!
  expect(document.activeElement).toBe(plain.querySelector('.zu-sheet-start'))
  // The handle stays a real, named button for keyboard and screen reader users.
  expect(plain.querySelector('.zu-sheet-handle')?.getAttribute('aria-label')).toBe('닫기')
})

test('preview follows the icon rule: clay only leads rows, line icons only inside buttons', () => {
  render(<ComponentPreview sheetOpen />)
  const clays = [...host.querySelectorAll('[data-clay]')]
  const lines = [...host.querySelectorAll('[data-icon]')]
  expect(clays.length).toBeGreaterThan(10)
  expect(lines.length).toBeGreaterThan(5)
  for (const clay of clays) expect(clay.parentElement?.classList.contains('zu-row') && clay.parentElement.firstElementChild === clay).toBe(true)
  for (const line of lines) expect(line.closest('button')).not.toBeNull()
  for (const row of host.querySelectorAll('.zu-row')) {
    const trailing = row.querySelectorAll(':scope > .zu-chip, :scope > .zu-row-value, :scope > .zu-row-chevron')
    expect(trailing.length).toBeLessThanOrEqual(1)
  }
})

test('native screen mirrors use only the shared parts: clay leads rows, no line icon in a row but the chevron', () => {
  for (const screen of mirrorScreens) {
    render(<ScreenMirror screen={screen} />)
    const clays = [...host.querySelectorAll('[data-clay]')]
    expect(clays.length, screen).toBeGreaterThan(3)
    for (const clay of clays) expect(clay.parentElement?.classList.contains('zu-row') && clay.parentElement.firstElementChild === clay, screen).toBe(true)
    for (const icon of host.querySelectorAll('.zu-row [data-icon]')) expect(icon.closest('.zu-row-chevron'), screen).not.toBeNull()
  }
  render(<ScreenMirror screen="capabilities" />)
  expect(host.textContent).toContain('자주 맡는 알바')
  expect(host.textContent).not.toContain('해볼 일 / 앱과 서비스')
})
