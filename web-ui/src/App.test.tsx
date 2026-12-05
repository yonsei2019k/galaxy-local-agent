import { act } from 'react'
import { createRoot } from 'react-dom/client'
import type { Root } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import App from './App'
import { SNAPSHOT_EVENT, postIntent, readSnapshot } from './bridge'
import type { CollaborationMessage, CollaborationSnapshot, Snapshot } from './bridge'
import { CHARACTER_SIZE } from './character/characterSizes'

const base: Snapshot = {
  threadId: 'thread-a', branchId: 'branch-a', ready: true, draft: '', busy: false,
  status: '', modelId: 'auto', modelLabel: '자동 선택', composerEpoch: 0,
  activeRunId: null, actionEpoch: 1, messages: [], tasks: [],
  threads: [{ id: 'thread-a', title: '대화 A', selected: true }, { id: 'thread-b', title: '대화 B', selected: false }],
  models: [{ id: 'auto', label: '자동 선택' }, { id: 'local-test', label: '테스트 모델' }],
}

function running(overrides: Partial<Snapshot> = {}): Snapshot {
  return {
    ...base, busy: true, activeRunId: 'run-a', actionEpoch: 2,
    tasks: [{ id: 'run-a', phase: 'running', label: '테스트 작업', detail: '실행 상세', canCancel: true }], ...overrides,
  }
}

const postMessage = vi.fn<(message: string) => void>()

function requests() {
  return postMessage.mock.calls.map(([message]) => JSON.parse(message))
}

let host: HTMLDivElement
let root: Root

function mount(connected = true) {
  if (connected) window.ziphapNative = { postMessage }
  act(() => { root.render(<App />) })
}

function snapshot(value: unknown) {
  act(() => { window.dispatchEvent(new CustomEvent(SNAPSHOT_EVENT, { detail: value })) })
}

function button(label: string) {
  const element = [...host.querySelectorAll('button')].find(item => (item.getAttribute('aria-label') || item.textContent?.trim()) === label)
  if (!element) throw new Error(`Button missing: ${label}`)
  return element
}

function click(label: string) { act(() => { button(label).click() }) }

describe('live work in the conversation', () => {
  const user = { id: 'request-a', role: 'user', text: '공식 문서에서 확인해줘' } as const
  const missing = { id: 'open-first', label: '웹페이지 열기', detail: '페이지 없음 (404)', state: 'failed' } as const
  const recovered = { id: 'open-second', label: '웹페이지 열기', detail: '공식 문서 · docs.python.org', state: 'verified' } as const
  const plan = ['원래 링크를 열고, 막히면 공식 문서를 찾아볼게요.']
  const task = { ...running().tasks[0], messageId: user.id }

  it('answers with the plan once and adds meaningful progress in the same card', () => {
    mount()
    const text = '강원도 동해안 1월 금요일부터 일요일까지 우리 가족이 묵을 가성비 좋은 숙소를 찾아줘'
    const intro = '가족이 묵을 수 있는 객실을 찾아 인원 추가비까지 포함한 2박 총액을 비교해 드릴게요.'
    const request = { ...user, text }
    const recall = { id: 'recall', label: '개인 기억 검색 · 하는 중', detail: '', state: 'running' } as const
    const progress = { id: 'search', label: '공개 웹 검색 · 하는 중', detail: '예약 가능한 숙소를 확인하고 있어요.', state: 'running' } as const
    const report = { goal: '동해안 가족 숙소 비교', plan: [text, intro, intro], updates: [recall] }
    const active = { ...task, label: text, detail: '개인 기억 검색 · 하는 중', liveReport: report }
    snapshot(running({ messages: [request], tasks: [active] }))
    const card = host.querySelector('#work-run-a')!
    expect(card.querySelector('.live-work-title')?.textContent).toBe(report.goal)
    expect(card.querySelector('.live-work-plan')?.textContent).toBe(intro)
    expect(card.textContent).not.toContain(text)
    expect(card.textContent).not.toContain('개인 기억 검색')
    expect(host.querySelector('.header-work')?.textContent).not.toContain(text)

    snapshot(running({ messages: [request], tasks: [{ ...active, liveReport: { ...report, updates: [recall, progress] } }] }))
    expect(host.querySelector('#work-run-a')).toBe(card)
    expect(card.textContent).toContain('관련 자료를 찾아보고 있어요.')
    expect(card.textContent).not.toContain('웹에서 찾아봤어요')
    expect(card.querySelector('.live-work-plan')?.textContent).toBe(intro)
    click('자세히')
    expect(host.querySelector('dialog [aria-label="작업 계획"]')?.textContent).toContain(intro)
    expect(host.querySelector('dialog')?.textContent).not.toContain(text)
  })

  it('keeps the plan and obstacle before the answer and restores the report in the original room', () => {
    mount()
    snapshot(running({ messages: [user], tasks: [{ ...task, liveReport: { plan, updates: [] } }] }))
    let report = host.querySelector('#work-run-a')
    expect(report?.previousElementSibling?.classList.contains('message--user')).toBe(true)
    expect(report?.textContent).toContain(plan[0])
    expect(host.querySelector('.message--assistant')).toBeNull()
    edit('/진행'); click('다음에 보내기')
    expect(document.activeElement).toBe(report)
    expect(requests().some(request => request.action === 'send' || request.action === 'steer')).toBe(false)

    snapshot(running({ messages: [user], tasks: [{ ...task, liveReport: { plan, updates: [missing, recovered] } }] }))
    report = host.querySelector('#work-run-a')
    expect([...report!.querySelectorAll('li')].map(row => row.textContent)).toEqual([recovered.detail])
    const finished = { ...base, messages: [user, { id: 'answer-a', role: 'assistant', text: '세 가지를 확인했어요.' } as const],
      tasks: [{ ...task, phase: 'completed', liveReport: { plan, updates: [missing, recovered] } }] }
    snapshot(finished)
    expect(host.querySelector('#work-run-a')?.nextElementSibling?.textContent).toContain('세 가지를 확인했어요.')
    click('자세히')
    expect(host.querySelector('dialog[open][aria-label="테스트 작업 상세"]')).not.toBeNull()
    expect(host.querySelector('dialog [aria-label="작업 계획"]')?.textContent).toContain(plan[0])
    expect([...host.querySelectorAll('dialog [aria-label="시간순 작업 기록"] li')].map(row => row.textContent)).toEqual([
      '막혔어요웹페이지 열기페이지를 찾지 못했어요', recovered.detail,
    ])
    snapshot({ ...base, threadId: 'thread-b', branchId: 'branch-b',
      threads: base.threads.map(room => ({ ...room, selected: room.id === 'thread-b' })) })
    expect(host.querySelector('#work-run-a')).toBeNull()
    snapshot(finished)
    expect(host.querySelector('#work-run-a')?.textContent).not.toContain('페이지를 찾지 못했어요')
    click('자세히')
    expect(host.querySelector('dialog[open]')?.textContent).toContain('페이지를 찾지 못했어요')
  })

  it('rejects an unrecognized report state and overlong text at the bridge', () => {
    const makeSnapshot = (report: unknown) => ({ ...base, tasks: [{ ...task, liveReport: report }] })
    expect(readSnapshot(makeSnapshot({ plan, updates: [missing] }))).not.toBeNull()
    expect(readSnapshot(makeSnapshot({ plan, updates: [{ ...missing, state: 'complete' }] }))).toBeNull()
    expect(readSnapshot(makeSnapshot({ plan: ['a'.repeat(241)], updates: [] }))).toBeNull()
  })

  it('keeps an off-page request attached to its actual answer and pages its saved milestones', () => {
    mount()
    const a = { id: 'work-answer', role: 'assistant', text: '세 곳을 확인했어요.' } as const
    const chat = { id: 'ordinary', role: 'user', text: '안녕' } as const
    const reply = { id: 'reply', role: 'assistant', text: '반가워요.' } as const
    const progress = { ...task, assistantMessageId: a.id, phase: 'completed', detail: '', historyHasEarlier: true,
      liveReport: { goal: '공식 문서 확인', plan, updates: [{ ...recovered, at: 1_800_000_035_000 }] } }
    const snapshotPage = { ...base, hasEarlierMessages: true, hasNewerMessages: true, messages: [a, chat, reply],
      tasks: [progress, { id: 'plain', phase: 'completed', label: chat.text, detail: '', canCancel: false, messageId: chat.id, assistantMessageId: reply.id }] }
    snapshot(snapshotPage)
    const card = host.querySelector('#work-run-a')!
    expect(card.nextElementSibling?.getAttribute('data-message-id')).toBe(a.id)
    expect(host.querySelector('#work-plain')).toBeNull()
    expect(host.querySelectorAll('.messages .message--assistant')).toHaveLength(2)
    expect(card.querySelector('time')?.getAttribute('datetime')).toBe(new Date(1_800_000_035_000).toISOString())
    click('자세히')
    click('앞선 작업 기록 보기')
    expect(requests().at(-1)).toMatchObject({ action: 'loadEarlierWork', payload: { runId: task.id } })
    snapshot({ ...snapshotPage, tasks: [{ ...progress, historyHasEarlier: false, evidence: [
      { id: missing.id, kind: 'action', state: 'failed', label: missing.label, detail: missing.detail, at: 1_800_000_025_000 },
      { id: recovered.id, kind: 'action', state: 'verified', label: recovered.label, detail: recovered.detail, at: 1_800_000_035_000 },
    ] }] })
    const sheet = host.querySelector('dialog[open]')!
    expect([...sheet.querySelectorAll('.report-timeline strong')].map(el => el.textContent)).toEqual([missing.label, recovered.detail])
    expect(sheet.textContent?.split(recovered.detail)).toHaveLength(2)
    expect(sheet.querySelector('[aria-label="작업 결과"]')?.textContent).toContain(a.text)
    expect(card.textContent).not.toContain(a.text)
    expect(sheet.textContent).not.toContain('앞선 작업 기록 보기')
    act(() => sheet.querySelector<HTMLButtonElement>('.sheet-close')!.click())
    click('이전 대화 보기')
    expect(requests().at(-1)?.action).toBe('pageEarlier')
    snapshot({ ...snapshotPage, messages: [user, a, chat, reply], hasEarlierMessages: false })
    expect(host.querySelector('#work-run-a')?.previousElementSibling?.getAttribute('data-message-id')).toBe(user.id)
    click('다음 대화 보기')
    expect(requests().at(-1)?.action).toBe('pageNewer')
  })

  it('opens the saved original for either long chat message or the same answer in run history', () => {
    mount()
    const prompt = { ...user, textHasMore: true }
    const long = { role: 'assistant' as const, id: 'long-answer', text: '기록 앞부분', textHasMore: true }
    snapshot({ ...base, messages: [prompt, long, { role: 'user', id: 'short', text: '안녕' }],
      tasks: [{ ...task, phase: 'completed', detail: '', assistantMessageId: long.id, liveReport: { plan, updates: [recovered] } }] })
    const links = [...host.querySelectorAll<HTMLButtonElement>('.messages .full-message-link')]
    expect(links).toHaveLength(2)
    for (const [index, id] of [prompt.id, long.id].entries()) {
      act(() => links[index].click())
      expect(requests().at(-1)).toMatchObject({ action: 'readFullMessage', payload: { messageId: id } })
    }
    click('자세히')
    const result = host.querySelector('[aria-label="작업 결과"]')!
    expect(result.textContent).toContain('기록 앞부분…')
    expect(result.textContent).not.toContain('답변 전체 보기')
    act(() => result.querySelector<HTMLButtonElement>('.full-message-link')!.click())
    expect(requests().at(-1)).toMatchObject({ action: 'readFullMessage', payload: { messageId: long.id } })
  })

  it('retains navigation on an empty historical window and keeps unrelated live work off it', () => {
    mount()
    const live = { ...task, liveReport: { plan, updates: [recovered] } }
    const old = { ...base, officeSelected: true, showOfficeGuide: true, hasNewerMessages: true, tasks: [live],
      websiteCard: { id: 'live-site', runId: task.id, messageId: user.id, title: '이번 창', status: '읽는 중', working: true, steps: [] } }
    snapshot({ ...old, messages: [{ id: 'old', role: 'user', text: '지난 요청' }] })
    expect(host.querySelector('.messages')?.textContent).toContain('지난 요청')
    expect(host.querySelector('.transcript #work-run-a')).toBeNull()
    expect(host.querySelector('.transcript .office-guide')).toBeNull()
    snapshot({ ...old, tasks: [], websiteCard: undefined, messages: [] })
    expect(host.querySelector('.welcome')).toBeNull()
    click('최근 대화로 돌아가기')
    expect(requests().at(-1)?.action).toBe('pageLatest')
    snapshot({ ...old, messages: [user], hasNewerMessages: false })
    expect(host.querySelector('.messages #work-run-a')).not.toBeNull()
    expect(host.querySelector('.work-page-nav')).toBeNull()
  })

  it('keeps the measured progress and shows why work ended immediately above its recorded steps', () => {
    mount()
    const pending = { id: 'reread', state: 'running' as const, label: '수정한 메모 다시 읽기', detail: '' }
    const withReport = { ...task, liveReport: { plan: ['메모를 수정하고 다시 읽어 볼게요.'], updates: [pending] },
      progress: { done: 0, total: 2, unit: 'criterion' as const } }
    snapshot(running({ messages: [user], tasks: [withReport] }))
    const report = () => host.querySelector('#work-run-a')!
    expect(report().querySelector('li')?.textContent).toContain('확인 중')
    expect(report().querySelector('.live-work-plan')?.textContent).toContain(withReport.liveReport.plan[0])
    click('자세히')
    expect(host.querySelector('dialog [aria-label="작업 계획"]')?.textContent).toContain(withReport.liveReport.plan[0])
    act(() => host.querySelector<HTMLButtonElement>('dialog .sheet-close')!.click())
    expect(report().querySelector('[role="progressbar"]')?.getAttribute('aria-valuetext')).toBe('2개 중 0개')

    const reason = '수정 요청은 보냈지만 메모를 다시 열 수 없었어요.'
    snapshot({ ...base, messages: [user], tasks: [{ ...withReport, phase: 'incomplete', detail: reason }] })
    expect(report().querySelector('.live-work-summary')?.textContent).toContain('작업 미완료')
    expect(report().querySelector('.report-detail')?.textContent).toContain(reason)
    expect(report().querySelector('li')?.textContent).toContain('확인 필요')
    expect(report().textContent).not.toContain('확인 중')
    expect(report().textContent).not.toContain('이렇게 할게요')
    expect(report().querySelector('.live-work-plan')).toBeNull()
    expect(report().querySelector('[role="progressbar"]')?.getAttribute('aria-valuenow')).toBe('0')
  })

  it('keeps the real wait and its resume control when the website still reports running', () => {
    mount()
    const site = { id: 'site', runId: task.id, messageId: user.id, title: '교육 사이트', status: '강의 목록 여는 중', working: true, steps: [] }
    const waiting = { ...task, phase: 'waiting_goal', detail: '다음 강의가 열리는 시각을 기다려요.', canResumeGoal: true,
      liveReport: { plan, updates: [recovered] } }
    snapshot({ ...base, messages: [user], websiteCard: site, tasks: [waiting] })
    const report = host.querySelector('#work-run-a')!
    expect(report.textContent).toContain(waiting.detail)
    expect(report.textContent).not.toContain(site.status)
    expect(host.querySelector('.conversation-wrap > [role="status"]')?.textContent).not.toContain(site.status)
    click('자세히')
    expect(button('지금 이어가기')).toBeDefined()
    expect(requests().some(request => request.action === 'resumeGoalWait')).toBe(false)
  })

  it('opens the matching report while the native login form is present', () => {
    mount()
    const site = { id: 'site', runId: task.id, messageId: user.id, title: '교육 사이트', status: '', working: false, steps: [], inputHeight: 400 }
    const waiting = { ...task, phase: 'waiting_login', detail: '', liveReport: { plan, updates: [recovered] } }
    snapshot({ ...base, messages: [user], websiteCard: site, tasks: [waiting] })
    expect(host.querySelector('#work-run-a')?.textContent).toContain('로그인 대기')
    click('자세히')
    expect(host.querySelector('dialog[open][aria-label="테스트 작업 상세"]')).not.toBeNull()
    expect(host.querySelector('[data-native-website-slot]')).not.toBeNull()
  })

  it('keeps the observed steps at the original request and its reply choices available when a question arrives', () => {
    mount()
    const waiting = { ...task, phase: 'waiting_input', detail: '답 기다리는 중', canCancel: false,
      liveReport: { plan, updates: [recovered] },
      choices: [{ label: '평일', recommended: true }, { label: '주말', recommended: false }] }
    const asked = { ...base, messages: [user, { id: 'question', role: 'assistant', text: '어느 쪽을 볼까요?' }], tasks: [waiting] }
    snapshot(asked)
    expect(host.querySelector('.message--user + #work-run-a')?.textContent).toContain(recovered.detail)
    expect(host.querySelectorAll('[aria-label="답변 선택지"]')).toHaveLength(1)
    snapshot({ ...asked, websiteCard: { id: 'site', runId: task.id, messageId: user.id, title: '교육 사이트', status: '', working: false, steps: [] } })
    expect(host.querySelectorAll('#work-run-a')).toHaveLength(1)
    click('주말')
    expect(requests().filter(request => request.action === 'chooseReply')).toHaveLength(1)
  })

  it('shows the same recorded outcome once and keeps the action and evidence beside its own answer', () => {
    mount()
    const reason = '다시 읽는 도중에 연결이 끊겼어요.'
    const result = { id: 'partial', role: 'assistant', text: '저장 요청까지 보냈어요.', executionReport: ['메모 수정 요청 보냄'],
      runStatus: { phase: 'incomplete', label: '작업 미완료', reason, action: 'open_pc_connection', actionLabel: 'PC 연결 보기' } }
    const withReport = { ...task, phase: 'incomplete', assistantMessageId: result.id, detail: reason, liveReport: { plan, updates: [recovered] } }
    const view = { ...base, messages: [user, result], tasks: [withReport] }
    snapshot(view)
    const transcript = host.querySelector('.messages')!
    expect(transcript.textContent?.split(reason)).toHaveLength(2)
    expect(transcript.querySelector('.run-status-card')).toBeNull()
    expect(transcript.querySelector('details.execution-report')?.textContent).toContain(result.executionReport[0])
    click('PC 연결 보기')
    expect(requests().at(-1)).toMatchObject({ action: 'navigate', payload: { panel: 'connections' } })
    for (const other of [{ ...withReport, assistantMessageId: 'another' }, { ...withReport, detail: '' }, { ...withReport, liveReport: undefined }]) {
      snapshot({ ...view, tasks: [other] })
      expect(transcript.querySelector('.run-status-reason')?.textContent).toBe(reason)
    }
  })
})

describe('booking payment handoff', () => {
  const payment = { id: 'host-payment', messageId: 'booking-request', seller: '예시 숙소', amount: 150_000, state: 'ready' } as const
  const open = { action: 'openBookingPayment', payload: { id: payment.id } } as const
  const check = { action: 'checkBookingPayment', payload: { id: payment.id } } as const

  it('renders host facts and sends only the id for each explicit user action', () => {
    mount()
    snapshot({ ...base, bookingPayment: payment, messages: [{ id: payment.messageId, role: 'user', text: '예약 상태 확인' }] })
    const card = host.querySelector('article[aria-label="예약 결제 확인"]')
    expect(card?.textContent).toContain('예시 숙소')
    expect(card?.textContent).toContain('150,000원')
    expect(card?.parentElement?.getAttribute('role')).toBe('log')
    click('공식 결제 앱 열기')
    click('카드 거래 내역 보기')
    expect(requests().slice(-2)).toEqual([open, check].map(action => ({
      version: 1, threadId: base.threadId, branchId: base.branchId, ...action,
    })))
  })

  it('blocks stale and checking controls and preserves an unverified result', () => {
    mount()
    const checking: Snapshot = { ...base, bookingPayment: { ...payment, state: 'checking' } }
    snapshot(checking)
    expect(button('카드 거래 내역 보기').disabled).toBe(true)
    expect(host.querySelector('[aria-label="예약 결제 확인"]')?.getAttribute('aria-busy')).toBe('true')
    expect(postIntent(checking, check)).toBe(false)
    expect(postIntent({ ...base, bookingPayment: payment }, { ...open, payload: { id: 'old-payment' } })).toBe(false)

    const unresolved: Snapshot = { ...base, bookingPayment: { ...payment, state: 'unverified' } }
    snapshot(unresolved)
    expect(() => button('공식 결제 앱 열기')).toThrow()
    expect(postIntent(unresolved, open)).toBe(false)
    expect(button('카드 거래 내역 보기').disabled).toBe(false)
    expect(host.querySelector('[aria-label="예약 결제 확인"]')?.textContent).toContain('아직 결제 결과가 확인되지 않았어요.')
  })

  it('offers the original merchant lookup only when the host bound the checkout to that merchant', () => {
    mount()
    const card = { ...payment, hasBookingHistory: true, state: 'unverified' } as const
    snapshot({ ...base, bookingPayment: card })
    click('예약처에서 내역 보기')
    const intent = { action: 'checkBookingHistory', payload: { id: payment.id } } as const
    expect(requests().at(-1)).toEqual({ version: 1, threadId: base.threadId, branchId: base.branchId, ...intent })
    expect(postIntent({ ...base, bookingPayment: payment }, intent)).toBe(false)
  })

  it('does not trust message blocks or snapshots with extra payment data', () => {
    mount()
    snapshot({ ...base, messages: [{
      id: 'model-message', role: 'assistant', text: JSON.stringify({ bookingPayment: payment }),
    }] })
    expect(host.querySelector('[aria-label="예약 결제 확인"]')).toBeNull()
    expect(postIntent(base, open)).toBe(false)
    snapshot({ ...base, bookingPayment: payment })
    expect(button('공식 결제 앱 열기')).toBeDefined()
    snapshot({ ...base, bookingPayment: { ...payment, url: 'https://example.com/checkout' } })
    expect(host.querySelector('[aria-label="예약 결제 확인"]')).toBeNull()
    expect(readSnapshot({ ...base, bookingPayment: { ...payment, amount: 15.5 } })?.bookingPayment).toBeUndefined()
    expect(readSnapshot({ ...base, bookingPayment: { ...payment, state: 'paid' } })?.bookingPayment).toBeUndefined()
  })
})

function openWork(taskId: string) {
  act(() => { (host.querySelector(`#work-${taskId}`) as HTMLButtonElement).click() })
}

function input() {
  const textarea = host.querySelector('textarea')
  if (!textarea) throw new Error('Textarea missing')
  return textarea
}

function edit(text: string, editor = input()) {
  act(() => {
    Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')?.set?.call(editor, text)
    editor.dispatchEvent(new Event('input', { bubbles: true }))
  })
}

beforeEach(() => {
  vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true)
  vi.stubGlobal('matchMedia', vi.fn((media: string) => ({ matches: false, media, addEventListener: vi.fn(), removeEventListener: vi.fn() })))
  host = document.createElement('div')
  document.body.append(host)
  root = createRoot(host)
})

afterEach(() => {
  act(() => root.unmount())
  host.remove()
  delete window.ziphapNative
  postMessage.mockReset()
  vi.unstubAllGlobals()
})

describe('native conversation', () => {
  it('keeps earlier steps available beneath a long report', () => {
    mount()
    const executionReport = Array.from({length: 9}, (_, index) => '확인한 단계 ' + (index + 1))
    snapshot({...base, messages: [{id:'long-report', role:'assistant', text:'', executionReport}]})
    const report = host.querySelector('.execution-report')!
    expect(report.firstElementChild?.tagName).toBe('SUMMARY')
    expect(report.querySelector('.execution-report-steps > ol li')?.textContent).toBe(executionReport[1])
    expect(report.querySelector('details')?.open).toBe(false)
    expect(report.querySelector('.execution-report-steps > details li')?.textContent).toBe(executionReport[0])
  })
  it('renders persisted execution changes in order on the same assistant reply, including before it has text', () => {
    mount()
    const report = ['영상 재생 중 (관찰 위치 1분 0초)', '사이트 진도 미확인']
    const answer = { id: 'one-report', role: 'assistant' as const, text: '', executionReport: report, executionReportActive: true }
    const renderReport = (message: typeof answer) => snapshot({ ...base, messages: [message] })
    renderReport(answer)
    const first = host.querySelector('details[aria-label="확인한 내용"]')
    expect([...first!.querySelectorAll('li')].map(li => li.textContent)).toEqual(report)
    renderReport({ ...answer, executionReport: ['영상 재생 중 (관찰 위치 2분 0초)', report[1]] })
    expect(host.querySelectorAll('article.message')).toHaveLength(1)
    expect(host.querySelectorAll('.execution-report li')).toHaveLength(2)
    expect(first).toBe(host.querySelector('.execution-report'))
    expect((first as HTMLDetailsElement).open).toBe(true)
    expect(host.textContent).not.toContain(report[0])
    expect(host.textContent).toContain('관찰 위치 2분 0초')
    renderReport({ ...answer, text: '결과를 확인하고' })
    expect(first).toBe(host.querySelector('.execution-report'))
    expect((first as HTMLDetailsElement).open).toBe(true)
    ;(first as HTMLDetailsElement).open = false
    renderReport({ ...answer, text: '결과를 확인하고 있어요.' })
    expect((first as HTMLDetailsElement).open).toBe(false)
    const done = { ...answer, executionReportActive: false, text: '결과를 확인했어요.', executionReport: ['영상 재생 종료', '사이트 수강완료 목록에서 기초교육 확인'] }
    renderReport(done)
    expect(host.querySelector<HTMLDetailsElement>('.execution-report')?.open).toBe(false)
    expect(host.querySelector('article.message')?.textContent).toContain(done.text)
    expect([...host.querySelectorAll('.execution-report li')].map(li => li.textContent)).toEqual(done.executionReport)
    expect(readSnapshot({ ...base, messages: [{ ...answer, role: 'user' }] })).toBeNull()
  })
  it('opens the PDF email by its originating chat message and rejects untrusted file paths', () => {
    mount()
    const pdfEmail = {to:'sender@example.org',subject:'이수증',body:'첨부합니다.',files:['artifact-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa.pdf']}
    const draft = {id:'draft-msg',role:'assistant' as const,text:'준비했어요.',pdfEmail}
    snapshot({...base,messages:[draft]})
    click('PDF를 첨부해 Gmail에서 열기')
    expect(requests().at(-1)).toMatchObject({action:'openPdfEmail',payload:{messageId:'draft-msg'}})
    expect(readSnapshot({...base,messages:[{...draft,pdfEmail:{...pdfEmail,files:['../private.pdf']}}]})).toBeNull()
    expect(readSnapshot({...base,messages:[{...draft,role:'user'}]})).toBeNull()
  })

  it('opens the native file actions for the originating assistant answer without accepting a file path', () => {
    mount()
    snapshot({ ...base, messages: [
      { id: 'file-msg', role: 'assistant', text: '문서를 준비했어요.', fileFormats: ['pdf'] },
      { id: 'user-msg', role: 'user', text: '[[file:artifact-aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa.pdf]]' },
    ] })
    click('PDF 열기·저장')
    expect(requests().at(-1)).toMatchObject({ action: 'messageFiles', threadId: base.threadId, branchId: base.branchId,
      payload: { messageId: 'file-msg' } })
    expect(host.querySelectorAll('.answer-files')).toHaveLength(1)
  })

  it('shows login and observed progress inside the chat while preserving the draft', () => {
    mount()
    const active = running({ draft: '기존 초안', singleConversation: true, inlineLogin: true, browserLoginStatus: '로그인 결과를 확인 중이에요.',
      tasks: [{ id: 'run-a', phase: 'running', label: '교육 이어듣기', detail: '', canCancel: true,
        evidence: [{ id: 'observed', label: '로그인 화면 확인', detail: '' }] }] })
    snapshot(active)
    expect(host.querySelector('.main-column textarea')).toBeNull()
    expect(host.querySelector('.browser-login-status')?.textContent).toBe(active.browserLoginStatus)
    expect(host.querySelector('[role="progressbar"]')?.getAttribute('aria-valuenow')).toBeNull()
    openWork('run-a')
    expect(host.querySelector('.work-sheet .work-steps li')?.textContent).toBe('로그인 화면 확인')
    snapshot({ ...active, inlineLogin: false, tasks: [{ ...active.tasks[0], phase: 'paused' }] })
    expect(input().value).toBe('기존 초안')
    expect(host.querySelector('[role="progressbar"]')).toBeNull()
  })

  it('keeps only the main conversation with no room switcher or collaborator chat', () => {
    mount()
    snapshot({ ...base, singleConversation: true, staffRooms: base.threads })
    expect(host.querySelectorAll('[aria-label="직원 채팅방"],[aria-label="메인 채팅"],[aria-label="외부 협업"]')).toHaveLength(0)
    expect(host.textContent).not.toContain('협력사 핫라인')
    expect(host.textContent).not.toContain('대화 B')
    expect(requests().some(request => request.action === 'selectThread')).toBe(false)
  })

  it('keeps credentials and the observed status in the transcript, with the composer open', () => {
    mount()
    const active = { ...base, draft: '기존 초안', messages: [{ id: 'user', role: 'user' as const, text: '수강해줘' }],
      websiteCard: { id: 'login', messageId: 'user', title: 'KAIRB 온라인 교육', status: '', steps: [], working: false, inputHeight: 400 } }
    snapshot(active)
    const slot = host.querySelector('main [data-native-website-slot]')
    expect(slot?.previousElementSibling?.textContent).toContain('수강해줘')
    expect(input().value).toBe('기존 초안')
    snapshot({ ...active, websiteCard: { ...active.websiteCard, inputHeight: 108 } })
    expect(host.querySelector<HTMLElement>('main [data-native-website-slot]')?.style.height).toBe('108px')
    snapshot({ ...active, websiteCard: { ...active.websiteCard, inputHeight: undefined, status: '수강 목록 확인' } })
    expect(host.querySelector('main [aria-label="KAIRB 온라인 교육"]')?.textContent).toContain('수강 목록 확인')
    expect(input().value).toBe('기존 초안')
  })

  it('uses the website card as the single live status and preserves details after pausing', () => {
    mount()
    const active = running({ singleConversation: true, messages: [{ id: 'u', role: 'user', text: '강의 이어듣기' }],
      websiteCard: { id: 'run-a', runId: 'run-a', messageId: 'u', title: '한림에듀', status: '강의실 확인 중', steps: [], working: true } })
    snapshot(active)
    expect(host.querySelector('.header-work')?.textContent).toContain('한림에듀')
    expect(host.querySelectorAll('main .work-card')).toHaveLength(1)
    expect(host.querySelector('main .website-work-card [role="progressbar"]')).not.toBeNull()
    snapshot({ ...active, busy: false, activeRunId: null, websiteCard: { ...active.websiteCard!, working: false, status: '화면 전환 확인 필요' } })
    expect(host.querySelector('main .website-work-card')?.textContent).toContain('화면 전환 확인 필요')
    expect(host.querySelector('main [role="progressbar"]')).toBeNull()
  })

  it('routes app destinations through the one drawer and opens tools from the composer (design 2.0, no bottom tabs)', () => {
    mount()
    snapshot({ ...base, singleConversation: true })
    // No bottom tab bar in any state.
    expect(host.querySelector('.bottom-nav, nav[aria-label="빠른 이동"]')).toBeNull()
    const drawer = host.querySelector('.desktop-sidebar [data-testid="drawer"]')!
    // Order: search, 새 대화, recent conversations, 할 수 있는 일, 보관함, 앱과 서비스 연결, 설정, then the 나의 집순이 card.
    const order = [...drawer.querySelectorAll('button')].map(item => item.getAttribute('aria-label') || item.textContent?.trim())
      .filter(label => label !== '대화 A 대화 메뉴')
    expect(order).toEqual(['대화 검색', '새 대화', '대화 A', '할 수 있는 일', '보관함', '앱과 서비스 연결', '설정', '나의 집순이'])
    expect(drawer.querySelector('[data-testid="drawer-me-card"]')).toBe(drawer.lastElementChild)
    expect(drawer.querySelector('[data-testid="drawer-me-card"] svg.character')?.getAttribute('width')).toBe(String(CHARACTER_SIZE.drawerCard))
    // Removed entries stay removed; each keeps its function elsewhere (see the tests below).
    expect(drawer.textContent).not.toContain('기본 채팅')
    // Phase 3: the quick jobs moved to 할 수 있는 일 (native OfficeCapabilityShelf), so the drawer has no job list.
    expect(drawer.querySelector('.quick-jobs')).toBeNull()
    expect(drawer.textContent).not.toContain('자주 맡는 알바')
    expect(drawer.textContent).not.toContain('연락처')
    expect([...drawer.querySelectorAll('button')].some(item => item.textContent?.trim() === '이 대화')).toBe(false)
    // The recent list shows the open conversation only, never a room switcher.
    expect(drawer.textContent).not.toContain('대화 B')
    for (const [label, panel] of [['대화 검색', 'historySearch'], ['할 수 있는 일', 'capabilities'], ['보관함', 'history'],
      ['앱과 서비스 연결', 'services'], ['설정', 'appSettings'], ['나의 집순이', 'settings']] as const) {
      click(label)
      expect(requests().at(-1)).toMatchObject({ action: 'navigate', payload: { panel } })
    }
    // 기본 채팅 → 새 대화: back to the conversation with the composer focused.
    click('새 대화')
    expect(requests().at(-1)).toMatchObject({ action: 'navigate', payload: { panel: 'chat' } })
    expect(document.activeElement).toBe(input())
    expect(host.querySelector('.topbar--center .topbar-who .character')).not.toBeNull()
    click('더하기 메뉴')
    expect(host.querySelector('.composer-sheet .zu-row')).not.toBeNull()
    click('닫기')
    snapshot({ ...running(), singleConversation: true })
    expect(host.querySelector('.header-work')?.textContent).toContain('테스트 작업')
    snapshot({ ...base, singleConversation: true, inlineLogin: true })
    expect(host.querySelector('.bottom-nav')).toBeNull()
  })

  it('keeps the moved 이 대화 actions on the recent row ⋯ and in the character menu', () => {
    mount()
    snapshot({ ...base, singleConversation: true })
    // The header has only the menu and the character: no 이 대화 button and no clock.
    const header = host.querySelector('.topbar--center')!
    expect([...header.querySelectorAll('button')].map(item => item.getAttribute('aria-label')))
      .toEqual(['대화 및 앱 메뉴 열기', '집순이 메뉴 열기'])
    expect(header.querySelector('.topbar-actions')).toBeNull()
    // Recent row ⋯ opens the same native conversation actions as the old 이 대화 button.
    click('대화 A 대화 메뉴')
    expect(requests().at(-1)).toMatchObject({ action: 'manageThreads', payload: {} })
    // The character opens a sheet with 새 대화 · 이 대화 · 나의 집순이 (no work row without work).
    click('집순이 메뉴 열기')
    const sheet = host.querySelector('dialog[open][aria-label="집순이 메뉴"]')!
    expect([...sheet.querySelectorAll('.zu-row-title')].map(item => item.textContent))
      .toEqual(['새 대화', '이 대화', '나의 집순이'])
    act(() => { [...sheet.querySelectorAll<HTMLButtonElement>('button.zu-row')].find(item => item.textContent?.includes('이 대화'))!.click() })
    expect(requests().at(-1)).toMatchObject({ action: 'manageThreads', payload: {} })
    expect(host.querySelector('dialog[open][aria-label="집순이 메뉴"]')).toBeNull()
    click('집순이 메뉴 열기')
    act(() => { [...host.querySelectorAll<HTMLButtonElement>('dialog[open] button.zu-row')].find(item => item.textContent?.includes('나의 집순이'))!.click() })
    expect(requests().at(-1)).toMatchObject({ action: 'navigate', payload: { panel: 'settings' } })
    click('집순이 메뉴 열기')
    act(() => { [...host.querySelectorAll<HTMLButtonElement>('dialog[open] button.zu-row')].find(item => item.textContent?.includes('새 대화'))!.click() })
    expect(requests().at(-1)).toMatchObject({ action: 'navigate', payload: { panel: 'chat' } })
  })

  it('opens the work list from the progress row and from the character menu while work exists', () => {
    mount()
    const message = { id: 'u1', role: 'user' as const, text: '강의 들어줘' }
    snapshot({ ...running(), singleConversation: true, messages: [message],
      tasks: [{ id: 'run-a', messageId: 'u1', phase: 'running', label: '교육 영상', detail: '', canCancel: true,
        progress: { done: 2, total: 3, unit: 'lecture' } }] })
    const row = host.querySelector('[data-testid="header-progress"]')!
    expect(row.querySelector('[data-clay="running"]')).not.toBeNull()
    expect(row.textContent).toContain('교육 영상')
    const bar = row.querySelector('[role="progressbar"]')!
    expect(bar.getAttribute('aria-valuenow')).toBe('2')
    expect(bar.getAttribute('aria-valuemax')).toBe('3')
    act(() => { row.querySelector<HTMLButtonElement>('button')!.click() })
    expect(host.querySelector('.work-history-list')?.textContent).toContain('교육 영상')
    act(() => { host.querySelector<HTMLDialogElement>('dialog[open]')?.dispatchEvent(new Event('close')) })
    click('집순이 메뉴 열기')
    const sheet = host.querySelector('dialog[open][aria-label="집순이 메뉴"]')!
    expect([...sheet.querySelectorAll('.zu-row-title')].map(item => item.textContent))
      .toEqual(['새 대화', '진행 중인 작업', '이 대화', '나의 집순이'])
    act(() => { [...sheet.querySelectorAll<HTMLButtonElement>('button.zu-row')].find(item => item.textContent?.includes('진행 중인 작업'))!.click() })
    expect(host.querySelector('.work-history-list')?.textContent).toContain('교육 영상')
    // Without measured progress a running task shows an indeterminate bar; with no live work the row goes away.
    snapshot({ ...running(), singleConversation: true, messages: [message] })
    expect(host.querySelector('[data-testid="header-progress"] [role="progressbar"]')?.hasAttribute('aria-valuenow')).toBe(false)
    snapshot({ ...base, singleConversation: true, messages: [message] })
    expect(host.querySelector('[data-testid="header-progress"]')).toBeNull()
  })

  it('keeps plain conversation and memory lookup free of a running task card', () => {
    mount()
    const message: Snapshot['messages'][number] = { id: 'recall-request', role: 'user', text: '우리 가족은 몇 명이야?' }
    const task = { id: 'run-a', messageId: message.id, phase: 'running', label: '답하는 중', detail: '', canCancel: true }
    snapshot(running({ messages: [message], tasks: [task] }))
    expect(host.querySelector('#work-run-a')).toBeNull()
    snapshot(running({ messages: [message], tasks: [{ ...task, evidence: [{ id: 'recall', kind: 'action',
      label: '개인 기억 검색', detail: '', state: 'running' }] }] }))
    expect(host.querySelector('#work-run-a')).toBeNull()
  })

  it('places a running browser task below its request and keeps the same card with its result', () => {
    mount()
    const message: Snapshot['messages'][number] = { id: 'web-request', role: 'user', text: '사이트 진도를 확인해줘.' }
    const task = { id: 'run-a', messageId: message.id, phase: 'running', label: '웹 작업', detail: '사이트 읽는 중', canCancel: true }
    snapshot({ ...running(), singleConversation: true, messages: [message],
      tasks: [{ ...task, progress: { done: 0, total: 2, unit: 'lecture' } }] })
    expect(host.querySelector('.message--user + #work-run-a [role="progressbar"]')).not.toBeNull()
    expect(host.querySelectorAll('#work-run-a')).toHaveLength(1)
    snapshot({ ...base, singleConversation: true, messages: [message, { id: 'web-result', role: 'assistant', text: '진도를 확인했어요.' }],
      tasks: [{ ...task, phase: 'completed', detail: '', canCancel: false,
        evidence: [{ id: 'web-read', label: '페이지 조회 결과 확인', detail: '' }] }] })
    expect(host.querySelector('.message--user + #work-run-a + .message--assistant')).not.toBeNull()
    expect(host.querySelector('#work-run-a [role="progressbar"]')).toBeNull()
    openWork('run-a')
    expect(host.querySelector('.work-sheet .work-steps li')?.textContent).toBe('페이지 조회 결과 확인')
  })

  it('uses microphone actions scoped to this room and leaves recognized text unsent', () => {
    mount()
    snapshot({ ...base, voiceDraftEpoch: 0 })
    edit('기존 초안')
    click('음성으로 입력')
    expect(requests().at(-1)).toMatchObject({
      action: 'startVoicePrompt', threadId: 'thread-a', branchId: 'branch-a', payload: {},
    })
    snapshot({ ...base, voicePrompt: 'permission', voiceDraftEpoch: 0 })
    expect(button('음성으로 입력').disabled).toBe(true)
    snapshot({ ...base, voicePrompt: 'listening', voiceDraftEpoch: 0 })
    expect(input().disabled).toBe(true)
    expect(button('보내기').disabled).toBe(true)
    click('말하기 완료')
    expect(requests().at(-1)?.action).toBe('finishVoicePrompt')
    snapshot({ ...base, voicePrompt: 'finishing', voiceDraftEpoch: 0 })
    expect(button('음성으로 입력').disabled).toBe(true)
    snapshot({ ...base, draft: '기존 초안 오늘 일정 알려줘', voiceDraftEpoch: 1 })
    expect(input().value).toBe('기존 초안 오늘 일정 알려줘')
    expect(input().disabled).toBe(false)
    expect(requests().some(request => request.action === 'send')).toBe(false)

    click('음성으로 입력')
    snapshot({ ...base, draft: input().value, voicePrompt: 'listening', voiceDraftEpoch: 1 })
    click('음성 입력 취소')
    expect(requests().at(-1)?.action).toBe('cancelVoicePrompt')
  })

  it('does not overwrite a newer local edit with a dictation snapshot', () => {
    mount()
    snapshot({ ...base, draft: '이전 초안', voiceDraftEpoch: 0 })
    edit('사용자가 새로 입력한 내용')
    snapshot({ ...base, draft: '이전 초안 음성 입력', voiceDraftEpoch: 1 })
    expect(input().value).toBe('사용자가 새로 입력한 내용')
    expect(readSnapshot({ ...base, voicePrompt: 'invalid', voiceDraftEpoch: 1 })).toBeNull()
  })

  it('renders the host author on office replies and keeps the default for ordinary replies', () => {
    mount()
    snapshot({ ...base, messages: [
      { id: 'office', role: 'assistant', text: '회장 이수빈: 검토 결과', authorLabel: '대리 김규민' },
      { id: 'ordinary', role: 'assistant', text: '일반 답변' },
    ] })
    const office = host.querySelector('[aria-label="대리 김규민 답변"]')
    expect(office?.querySelector('.message-label')?.textContent?.trim()).toBe('대리 김규민')
    expect(host.querySelector('[aria-label="집순이 답변"] .message-label')?.textContent?.trim()).toBe('집순이')
    expect(readSnapshot({ ...base, messages: [
      { id: 'input', role: 'user', text: '사용자 입력', authorLabel: '대리 김규민' },
    ] })).toBeNull()
  })

  it('shows two host-bound previews and clears them after switching conversations', () => {
    mount()
    host.style.width = '320px'
    const messages: Snapshot['messages'] = [{ id: 'answer', role: 'assistant', text: '확인한 결과' }]
    const jpeg = 'data:image/jpeg;base64,AA=='
    const resultPreviews: Snapshot['resultPreviews'] = [
      { messageId: 'answer', kind: 'chart', src: jpeg },
      { messageId: 'answer', kind: 'image', src: jpeg },
    ]
    snapshot({ ...base, messages, resultPreviews })
    const images = [...host.querySelectorAll<HTMLImageElement>('.answer-result img')]
    expect(images.map(image => image.alt)).toEqual(['데이터 분석 차트', '기기에서 생성한 이미지'])
    act(() => { images[0].dispatchEvent(new Event('error')) })
    expect(host.querySelector('.answer-result [role="status"]')?.textContent).toContain('표시할 수 없습니다')
    expect(readSnapshot({ ...base, messages, resultPreviews: [{ ...resultPreviews[0], src: 'https://invalid.example/image.jpg' }] })).toBeNull()
    expect(readSnapshot({ ...base, messages: [], resultPreviews })).toBeNull()
    snapshot({ ...base, threadId: 'thread-b', branchId: 'branch-b',
      threads: base.threads.map(room => ({ ...room, selected: room.id === 'thread-b' })) })
    expect(host.querySelector('.answer-result')).toBeNull()
  })

  it('binds renaming to the visible conversation and drops old drafts on a room switch', () => {
    mount()
    snapshot(base)
    click('이름 변경')
    const title = host.querySelector<HTMLInputElement>('input[aria-label="대화 이름"]')!
    act(() => {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')?.set?.call(title, '제주 여행')
      title.dispatchEvent(new Event('input', { bubbles: true }))
    })
    click('저장')
    expect(requests().at(-1)).toMatchObject({
      threadId: 'thread-a', branchId: 'branch-a', action: 'renameThread', payload: { title: '제주 여행' },
    })
    click('이름 변경')
    snapshot({
      ...base, threadId: 'thread-b', branchId: 'branch-b',
      threads: base.threads.map(thread => ({ ...thread, selected: thread.id === 'thread-b' })),
    })
    expect(host.querySelector('input[aria-label="대화 이름"]')).toBeNull()
  })

  it('waits for a valid, ready native snapshot and makes the web-only view inert', () => {
    mount(false)
    snapshot(base)
    expect(host.textContent).toContain('Android 앱에서 대화를 열어 주세요.')
    expect(host.textContent).toContain('무엇을 해 둘까요?')
    expect(input().disabled).toBe(true)
    expect(button('사무실').disabled).toBe(true)
    expect(host.querySelector('.desktop-sidebar')?.textContent).not.toContain('새 대화')
    expect(requests()).toEqual([])
  })

  it('opens an empty conversation on one big 집순이 with the concept question and full-width suggestions', () => {
    mount()
    snapshot({ ...base, singleConversation: true })
    expect(host.querySelector('.welcome .room-scene')).toBeNull()
    const hero = host.querySelector('.welcome .welcome-hero')!
    const characters = [...hero.querySelectorAll('svg.character')]
    expect(characters).toHaveLength(1)
    expect(characters[0].getAttribute('role')).toBe('img')
    expect(characters[0].getAttribute('width')).toBe(String(CHARACTER_SIZE.emptyState))
    expect(host.querySelector('.welcome h1')?.textContent).toBe('무엇을 해 둘까요?')
    expect(hero.querySelector('p')?.textContent).toBe('말만 하면 끝까지 챙길게요')
    expect(input().placeholder).toBe('메시지 보내기')
    // Header (design 2.0): menu and the 44px 집순이 over the conversation name; its menu holds 이 대화.
    expect(host.querySelector('.topbar--center .topbar-who .character-button svg.character')?.getAttribute('width')).toBe(String(CHARACTER_SIZE.header))
    expect(host.querySelector('.topbar--center .character-button')?.getAttribute('aria-label')).toBe('집순이 메뉴 열기')
    expect(host.querySelector('.topbar--center .topbar-actions')).toBeNull()
    const chips = [...host.querySelectorAll('.room-suggestions button')].map(item => item.textContent)
    expect(chips).toEqual(['내일 오전 일정 정리해 줘', '이번 주말 서울 날씨 찾아 줘', '오늘 할 일 같이 정리해 줘'])
  })

  it('draws runs as grey cards with the run phase face while the header face stays calm (concept S1, S5, S8)', () => {
    mount()
    snapshot({ ...base, singleConversation: true,
      messages: [{ id: 'u1', role: 'user', text: '자료를 정리해줘.' },
        { id: 'a1', role: 'assistant', text: '', executionReport: ['read_screen 단계에서 멈췄어요.'] }],
      tasks: [{ id: 'run-p', messageId: 'u1', phase: 'incomplete', label: '자료 정리', detail: '화면 연결이 끊김', canCancel: false }] })
    expect(input().placeholder).toBe('추가로 말하기')
    const card = host.querySelector('#work-run-p')!
    expect(card.querySelector('.work-icon svg.character')?.getAttribute('data-situation')).toBe('blocked')
    expect(card.querySelector('.work-state')?.textContent).toBe('작업 미완료')
    expect(card.querySelector('[role="progressbar"]')).toBeNull()
    // The header 집순이 keeps its motion state but never shows the worried face.
    expect(host.querySelector('.character-button')?.getAttribute('data-mood')).toBe('idle')
    expect(host.querySelector('.character-button svg.character')?.getAttribute('data-situation')).toBe('idle')
    // The run report keeps its list and gains a decorative face only.
    const report = host.querySelector('.execution-report')!
    expect(report.querySelector('.execution-report-face svg.character')?.getAttribute('aria-hidden')).toBe('true')
    expect(report.querySelector('.execution-report-steps > ol li')?.textContent).toBe('read_screen 단계에서 멈췄어요.')
    // Finished work leaves no progress row; the work list stays in the character menu with the same summary.
    expect(host.querySelector('[data-testid="header-progress"]')).toBeNull()
    click('집순이 메뉴 열기')
    const row = [...host.querySelectorAll('dialog[open] button.zu-row')].find(item => item.textContent?.includes('진행 중인 작업'))!
    expect(row.querySelector('.zu-row-secondary')?.textContent).toBe('최근 작업')
  })

  it('sends an empty-state suggestion right away as plain text with no permission fields', () => {
    mount()
    snapshot(base)
    const before = requests().length
    click('내일 오전 일정 정리해 줘')
    const sent = requests().slice(before)
    expect(sent).toHaveLength(1)
    expect(sent[0]).toMatchObject({ action: 'send', threadId: 'thread-a', branchId: 'branch-a', payload: { text: '내일 오전 일정 정리해 줘' } })
    // Only the sentence and the composer's own resend token travel; no permission, tool or model field.
    expect(Object.keys(sent[0].payload).sort()).toEqual(['submitToken', 'text'])
    // A held draft is never replaced or bypassed by a suggestion.
    snapshot({ ...base, draft: '쓰던 글' })
    const held = requests().length
    expect(host.querySelector('.room-suggestions button')?.hasAttribute('disabled')).toBe(true)
    expect(requests().length).toBe(held)
  })

  it('shows model-written reply choices as chips: recommended ink pill, one send, and 직접 입력 only focuses', () => {
    mount()
    const question: Snapshot = { ...base, singleConversation: true,
      messages: [{ id: 'question', role: 'assistant', text: '이 시간으로 예약할까요?' }],
      tasks: [{ id: 'question-run', phase: 'waiting_input', label: '', detail: '오후 3시가 비어 있어요.', canCancel: false,
        choices: [{ label: '이 시간으로 예약할게요', recommended: true }, { label: '다른 시간 볼래요', recommended: false }] }],
    }
    snapshot(question)
    const chips = [...host.querySelectorAll<HTMLButtonElement>('.reply-chips .reply-chip')]
    expect(chips.map(chip => chip.textContent)).toEqual(['이 시간으로 예약할게요추천', '다른 시간 볼래요', '직접 입력'])
    expect(chips[0].classList.contains('reply-chip--recommended')).toBe(true)
    expect(chips[0].getAttribute('aria-label')).toBe('이 시간으로 예약할게요, 추천')
    expect(chips[1].classList.contains('reply-chip--recommended')).toBe(false)
    // The labels are the model's own words; the screen adds no fixed yes/no buttons.
    expect(host.textContent).not.toMatch(/그래|아니야/)
    // The header 집순이 calls the owner while a choice is pending.
    expect(host.querySelector('.character-button')?.getAttribute('data-mood')).toBe('confirm')

    const before = requests().length
    act(() => { chips[2].click() })
    expect(document.activeElement).toBe(input())
    expect(requests().length).toBe(before)

    act(() => { chips[0].click(); chips[1].click() })
    act(() => { chips[0].click(); chips[1].click() })
    const sent = requests().slice(before)
    expect(sent).toHaveLength(1)
    expect(sent[0]).toMatchObject({ action: 'chooseReply', payload: { runId: 'question-run', index: 0 } })
    expect(Object.keys(sent[0].payload).sort()).toEqual(['index', 'runId'])
    expect(chips[0].getAttribute('aria-pressed')).toBe('true')
    expect(chips[0].classList.contains('is-chosen')).toBe(true)
    for (const chip of chips) expect(chip.disabled).toBe(true)
  })

  it('draws the booking payment card dark with a metal lock and unchanged wording', () => {
    mount()
    snapshot({ ...base, bookingPayment: { id: 'p1', seller: '예시 숙소', amount: 150_000, state: 'ready' } })
    const card = host.querySelector('article[aria-label="예약 결제 확인"]')!
    expect(card.querySelector('svg[data-metal="lock"]')?.getAttribute('aria-hidden')).toBe('true')
    const ids = [...card.querySelectorAll('svg[data-metal] [id]')].map(element => element.id)
    expect(ids.length).toBeGreaterThan(0)
    for (const element of card.querySelectorAll('svg[data-metal] [fill^="url(#"], svg[data-metal] [stroke^="url(#"]')) {
      const ref = (element.getAttribute('fill')?.startsWith('url(') ? element.getAttribute('fill') : element.getAttribute('stroke'))!.slice(5, -1)
      expect(ids).toContain(ref)
    }
    expect([...card.querySelectorAll('button')].map(item => item.textContent)).toEqual(['공식 결제 앱 열기', '카드 거래 내역 보기'])
  })

  it('requests hydration and rejects malformed or cross-thread native snapshots', () => {
    mount()
    expect(requests()).toEqual([{ version: 1, threadId: '', branchId: '', action: 'ready', payload: {} }])
    snapshot({ ...base, messages: [{ id: 'invalid', role: 'assistant', text: { html: 'text' } }] })
    expect(input().disabled).toBe(true)
    expect(readSnapshot({ ...base, threadId: 'thread-b' })).toBeNull()
    snapshot(base)
    expect(input().disabled).toBe(false)
  })

  it('sends all actions with the current conversation and branch after a thread switch', () => {
    mount()
    snapshot({ ...base, draft: 'A 전용 초안' })
    click('대화 B')
    expect(requests().at(-1)).toEqual({ version: 1, threadId: 'thread-a', branchId: 'branch-a', action: 'selectThread', payload: { id: 'thread-b' } })
    snapshot({ ...base, threadId: 'thread-b', branchId: 'branch-b', draft: 'B 전용 초안', threads: base.threads.map(thread => ({ ...thread, selected: thread.id === 'thread-b' })) })
    expect(input().value).toBe('B 전용 초안')
    click('설정')
    expect(requests().at(-1)).toEqual({ version: 1, threadId: 'thread-b', branchId: 'branch-b', action: 'navigate', payload: { panel: 'settings' } })
    click('더하기 메뉴')
    click('파일 첨부')
    expect(requests().at(-1)).toEqual({ version: 1, threadId: 'thread-b', branchId: 'branch-b', action: 'attach', payload: {} })
  })

  it('keeps fixed staff order and only marks the active room while omitting other rooms from the menu', () => {
    mount()
    const staffRooms = ['회장 이수빈', '과장 김호영', '대리 김규민', '대리 김서율']
      .map((title, index) => ({ id: `seat-${index}`, title, selected: false, working: index === 2 }))
    const threads = [...base.threads, ...staffRooms, { id: 'synthetic-qa', title: 'PC 원격 시험', selected: false }]
    snapshot({ ...base, threads, staffRooms })
    const menu = host.querySelector('.desktop-sidebar [aria-label="직원 채팅방"]')!
    const items = Array.from(menu.querySelectorAll('button'))
    expect(items.map(row => row.textContent?.trim())).toEqual(staffRooms.map(room => room.title))
    expect(items.map(row => Boolean(row.querySelector('[aria-label="작업 중"]')))).toEqual([false, false, true, false])
    expect(host.querySelector('.desktop-sidebar')?.textContent).not.toContain('PC 원격 시험')
    expect(host.querySelector('.desktop-sidebar')?.textContent).not.toContain('프로젝트')
    items[2].click()
    expect(requests().at(-1)).toMatchObject({ action: 'selectThread', payload: { id: 'seat-2' } })
  })

  it('puts the main chat above employees and preserves the saved employee name', () => {
    mount()
    const original = { id: 'thread-a', title: '과장 김호영', selected: true }
    snapshot({ ...base, threads: [original], staffRooms: [original] })
    const sidebar = host.querySelector('.desktop-sidebar')!
    expect(Array.from(sidebar.querySelectorAll('button'), row => row.textContent?.trim()).slice(0, 3))
      .toEqual(['사무실', '과장 김호영', '협력사 핫라인'])
    click('사무실')
    expect(requests().at(-1)).toMatchObject({ action: 'openOffice', threadId: 'thread-a' })
    const renamed = { ...original, title: '김호영 과장' }
    snapshot({ ...base, threads: [renamed], staffRooms: [renamed] })
    expect(host.querySelector('.topbar-title')?.textContent).toBe('김호영 과장')
    click('김호영 과장')
    expect(requests().at(-1)).toMatchObject({ action: 'selectThread', payload: { id: 'thread-a' } })
  })

  it('introduces 집순이 and opens the matching service from the first-chat card', () => {
    mount()
    const emptyChat = { ...base, singleConversation: true, officeSelected: true, showOfficeGuide: true, messages: [], tasks: [] }
    snapshot(emptyChat)
    const pane = host.querySelector('main.conversation') as HTMLElement
    Object.defineProperty(pane, 'scrollHeight', { get: () => 900 })
    snapshot({ ...emptyChat, officeCalendarReadGranted: false })
    const input = host.querySelector('textarea') as HTMLTextAreaElement
    expect(input.disabled).toBe(false)
    expect(host.querySelector('h1')?.textContent).toBe('안녕하세요, 집순이예요!')
    expect(pane.scrollTop).toBe(0)
    expect(requests().map(item => item.action)).not.toContain('requestOfficeCalendar')
    click('캘린더')
    expect(requests().at(-1)).toMatchObject({ action: 'requestOfficeCalendar', payload: {} })
    for (const [label, panel] of [['이메일', 'email'], ['연락처', 'contacts'], ['위치·지도', 'maps'], ['더보기 · 전체 앱과 서비스', 'services']]) {
      const item = Array.from(host.querySelectorAll<HTMLButtonElement>('.office-guide button')).find(el => el.textContent === label)
      expect(item).toBeDefined()
      act(() => item?.click())
      expect(requests().at(-1)).toMatchObject({ action: 'navigate', payload: { panel } })
    }
    expect(input.value).toBe('')
    expect(requests().map(item => item.action)).not.toContain('send')
    click('바로 대화하기')
    expect(requests().at(-1)).toMatchObject({ action: 'dismissOfficeGuide', payload: {} })
    snapshot({ ...emptyChat, showOfficeGuide: false, officeCalendarReadGranted: true })
    expect(host.querySelector('.office-guide')).toBeNull()
    expect(readSnapshot({ ...base, officeSelected: false, showOfficeGuide: true })).toBeNull()
    expect(postIntent(base, { action: 'requestOfficeCalendar' })).toBe(false)
  })

  it.each([
    ['안 쓴 구매후기 챙기기', '올리기 전에 보여 줘'],
    ['오늘 출석 체크 챙기기', '직접 참여하거나 인증해야 하는 출석'],
    ['안 쓰는 사이트 탈퇴 정리', '내가 확인한 뒤에 탈퇴'],
  ])('sends %s as a normal scoped chat request once', (label, boundary) => {
    mount()
    snapshot({ ...base, singleConversation: true, officeSelected: true, showOfficeGuide: true, messages: [], tasks: [] })
    const job = Array.from(host.querySelectorAll<HTMLButtonElement>('main .quick-jobs button')).find(el => el.textContent === label)
    expect(job).toBeDefined()
    act(() => { job?.click(); job?.click() })
    const sends = requests().filter(item => item.action === 'send')
    expect(sends).toHaveLength(1)
    expect(sends[0]).toMatchObject({ threadId: base.threadId, branchId: base.branchId,
      payload: { text: expect.stringContaining(boundary) } })
  })

  it('keeps the service and job guide reachable in an existing conversation with a job running', () => {
    mount()
    const existing = running({ singleConversation: true, officeSelected: true, showOfficeGuide: true,
      messages: [{ id: 'prior-answer', role: 'assistant', text: 'Saved answer' }] })
    snapshot(existing)
    expect(host.querySelector('.transcript .messages .message')).not.toBeNull()
    expect(host.querySelector('.transcript .welcome--compact h1')?.textContent).toBe('집순이와 해볼 일')
    expect(host.querySelector('.transcript .quick-jobs')).not.toBeNull()
    snapshot({ ...existing, inlineLogin: true })
    expect(host.querySelector('.transcript .welcome--compact')).toBeNull()
    snapshot(existing)
    click('안내 닫기')
    expect(requests().at(-1)).toMatchObject({ action: 'dismissOfficeGuide' })
    snapshot({ ...existing, showOfficeGuide: false })
    expect(host.querySelector('.transcript .welcome--compact')).toBeNull()
    expect(host.querySelector('.transcript .messages .message')).not.toBeNull()
  })

  it('renders assistant output and evidence as text and opens the answer menu by native identity', () => {
    mount()
    const text = '<img src="https://invalid.example/image.png" onerror="alert(1)">\n<b>결과</b>'
    snapshot({
      ...base, messages: [{ id: 'answer-a', role: 'assistant', text }, { id: 'blank-progress', role: 'assistant', text: ' ' }],
      tasks: [{ id: 'run-a', phase: 'waiting_approval', label: '승인 검토', detail: '확인 요청', canCancel: false,
        evidence: [{ id: 'evidence-a', label: '호스트 결과', detail: text }] }],
    })
    expect(host.querySelectorAll('.message')).toHaveLength(1)
    expect(Array.from(host.querySelectorAll('.rich-answer > p'), node => node.textContent).join('\n')).toBe(text)
    openWork('run-a')
    expect(host.querySelector('.work-evidence p')?.textContent).toBe(text)
    expect(host.querySelector('.message img, .work-evidence img, .message b')).toBeNull()
    expect(postIntent(base, { action: 'copy', payload: { messageId: 'answer-a' } })).toBe(false)
    expect(host.querySelector('.work-card .work-state')?.textContent).toBe('승인 필요')
    click('답변 메뉴')
    click('더 보기')
    expect(requests().at(-1)).toMatchObject({ action: 'messageMenu', payload: { messageId: 'answer-a' } })
  })

  it('groupsConsecutiveAssistantAnswersUnderOneLabel', () => {
    mount()
    snapshot({ ...base, messages: [
      { id: 'a1', role: 'assistant', text: '하나' }, { id: 'a2', role: 'assistant', text: '둘' }] })
    expect(host.querySelectorAll('.message--assistant .message-label')).toHaveLength(1)
    snapshot({ ...base, messages: [
      { id: 'a1', role: 'assistant', text: '하나' }, { id: 'u1', role: 'user', text: '질문' }, { id: 'a2', role: 'assistant', text: '둘' }] })
    expect(host.querySelectorAll('.message--assistant .message-label')).toHaveLength(2)
  })

  it('lays out the owner bubble and the plain assistant answer in the main chat', () => {
    mount()
    snapshot({ ...base, singleConversation: true, messages: [
      { id: 'u1', role: 'user', text: '질문' }, { id: 'a1', role: 'assistant', text: '답' },
    ] })
    expect(host.querySelector('.main-column--chat-design .message--user .message-text')?.textContent).toBe('질문')
    expect(host.querySelector('.main-column--chat-design .message--assistant .assistant-text')?.textContent).toBe('답')
  })

  it('copies a user message or assistant answer directly and omits work records and empty answers', () => {
    mount()
    snapshot({ ...base, messages: [
      { id: 'u1', role: 'user', text: '질문' },
      { id: 'a1', role: 'assistant', text: '답' },
      { id: 's1', role: 'system', text: '작업 기록' },
      { id: 'a2', role: 'assistant', text: ' ' },
    ] })
    click('내 메시지 복사')
    click('답변 복사')
    expect(requests().filter(r => r.action === 'copy')).toEqual([
      { version: 1, threadId: 'thread-a', branchId: 'branch-a', action: 'copy', payload: { messageId: 'u1' } },
      { version: 1, threadId: 'thread-a', branchId: 'branch-a', action: 'copy', payload: { messageId: 'a1' } },
    ])
    expect(host.querySelectorAll('.message-copy')).toHaveLength(2)
    expect(host.querySelector('[role="menu"]')).toBeNull()
    expect(postIntent({ ...base, messages: [{ id: 's1', role: 'system', text: '작업 기록' }] },
      { action: 'copy', payload: { messageId: 's1' } })).toBe(false)
  })

  it('copiesThroughAnswerMenuPopover', () => {
    mount()
    snapshot({ ...base, messages: [{ id: 'a1', role: 'assistant', text: '답' }, { id: 'u1', role: 'user', text: '질문' }] })
    const trigger = button('답변 메뉴')
    expect(trigger.getAttribute('aria-haspopup')).toBe('menu')
    expect(trigger.getAttribute('aria-expanded')).toBe('false')
    click('답변 메뉴')
    expect(trigger.getAttribute('aria-expanded')).toBe('true')
    expect(document.activeElement?.textContent).toBe('복사')
    expect(host.querySelectorAll('[role="menuitem"]')).toHaveLength(2)
    click('복사')
    expect(requests().at(-1)).toEqual({ version: 1, threadId: 'thread-a', branchId: 'branch-a', action: 'copy', payload: { messageId: 'a1' } })
    expect(host.querySelector('[role="menu"]')).toBeNull()
    expect(document.activeElement).toBe(trigger)
    click('메시지 메뉴')
    expect(requests().at(-1)).toMatchObject({ action: 'messageMenu', payload: { messageId: 'u1' } })
    expect(requests().filter(r => r.action === 'copy')).toHaveLength(1)
  })

  it('shows the action row only under the newest answer and keeps the others reachable', () => {
    mount()
    snapshot({ ...base, voiceDraftEpoch: 1, messages: [
      { id: 'a1', role: 'assistant', text: '첫 답' }, { id: 'u1', role: 'user', text: '질문' },
      { id: 'a2', role: 'assistant', text: '새 답' }, { id: 'p2', role: 'assistant', text: ' ' }] })
    const rows = [...host.querySelectorAll<HTMLElement>('.message-actions')]
    const shown = rows.filter(row => !row.classList.contains('message-actions--quiet'))
    expect(shown).toHaveLength(1)
    expect(shown[0].closest('.message')?.textContent).toContain('새 답')
    expect(shown[0].querySelector('[aria-label="답변 읽어주기"]')).not.toBeNull()
    expect(shown[0].querySelector('[aria-label="답변 메뉴"]')).not.toBeNull()
    // Older answers and the owner's message keep their labeled actions for keyboard and screen readers.
    expect(host.querySelectorAll('[aria-label="답변 메뉴"]')).toHaveLength(2)
    expect(host.querySelectorAll('[aria-label="답변 읽어주기"]')).toHaveLength(2)
    expect(host.querySelector('.message--user .message-actions')?.classList.contains('message-actions--quiet')).toBe(true)
    expect(host.querySelector('.message--user [aria-label="메시지 메뉴"]')).not.toBeNull()
  })

  it('opens message actions on long-press and right-click with the same handlers', () => {
    vi.useFakeTimers()
    try {
      mount()
      snapshot({ ...base, messages: [
        { id: 'a1', role: 'assistant', text: '첫 답' }, { id: 'u1', role: 'user', text: '질문' },
        { id: 'a2', role: 'assistant', text: '새 답' }] })
      const [older] = host.querySelectorAll<HTMLElement>('.message--assistant')
      const text = older.querySelector<HTMLElement>('.rich-answer')!
      const press = (type: string, x = 10, y = 10) =>
        act(() => { text.dispatchEvent(new MouseEvent(type, { bubbles: true, clientX: x, clientY: y, button: 0 })) })

      // A short tap or a scroll does nothing.
      press('pointerdown'); act(() => { vi.advanceTimersByTime(200) }); press('pointerup')
      act(() => { vi.advanceTimersByTime(600) })
      expect(host.querySelector('[role="menu"]')).toBeNull()
      press('pointerdown'); press('pointermove', 10, 60); act(() => { vi.advanceTimersByTime(600) })
      expect(host.querySelector('[role="menu"]')).toBeNull()

      // A held press opens this answer's menu, in view, and copies this answer.
      press('pointerdown'); act(() => { vi.advanceTimersByTime(600) })
      expect(older.querySelector('[role="menu"]')).not.toBeNull()
      expect(older.querySelector('.message-actions')?.classList.contains('message-actions--quiet')).toBe(false)
      expect(document.activeElement?.textContent).toBe('복사')
      act(() => { (document.activeElement as HTMLElement).click() })
      expect(requests().at(-1)).toMatchObject({ action: 'copy', payload: { messageId: 'a1' } })
      expect(host.querySelector('[role="menu"]')).toBeNull()

      // Right-click opens the same menu; on the owner's message it opens the existing message menu.
      act(() => { vi.advanceTimersByTime(1000) })
      act(() => { text.dispatchEvent(new MouseEvent('contextmenu', { bubbles: true, cancelable: true })) })
      expect(older.querySelector('[role="menu"]')).not.toBeNull()
      act(() => { (older.querySelectorAll('[role="menuitem"]')[1] as HTMLElement).click() })
      expect(requests().at(-1)).toMatchObject({ action: 'messageMenu', payload: { messageId: 'a1' } })
      const bubble = host.querySelector<HTMLElement>('.message--user .message-text')!
      const event = new MouseEvent('contextmenu', { bubbles: true, cancelable: true })
      act(() => { bubble.dispatchEvent(event) })
      expect(event.defaultPrevented).toBe(true)
      expect(requests().at(-1)).toMatchObject({ action: 'messageMenu', payload: { messageId: 'u1' } })
      act(() => { bubble.dispatchEvent(new MouseEvent('pointerdown', { bubbles: true, button: 0 })) })
      act(() => { vi.advanceTimersByTime(600) })
      expect(requests().filter(r => r.action === 'messageMenu' && r.payload.messageId === 'u1')).toHaveLength(2)
    } finally {
      vi.useRealTimers()
    }
  })

  it('closesAnswerMenuOnEscapeAndOutsideTap', () => {
    mount()
    snapshot({ ...base, messages: [{ id: 'a1', role: 'assistant', text: '답' }] })
    click('답변 메뉴')
    act(() => { document.activeElement?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })) })
    expect(host.querySelector('[role="menu"]')).toBeNull()
    expect(document.activeElement).toBe(button('답변 메뉴'))
    click('답변 메뉴')
    act(() => { document.body.dispatchEvent(new Event('pointerdown', { bubbles: true })) })
    expect(host.querySelector('[role="menu"]')).toBeNull()
  })

  it('keeps the first draft on a busy submission rejection and reuses its retry token', () => {
    mount()
    const active = running()
    snapshot(active)
    edit('원문을 유지합니다')
    expect(requests().at(-1)).toMatchObject({ action: 'draft', payload: { text: '원문을 유지합니다' } })
    click('다음에 보내기')
    const sent = requests().at(-1)
    expect(sent).toMatchObject({ action: 'send', payload: { text: '원문을 유지합니다', submitToken: expect.stringMatching(/^[0-9a-f-]{36}$/) } })
    expect(button('다음에 보내기').disabled).toBe(true)
    expect(input().value).toBe('원문을 유지합니다')

    snapshot({ ...active, draft: '원문을 유지합니다', status: '현재 요청을 대기열에 넣을 수 없습니다.', composerEpoch: 1 })
    expect(input().value).toBe('원문을 유지합니다')
    expect(button('다음에 보내기').disabled).toBe(false)
    click('다음에 보내기')
    expect(requests().at(-1)).toEqual(sent)

    snapshot({ ...active, draft: '', composerEpoch: 2 })
    expect(input().value).toBe('')
    expect(button('다음에 보내기').disabled).toBe(true)
  })

  it('ignores an intermediate stale draft echo and preserves a newer edit during submit', () => {
    mount()
    snapshot(base)
    edit('첫 지시')
    snapshot({ ...base, status: '다른 상태 이벤트' })
    expect(input().value).toBe('첫 지시')
    click('보내기')
    edit('이어서 쓴 지시')
    snapshot({ ...base, draft: '', composerEpoch: 1 })
    expect(input().value).toBe('이어서 쓴 지시')
    expect(button('보내기').disabled).toBe(false)
  })

  it('gives a new attachment-only request an independent token', () => {
    mount()
    snapshot({ ...base, attachments: [{ id: 'first-file', name: '첫 자료.txt' }] })
    click('보내기')
    const first = requests().at(-1)
    expect(first).toMatchObject({ action: 'send', payload: { text: '' } })
    snapshot({ ...base, attachments: [], composerEpoch: 1 })
    expect(button('보내기').disabled).toBe(true)
    snapshot({ ...base, attachments: [{ id: 'second-file', name: '다른 자료.txt' }], composerEpoch: 1 })
    click('보내기')
    expect(requests().at(-1).payload.submitToken).not.toBe(first.payload.submitToken)
  })

  it('removes a selected file and opens chat actions without leaving the conversation', () => {
    mount()
    snapshot({ ...base, draft: '요청 원문', attachments: [{ id: 'unused-file', name: '다른 자료.txt' }] })
    click('다른 자료.txt 빼기')
    expect(requests().at(-1)).toMatchObject({ threadId: 'thread-a', branchId: 'branch-a',
      action: 'removeAttachment', payload: { id: 'unused-file' } })
    snapshot({ ...base, draft: '요청 원문', canCancelPreparation: true, otherApprovalPending: true })
    click('준비 취소')
    expect(requests().at(-1)).toMatchObject({ action: 'cancelPreparation', payload: {} })
    click('확인이 필요한 대화 열기')
    expect(requests().at(-1)).toMatchObject({ action: 'openWaitingApproval', payload: {} })
    expect(host.querySelector('.desktop-sidebar .more-menu')).toBeNull()
    click('이 대화')
    expect(requests().at(-1)).toMatchObject({ action: 'manageThreads' })
    expect(input().value).toBe('요청 원문')
    expect(host.textContent).not.toContain('기존 화면')
  })

  it('pins stop and steer to the native execution id and action epoch', () => {
    mount()
    snapshot(running({ draft: '현재 작업 추가 지시' }))
    click('현재 작업 중단')
    expect(requests().at(-1)).toMatchObject({ action: 'stop', payload: { runId: 'run-a', actionEpoch: 2 } })
    const newer = running({ activeRunId: 'run-b', actionEpoch: 3, tasks: [{ id: 'run-b', phase: 'running', label: '다음 작업', detail: '', canCancel: true }], draft: '다음 작업 추가 지시' })
    snapshot(newer)
    expect(postIntent(newer, { action: 'stop', payload: { runId: 'run-a', actionEpoch: 2 } })).toBe(false)
    click('추가 지시')
    expect(requests().at(-1)).toMatchObject({ action: 'steer', payload: { runId: 'run-b', actionEpoch: 3, text: '다음 작업 추가 지시' } })
  })

  it('orders run controls stop, steer, send with icon-only steer and an up-arrow send while busy', () => {
    mount()
    snapshot(running({ draft: '현재 작업 추가 지시' }))
    const actions = button('다음에 보내기').parentElement!
    const labels = [...actions.querySelectorAll('button')].map(item => item.getAttribute('aria-label'))
    expect(labels).toEqual(['현재 작업 중단', '추가 지시', '다음에 보내기'])
    const steer = button('추가 지시')
    expect(steer.textContent).toBe('')
    expect(steer.title).toBe('실행 중인 작업에 추가 지시')
    const send = button('다음에 보내기')
    expect(send.textContent).toBe('')
    expect(send.querySelector('span')).toBeNull()
    expect(send.querySelector('svg')?.getAttribute('data-icon')).toBe('arrow')
    expect(steer.querySelector('svg')?.getAttribute('data-icon')).toBe('steer')
    expect(actions.lastElementChild).toBe(send)
  })

  it('keeps long input available for queued submission and respects the steer limit', () => {
    mount()
    const draft = '나'.repeat(4_001)
    snapshot(running({ draft }))
    expect(input().value).toBe(draft)
    expect(button('추가 지시').disabled).toBe(true)
    expect(button('다음에 보내기').disabled).toBe(false)
  })

  it('keeps a read-only question next to the composer and archives its notice after the reply', () => {
    mount()
    const messages: Snapshot['messages'] = [{ id: 'question-a', role: 'assistant', text: 'Which city?' }]
    const task = { id: 'ask-a', phase: 'waiting_input', label: '답변을 기다리고 있어요', detail: '아래에 답해 주시면 이 대화에서 이어갈게요.', canCancel: false }
    snapshot({ ...base, messages, tasks: [task] })
    expect(host.querySelector('.reply-needed')?.textContent).toBe(task.detail)
    expect(host.querySelector('[aria-label="일시 정지된 작업"]')).toBeNull()
    expect(input().disabled).toBe(false)
    snapshot({ ...base, messages: [...messages, { id: 'reply-a', role: 'user', text: 'Busan' }],
      tasks: [{ ...task, phase: 'clarification_record' }] })
    expect(host.querySelector('.reply-needed')).toBeNull()
    expect(host.querySelector('.work-cards')).toBeNull()
    expect(host.querySelector('details.task-evidence')).toBeNull()
  })

  it('reopens login from the original work item below newer chat', () => {
    mount()
    snapshot({ ...base, messages: [
      { id: 'hallym', role: 'user', text: '한림에듀 이어듣기' },
      { id: 'attendance', role: 'user', text: '출석 체크 해줘' },
    ], tasks: [{ id: 'hallym-run', messageId: 'hallym', phase: 'paused',
      label: '한림에듀 이어듣기', detail: '', canCancel: false, canReopenLogin: true }] })
    const log = host.querySelector('[role="log"]')!
    const button = log.querySelector<HTMLButtonElement>('[aria-label="사이트 로그인"] button')!
    expect(log.textContent!.indexOf('사이트 로그인 다시 열기')).toBeLessThan(log.textContent!.indexOf('출석 체크 해줘'))
    expect(button.textContent).toBe('사이트 로그인 다시 열기')
  })

  it('keeps voice controls scoped to the chat and requires user confirmation to send a transcript', () => {
    mount()
    const room: Snapshot = { ...base, voiceDraftEpoch: 1,
      messages: [{ id: 'answer-voice', role: 'assistant', text: '답변입니다.' }] }
    snapshot(room)
    click('답변 읽어주기')
    expect(requests().at(-1)).toMatchObject({ action: 'toggleAnswerSpeech', payload: { messageId: 'answer-voice' } })
    snapshot({ ...room, spokenMessageId: 'answer-voice' })
    click('답변 읽기 중지')
    click('음성 대화')
    expect(requests().at(-1)).toMatchObject({ action: 'openVoiceTalk', payload: {} })
    const review = { stage: 'review', blocked: false, transcript: '오늘 일정 알려줘', reply: '' } as const
    snapshot({ ...room, voiceTalk: review })
    expect(host.textContent).toContain(review.transcript)
    expect(requests().some(item => item.action === 'sendVoiceTalk')).toBe(false)
    click('이대로 보내기')
    expect(requests().at(-1)).toMatchObject({ action: 'sendVoiceTalk', branchId: 'branch-a', payload: {} })
    snapshot({ ...room, voiceTalk: { ...review, blocked: true } })
    expect(button('이대로 보내기').disabled).toBe(true)
    snapshot({ ...room, voiceTalk: { ...review, stage: 'speaking', transcript: '', reply: '읽는 답변' } })
    click('읽기 멈추고 말하기')
    expect(requests().at(-1)).toMatchObject({ action: 'listenVoiceTalk' })
    click('끝내기')
    expect(requests().at(-1)).toMatchObject({ action: 'closeVoiceTalk' })
  })

  it('retains the goal answer while attachments block replies and sends it once when cleared', () => {
    mount()
    const room: Snapshot = { ...base, messages: [{ id: 'ask', role: 'assistant', text: '어느 과정인가요?' }],
      tasks: [{ id: 'ask-run', phase: 'waiting_input', label: '', detail: '', canCancel: false,
        goalOwnerReply: true, choices: [{ label: '기본 과정', recommended: true }, { label: '다른 과정', recommended: false }] }] }
    snapshot(room)
    const reply = host.querySelector<HTMLInputElement>('input[aria-label="이어갈 작업에 답변"]')!
    const text = '심화 과정'
    act(() => {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(reply, text)
      reply.dispatchEvent(new Event('input', { bubbles: true }))
    })
    const send = { action: 'answerGoalQuestion', payload: { runId: 'ask-run', text } } as const
    for (const state of [{ preparingAttachments: true }, { attachments: [{ id: 'f', name: 'test.pdf' }] }]) {
      const blocked = { ...room, ...state }
      snapshot(blocked)
      expect(button('답변하고 계속').disabled).toBe(true)
      expect(button('다른 과정').disabled).toBe(true)
      expect(postIntent(blocked, send)).toBe(false)
      expect(postIntent(blocked, { action: 'chooseReply', payload: { runId: 'ask-run', index: 0 } })).toBe(false)
      expect(reply.value).toBe(text)
    }
    snapshot(room)
    click('답변하고 계속')
    click('답변하고 계속')
    expect(requests().filter(item => item.action === send.action)).toEqual([expect.objectContaining(send)])
    expect(postIntent({ ...room, tasks: [] }, send)).toBe(false)
  })

  it('sends one answer to the current question and preserves a composed reply', () => {
    mount()
    const question: Snapshot = { ...base,
      messages: [{ id: 'question', role: 'assistant', text: '어느 지역인가요?' }],
      tasks: [{ id: 'question-run', phase: 'waiting_input', label: '', detail: '', canCancel: false,
        choices: [{ label: '강릉', recommended: true }, { label: '삼척', recommended: false }] }],
    }
    snapshot({ ...question, draft: '직접 쓴 답' })
    expect(button('삼척').disabled).toBe(true)
    expect(input().value).toBe('직접 쓴 답')
    snapshot({ ...question, composerEpoch: 1 })
    expect(button('삼척').disabled).toBe(false)
    click('삼척')
    expect(button('삼척').disabled).toBe(true)
    expect(requests().at(-1)).toMatchObject({ action: 'chooseReply', threadId: 'thread-a', branchId: 'branch-a',
      payload: { runId: 'question-run', index: 1 } })
    const answered = { ...question, tasks: [] }
    snapshot(answered)
    expect(host.querySelector('.reply-options')).toBeNull()
    expect(postIntent(answered, { action: 'chooseReply', payload: { runId: 'question-run', index: 1 } })).toBe(false)
  })

  it('resumes only the foreground recovery named by its own task card', () => {
    mount()
    const waiting = { ...base, messages: [{ id: 'foreground-user', role: 'user' as const, text: '이어 듣기' }],
      tasks: [{ id: 'foreground-run', messageId: 'foreground-user', phase: 'waiting_goal',
        label: '영상 이어 보기', detail: '지금 이어가기 가능', canCancel: true, canResumeGoal: true }] }
    snapshot(waiting)
    openWork('foreground-run')
    click('지금 이어가기')
    expect(requests().at(-1)).toMatchObject({ action: 'resumeGoalWait', payload: { runId: 'foreground-run' } })
    expect(postIntent(waiting, { action: 'resumeGoalWait', payload: { runId: 'other' } })).toBe(false)
    expect(postIntent({ ...waiting, tasks: [] }, { action: 'resumeGoalWait', payload: { runId: 'foreground-run' } })).toBe(false)
  })

  it('cancels a timed goal from its own chat card without stopping another run', () => {
    mount()
    snapshot({ ...base, messages: [{ id: 'work-a', role: 'user', text: 'Continue tomorrow' }],
      tasks: [{ id: 'wait-a', messageId: 'work-a', phase: 'waiting_goal', label: '예약 시각에 이어가기',
        detail: '11월 25일 09:00 이후', canCancel: true }] })
    expect(host.querySelector('.work-card .work-state')?.textContent).toBe('재개 대기')
    expect([...host.querySelectorAll('button')].some(item => item.textContent === '예약 중지')).toBe(false)
    openWork('wait-a')
    click('예약 중지')
    expect(requests().at(-1)).toMatchObject({ action: 'stopGoalWait', payload: { runId: 'wait-a' } })
  })

  it('keeps a paused clarification visible and never targets a paused or completed historical run', () => {
    mount()
    const question = '탈퇴 확인 화면에서 어느 계정을 선택할까요?'
    const paused = { id: 'run-a', phase: 'paused', label: '확인 후 이어가기', detail: '소유자 확인 대기', canCancel: true,
      evidence: [{ id: 'e-a', label: '설정 화면 확인', detail: '확인할 계정 선택 단계' }] }
    const completed = { id: 'run-b', phase: 'completed', label: '응답 종료', detail: '', canCancel: true }
    const staleNativeTarget = running({ activeModelLabel: '테스트 모델', canSteer: true, draft: '이전 질문의 답을 작성 중',
      messages: [{ id: 'question', role: 'assistant', text: question }], tasks: [paused, completed] })
    snapshot(staleNativeTarget)
    expect(host.querySelector('.rich-answer')?.textContent).toBe(question)
    expect(host.querySelector('#work-run-a .work-state')?.textContent).toBe('작업 미완료')
    expect(host.querySelector('#work-run-b .work-state')?.textContent).toBe('응답 종료')
    expect(host.querySelector('details.task-evidence')).toBeNull()
    expect(host.querySelector('.active-model, [aria-label="추가 지시"], [aria-label="현재 작업 중단"]')).toBeNull()
    expect(input().value).toBe('이전 질문의 답을 작성 중')
    expect(button('보내기').disabled).toBe(false)
    const approval = { ...paused, phase: 'waiting_approval' }
    snapshot({ ...staleNativeTarget, actionEpoch: 3, tasks: [approval, completed] })
    expect(host.querySelector('.work-card--review .work-state')?.textContent).toBe('승인 필요')
    click('현재 작업 중단')
    expect(requests().at(-1)).toMatchObject({ action: 'stop', payload: { runId: 'run-a', actionEpoch: 3 } })
    expect(input().value).toBe('이전 질문의 답을 작성 중')
  })

  it('keeps new input with identical text when a coalesced send acknowledgment arrives after a pause', () => {
    mount()
    const draft = '가입한 계정을 확인해 주세요'
    snapshot({ ...base, draft })
    click('보내기')
    const first = requests().at(-1)
    edit('첫 요청 뒤의 수정')
    edit(draft)
    snapshot({ ...base, draft })
    snapshot({ ...base, ready: false, draft: '' })
    expect(input().value).toBe(draft)
    snapshot({ ...base, draft: '', composerEpoch: 1, status: '확인할 내용이 있어 일시 정지했습니다.' })
    expect(input().value).toBe(draft)
    expect(button('보내기').disabled).toBe(false)
    click('보내기')
    expect(requests().at(-1).payload.submitToken).not.toBe(first.payload.submitToken)
  })

  it('keeps the latest message reachable in a shortened pane and preserves manual reading position', () => {
    const callbacks = new Map<Element, () => void>()
    vi.stubGlobal('ResizeObserver', class {
      private target?: Element
      constructor(private readonly callback: () => void) {}
      observe(target: Element) { this.target = target; callbacks.set(target, this.callback) }
      disconnect() { if (this.target) callbacks.delete(this.target) }
    })
    mount()
    snapshot({ ...base, draft: '질문의 답을 적고 있습니다', messages: [{ id: 'long-answer', role: 'assistant', text: '길어진 답변\n'.repeat(100) }] })
    const pane = host.querySelector<HTMLElement>('main[aria-label="대화"]')
    if (!pane) throw new Error('Chat pane missing')
    let height = 510
    let offset = 0
    Object.defineProperties(pane, {
      clientHeight: { get: () => height }, scrollHeight: { get: () => 1_510 },
      scrollTop: { get: () => offset, set: (value: number) => { offset = Math.min(value, 1_510 - height) } },
    })
    act(() => { callbacks.get(pane)?.() })
    expect(pane.scrollTop).toBe(1_000)
    input().focus()
    height = 126
    act(() => { callbacks.get(pane)?.() })
    expect(pane.scrollTop).toBe(1_384)
    expect(document.activeElement).toBe(input())
    expect(input().value).toBe('질문의 답을 적고 있습니다')
    pane.scrollTop = 240
    act(() => { pane.dispatchEvent(new Event('scroll')) })
    height = 108
    act(() => { callbacks.get(pane)?.() })
    expect(pane.scrollTop).toBe(240)
    click('최근 메시지로 이동')
    expect(pane.scrollTop).toBe(1_402)
  })

  describe('header work line and composer sheet', () => {
    const scrolled: Array<{ id: string; options: unknown }> = []
    beforeEach(() => {
      scrolled.length = 0
      Object.defineProperty(Element.prototype, 'scrollIntoView', { configurable: true, writable: true,
        value(this: Element, options?: unknown) { scrolled.push({ id: this.id, options }) } })
    })
    afterEach(() => {
      delete (Element.prototype as { scrollIntoView?: unknown }).scrollIntoView
      vi.useRealTimers()
    })

    const message: Snapshot['messages'][number] = { id: 'u1', role: 'user', text: '자료를 정리해줘.' }

    it('headerShowsTaskAndOpensRecentWorkList', () => {
      mount()
      snapshot({ ...running(), singleConversation: true, messages: [message],
        tasks: [{ id: 'run-a', messageId: 'u1', phase: 'running', label: '자료 정리', detail: '', canCancel: true }] })
      const line = host.querySelector<HTMLButtonElement>('[data-testid="header-progress"] .header-work')
      expect(line?.tagName).toBe('BUTTON')
      expect(line?.textContent).toBe('자료 정리 · 진행 중')
      expect(host.querySelector('.current-work')).toBeNull()
      act(() => { line?.click() })
      expect(host.querySelector('.work-history-list')?.textContent).toContain('자료 정리')
      expect(scrolled).toEqual([])
      snapshot({ ...base, singleConversation: true, messages: [message],
        tasks: [{ id: 'run-a', messageId: 'u1', phase: 'completed', label: '자료 정리', detail: '', canCancel: false }] })
      expect(host.querySelector('.header-work')).toBeNull()
      act(() => { host.querySelector<HTMLDialogElement>('dialog[open]')?.dispatchEvent(new Event('close')) })
      click('집순이 메뉴 열기')
      act(() => { [...host.querySelectorAll<HTMLButtonElement>('dialog[open] button.zu-row')].find(item => item.textContent?.includes('진행 중인 작업'))!.click() })
      expect(host.querySelector('.work-history-list')?.textContent).toContain('자료 정리')
    })

    it('shows increasing elapsed time from the actual start and omits unknown times', () => {
      vi.useFakeTimers()
      vi.setSystemTime(new Date('2026-11-24T12:00:30Z'))
      mount()
      snapshot({ ...running(), singleConversation: true, messages: [message], tasks: [
        { id: 'run-a', phase: 'running', label: '온라인 교육', detail: '영상 재생 중', canCancel: true,
          startedAt: new Date('2026-11-24T12:00:00Z').getTime(), progress: { done: 0, total: 1, unit: 'lecture' } },
        { id: 'older', phase: 'completed', label: '이전 작업', detail: '', canCancel: false },
      ] })
      expect(host.querySelector('.header-work')?.textContent).toContain('0:30')
      expect(host.querySelector('#work-run-a .work-duration')?.textContent).toContain('0:30')
      expect(host.querySelector('#work-older .work-duration')).toBeNull()
      act(() => vi.advanceTimersByTime(1000))
      expect(host.querySelector('.header-work')?.textContent).toContain('0:31')
    })

    it('headerShowsTaskCountForTwoLiveTasks', () => {
      mount()
      snapshot({ ...running(), singleConversation: true, messages: [message], tasks: [
        { id: 'l1', messageId: 'u1', phase: 'running', label: '첫째 작업', detail: '', canCancel: true },
        { id: 'l2', messageId: 'u1', phase: 'queued', label: '둘째 작업', detail: '', canCancel: true },
        { id: 'p1', messageId: 'u1', phase: 'paused', label: '멈춘 작업', detail: '', canCancel: true },
      ] })
      const line = host.querySelector<HTMLButtonElement>('.header-work')
      expect(line?.textContent).toBe('첫째 작업 · 진행 중 · 외 1개')
      act(() => { line?.click() })
      expect([...host.querySelectorAll('.work-history-row')].map(row => row.querySelector('.work-title')?.textContent))
        .toEqual(['첫째 작업', '둘째 작업', '멈춘 작업'])
      snapshot({ ...base, singleConversation: true, messages: [message], tasks: [
        { id: 'w1', messageId: 'u1', phase: 'waiting_goal', label: '예약 작업', detail: '', canCancel: true }] })
      expect(host.querySelector('.header-work')?.textContent).toBe('예약 작업 · 재개 대기')
    })

    it('modelChoiceMovedIntoComposerSheetAndSendsSelectModel', () => {
      mount()
      snapshot(running({ singleConversation: true, activeModelLabel: '테스트 모델' }))
      expect(host.querySelector('.topbar select')).toBeNull()
      expect(host.querySelector('[aria-label="다음 답변 방식"]')).toBeNull()
      expect(host.querySelector('.topbar .active-model')).toBeNull()
      expect(host.querySelector('.composer-sheet input[type="radio"]')).toBeNull()
      click('더하기 메뉴')
      const radios = [...host.querySelectorAll<HTMLInputElement>('.composer-sheet input[type="radio"]')]
      expect(radios.map(radio => radio.closest('label')?.textContent)).toEqual(['자동 선택', '테스트 모델'])
      expect(radios.map(radio => radio.checked)).toEqual([true, false])
      expect(host.querySelector('.composer-sheet')?.textContent).toContain('실행 중: 테스트 모델')
      act(() => { radios[1].click() })
      expect(requests().at(-1)).toEqual({ version: 1, threadId: 'thread-a', branchId: 'branch-a',
        action: 'selectModel', payload: { id: 'local-test' } })
      snapshot(running({ singleConversation: true, activeModelLabel: '테스트 모델', modelId: 'local-test', modelLabel: '테스트 모델' }))
      expect([...host.querySelectorAll<HTMLInputElement>('.composer-sheet input[type="radio"]')].map(radio => radio.checked)).toEqual([false, true])
      click('파일 첨부')
      expect(requests().at(-1)).toMatchObject({ action: 'attach', payload: {} })
    })

    it('composerHidesGenericStatusButKeepsVoiceAndLengthNotes', () => {
      mount()
      snapshot({ ...base, status: '작업을 진행하고 있어요', voiceDraftEpoch: 0 })
      const status = () => host.querySelector('.composer-status')?.textContent
      expect(status()).toBe('')
      snapshot({ ...base, status: '작업을 진행하고 있어요', voiceDraftEpoch: 0, voicePrompt: 'listening' })
      expect(status()).toBe('듣고 있어요. 다 말했으면 마이크를 다시 누르세요.')
      snapshot({ ...base, status: '작업을 진행하고 있어요', voiceDraftEpoch: 0 })
      edit('가'.repeat(12_001))
      expect(status()).toBe('12,000자를 넘는 요청은 파일로 첨부해 주세요.')
      edit('짧은 글')
      expect(status()).toBe('')
      postMessage.mockImplementation(() => { throw new Error('bridge down') })
      act(() => { document.dispatchEvent(new Event('visibilitychange')) })
      expect(status()).toBe('앱에 연결하지 못했습니다. 입력을 보존하고 있습니다.')
    })

    it('composerShowsDisconnectedNoteWithoutNativeBridge', () => {
      mount(false)
      expect(host.querySelector('.composer-status')?.textContent).toBe('Android 앱에서 대화를 열어 주세요.')
    })

    it('announcesATaskEndingOnceInTheConversationLiveRegion', () => {
      mount()
      const region = () => host.querySelector('.conversation-wrap > .sr-only[role="status"]')?.textContent
      const task = (phase: string, id = 'run-a', label = '자료 정리') => ({ id, phase, label, detail: '', canCancel: false })
      snapshot({ ...base, tasks: [task('completed', 'old', '예전 작업')] })
      expect(region()).toBe('')
      snapshot({ ...running(), tasks: [task('running')] })
      expect(region()).toBe('자료 정리')
      snapshot({ ...base, tasks: [task('completed')] })
      expect(region()).toBe('자료 정리 응답 종료')
      snapshot({ ...base, tasks: [task('completed')], status: '다시 받은 같은 상태' })
      expect(region()).toBe('자료 정리 응답 종료')
      snapshot({ ...running({ activeRunId: 'run-b' }), tasks: [task('completed'), task('running', 'run-b', '다음 작업')] })
      expect(region()).toBe('다음 작업')
      snapshot({ ...base, tasks: [task('completed'), task('failed', 'run-b', '다음 작업')] })
      expect(region()).toBe('다음 작업 실패')
    })

    it('does not announce an ended task when a goal continues in a successor', () => {
      mount()
      const region = () => host.querySelector('.conversation-wrap > .sr-only[role="status"]')?.textContent
      const task = (phase: string) => ({ id: 'run-a', phase, label: '자료 정리', detail: '', canCancel: false })
      snapshot({ ...running(), tasks: [task('running')] })
      expect(region()).toBe('자료 정리')
      snapshot({ ...base, tasks: [task('handed_off')] })
      expect(region()).toBe('')
    })

    it('announcesAllTasksThatEndInTheSameSnapshot', () => {
      mount()
      const region = () => host.querySelector('.conversation-wrap > .sr-only[role="status"]')?.textContent
      const task = (id: string, phase: string, label: string) => ({ id, phase, label, detail: '', canCancel: false })
      snapshot({ ...running(), tasks: [task('a', 'running', '자료 정리'), task('b', 'running', '표 만들기')] })
      snapshot({ ...base, tasks: [task('a', 'completed', '자료 정리'), task('b', 'failed', '표 만들기')] })
      expect(region()).toBe('작업 2개가 끝났어요: 자료 정리 응답 종료, 표 만들기 실패')
    })

    it('announcesOnlyTasksSeenRunningAndForgetsTasksThatLeftTheList', () => {
      mount()
      const region = () => host.querySelector('.conversation-wrap > .sr-only[role="status"]')?.textContent
      const task = (id: string, phase: string, label: string) => ({ id, phase, label, detail: '', canCancel: false })
      snapshot({ ...base, tasks: [task('q', 'queued', '대기만 한 작업')] })
      snapshot({ ...base, tasks: [task('q', 'completed', '대기만 한 작업')] })
      expect(region()).toBe('')
      snapshot({ ...running(), tasks: [task('a', 'running', '사라진 작업')] })
      snapshot({ ...base, tasks: [] })
      snapshot({ ...base, tasks: [task('a', 'completed', '사라진 작업')] })
      expect(region()).toBe('')
    })

    it('showsANewStatusForSixSecondsAndRestartsOnADifferentText', () => {
      vi.useFakeTimers()
      mount()
      const status = () => host.querySelector('.composer-status')?.textContent
      const advance = (ms: number) => act(() => { vi.advanceTimersByTime(ms) })
      snapshot(base)
      expect(status()).toBe('')
      snapshot({ ...base, status: '현재 요청을 대기열에 넣을 수 없습니다.' })
      expect(status()).toBe('현재 요청을 대기열에 넣을 수 없습니다.')
      expect(host.querySelector('.composer-status')?.getAttribute('role')).toBe('status')
      advance(5_999)
      expect(status()).toBe('현재 요청을 대기열에 넣을 수 없습니다.')
      advance(1)
      expect(status()).toBe('')
      snapshot({ ...base, status: '현재 요청을 대기열에 넣을 수 없습니다.', composerEpoch: 1 })
      expect(status()).toBe('')
      snapshot({ ...base, status: '확인할 내용이 있어 일시 정지했습니다.' })
      advance(4_000)
      snapshot({ ...base, status: '다른 안내' })
      advance(4_000)
      expect(status()).toBe('다른 안내')
      advance(2_000)
      expect(status()).toBe('')
      snapshot({ ...base, status: '지워질 안내' })
      expect(status()).toBe('지워질 안내')
      snapshot({ ...base, status: '' })
      expect(status()).toBe('')
    })

    it('keepsConnectionProblemsAheadOfATransientStatus', () => {
      vi.useFakeTimers()
      mount()
      const status = () => host.querySelector('.composer-status')?.textContent
      snapshot(base)
      snapshot({ ...base, status: '잠깐 보이는 안내' })
      expect(status()).toBe('잠깐 보이는 안내')
      postMessage.mockImplementation(() => { throw new Error('bridge down') })
      act(() => { document.dispatchEvent(new Event('visibilitychange')) })
      expect(status()).toBe('앱에 연결하지 못했습니다. 입력을 보존하고 있습니다.')
      act(() => { vi.advanceTimersByTime(6_000) })
      expect(status()).toBe('앱에 연결하지 못했습니다. 입력을 보존하고 있습니다.')
    })

    it('workListPrefersActiveRunThenWebsiteThenFirst', () => {
      mount()
      const tasks = [
        { id: 'l1', messageId: 'u1', phase: 'running', label: '첫째 작업', detail: '', canCancel: true },
        { id: 'l2', messageId: 'u1', phase: 'running', label: '둘째 작업', detail: '', canCancel: true },
      ]
      const press = () => act(() => { host.querySelector<HTMLButtonElement>('.header-work')?.click() })
      const first = () => host.querySelector('.work-history-row .work-title')?.textContent
      snapshot({ ...running({ activeRunId: 'l2' }), singleConversation: true, messages: [message], tasks })
      press()
      expect(first()).toBe('둘째 작업')
      const website = { id: 'w', runId: 'wr', messageId: 'u1', title: '한림에듀', status: '확인 중', steps: [], working: true }
      snapshot({ ...running({ activeRunId: 'l2' }), singleConversation: true, messages: [message], tasks, websiteCard: website })
      expect(host.querySelector('.header-work')?.textContent).toBe('둘째 작업 · 진행 중 · 외 2개')
      press()
      expect(first()).toBe('둘째 작업')
      snapshot({ ...running({ activeRunId: null }), singleConversation: true, messages: [message], tasks, websiteCard: website })
      press()
      expect(first()).toBe('한림에듀')
      snapshot({ ...running({ activeRunId: null }), singleConversation: true, messages: [message], tasks })
      press()
      expect(first()).toBe('첫째 작업')
    })

    it('startingVoiceInputClosesTheComposerSheetForGood', () => {
      mount()
      snapshot({ ...base, voiceDraftEpoch: 0 })
      click('더하기 메뉴')
      expect(host.querySelector('.composer-sheet .zu-sheet-body')).not.toBeNull()
      click('음성으로 입력')
      expect(requests().at(-1)).toMatchObject({ action: 'startVoicePrompt' })
      expect(host.querySelector('.composer-sheet .zu-sheet-body')).toBeNull()
      snapshot({ ...base, voiceDraftEpoch: 0, voicePrompt: 'listening' })
      snapshot({ ...base, voiceDraftEpoch: 1 })
      expect(host.querySelector('[aria-label="더하기 메뉴"]')).not.toBeNull()
      expect(host.querySelector('.composer-sheet .zu-sheet-body')).toBeNull()
    })

    it('composerSheetExplainsAnEmptyModelList', () => {
      mount()
      snapshot({ ...base, models: [] })
      click('더하기 메뉴')
      expect(host.querySelector('.composer-sheet')?.textContent).toContain('선택할 수 있는 답변 방식이 없어요')
      expect(host.querySelector('.composer-sheet input[type="radio"]')).toBeNull()
    })
  })
})

describe('native collaboration', () => {
  const room: CollaborationSnapshot = { bindingEpoch: 7, available: true, loading: false, status: '', cursor: 0, messages: [] }
  const message: CollaborationMessage = {
    sequence: 1, messageId: 'first', sender: 'codex', recipient: 'user', text: '<b>참고 자료</b>',
    createdAt: '2026-11-18T13:00:00Z', dataOnly: true, executionAuthority: false,
  }

  function collaboration() {
    const panel = host.querySelector<HTMLDivElement>('.collaboration')
    if (!panel) throw new Error('Collaboration panel missing')
    return panel
  }

  function editor() {
    const textarea = collaboration().querySelector('textarea')
    if (!textarea) throw new Error('Collaboration textarea missing')
    return textarea
  }

  it('keeps the normal conversation as default and opens collaboration only from navigation', () => {
    mount()
    snapshot({ ...base, draft: '일반 대화 초안' })
    expect(collaboration().hidden).toBe(true)
    click('협력사 핫라인')
    expect(requests().at(-1)).toEqual({ version: 1, threadId: 'thread-a', branchId: 'branch-a', action: 'navigate', payload: { panel: 'collab' } })
    expect(collaboration().hidden).toBe(false)
    expect(collaboration().textContent).toContain('협력사 핫라인 연결을 확인해 주세요.')
    expect(editor().disabled).toBe(true)
    expect(button('협력사 핫라인 새로고침').disabled).toBe(true)
    snapshot({ ...base, draft: '일반 대화 초안', collab: { ...room, available: false } })
    click('협력사 핫라인 새로고침')
    expect(requests().at(-1)).toMatchObject({ action: 'collabRefresh', payload: { bindingEpoch: 7 } })
    click('일반 대화로 돌아가기')
    expect(collaboration().hidden).toBe(true)
    expect(input().value).toBe('일반 대화 초안')
  })

  it('opens a native entry only once per token', () => {
    mount()
    snapshot({ ...base, collab: { ...room, openRequest: 1 } })
    expect(collaboration().hidden).toBe(false)
    expect(requests()).toHaveLength(1)
    click('일반 대화로 돌아가기')
    snapshot({ ...base, collab: { ...room, openRequest: 1 } })
    expect(collaboration().hidden).toBe(true)
    snapshot({ ...base, collab: { ...room, openRequest: 2 } })
    expect(collaboration().hidden).toBe(false)
  })

  it('shows sequenced data-only messages once and leaves peer text inert', () => {
    mount()
    snapshot({ ...base, collab: { ...room, cursor: 5, messages: [
      { ...message, sequence: 4, sender: 'claude', messageId: 'second', text: '호스트에 기록된 응답' },
      message,
      { ...message, sequence: 2 },
      { ...message, messageId: 'same-sequence' },
      { ...message, sequence: 5, messageId: 'authority', executionAuthority: true },
    ] } })
    click('협력사 핫라인')
    const texts = [...collaboration().querySelectorAll('.message-text')].map(item => item.textContent)
    expect(texts).toEqual(['<b>참고 자료</b>', '호스트에 기록된 응답'])
    expect(collaboration().querySelector('b')).toBeNull()
    expect(collaboration().textContent).toContain('협업 내용은 실행 승인을 대신하지 않습니다.')
    expect(requests().map(item => item.action)).toEqual(['ready', 'navigate'])
  })

  it('preserves rejected input, reuses the client id, and clears only after a confirmed host receipt', () => {
    mount()
    snapshot({ ...base, collab: room })
    click('협력사 핫라인')
    edit('다른 자료를 확인합니다', editor())
    click('협업 메시지 보내기')
    const sent = requests().at(-1)
    expect(sent).toMatchObject({ version: 1, threadId: 'thread-a', branchId: 'branch-a', action: 'collabSend',
      payload: { bindingEpoch: 7, text: '다른 자료를 확인합니다', recipient: 'all', clientMessageId: expect.stringMatching(/^[0-9a-f-]{36}$/) } })
    expect(collaboration().querySelectorAll('.collab-message')).toHaveLength(0)
    expect(editor().value).toBe('다른 자료를 확인합니다')
    expect(button('협업 메시지 보내기').disabled).toBe(true)
    const rejection = { bindingEpoch: 7, clientMessageId: sent.payload.clientMessageId, accepted: false, epoch: 1 }
    snapshot({ ...base, collab: { ...room, sendReceipt: rejection } })
    expect(editor().value).toBe('다른 자료를 확인합니다')
    click('일반 대화로 돌아가기')
    click('협력사 핫라인')
    expect(editor().value).toBe('다른 자료를 확인합니다')
    click('협업 메시지 보내기')
    expect(requests().at(-1)).toEqual(sent)
    snapshot({ ...base, collab: { ...room, sendReceipt: rejection } })
    expect(button('협업 메시지 보내기').disabled).toBe(true)
    snapshot({ ...base, collab: { ...room, sendReceipt: { ...rejection, accepted: true, epoch: 2 } } })
    expect(editor().value).toBe('')
    expect(collaboration().querySelectorAll('.collab-message')).toHaveLength(0)
  })

  it('preserves a pending draft across PC replacement and rejects stale actions and receipts', () => {
    mount()
    snapshot({ ...base, collab: room })
    click('협력사 핫라인')
    edit('작성 중인 협업 메시지', editor())
    click('협업 메시지 보내기')
    const old = requests().at(-1)
    const staleReceipt = { bindingEpoch: 7, clientMessageId: old.payload.clientMessageId, accepted: true, epoch: 1 }
    const replacement = { ...base, collab: { ...room, bindingEpoch: 8, sendReceipt: staleReceipt } }
    snapshot(replacement)
    expect(editor().value).toBe('작성 중인 협업 메시지')
    expect(collaboration().textContent).toContain('PC 연결이 바뀌었습니다.')
    expect(requests().filter(item => item.action === 'collabSend')).toHaveLength(1)
    expect(postIntent(replacement, { action: 'collabSend', payload: old.payload })).toBe(false)
    expect(postIntent(replacement, { action: 'collabRefresh', payload: { bindingEpoch: 7 } })).toBe(false)

    click('협업 메시지 보내기')
    const current = requests().at(-1)
    expect(current.payload.bindingEpoch).toBe(8)
    expect(current.payload.clientMessageId).not.toBe(old.payload.clientMessageId)
    snapshot({ ...replacement, collab: { ...replacement.collab, sendReceipt: { ...staleReceipt, clientMessageId: current.payload.clientMessageId } } })
    expect(editor().value).toBe('작성 중인 협업 메시지')
    expect(button('협업 메시지 보내기').disabled).toBe(true)
    snapshot({ ...replacement, collab: { ...replacement.collab, sendReceipt: { ...staleReceipt, bindingEpoch: 8, clientMessageId: current.payload.clientMessageId } } })
    expect(editor().value).toBe('')
  })
})

it('rejects chat snapshots carrying a stored staff profile', () => {
  mount()
  snapshot({ ...base, officeSelected: true })
  expect(() => button('직원 정보')).toThrow()
  expect(readSnapshot({ ...base, officeSelected: true, officeProfile: {} })).toBeNull()
})

it('offers only shown payment methods and drafts preparation for the exact booking', () => {
  mount()
  const item = { title: '시험캠핑', seller: '공식 예약처', room: 'A-06', dates: '2026-12-01 ~ 2026-12-02',
    party: '4명', total: '150,000원', methodOptions: ['card', 'bank_transfer'] }
  const show = (methodOptions: string[]) => snapshot({ ...base, messages: [{
    id: 'booking-review', role: 'assistant', text: '```service-result\n' + JSON.stringify({
      version: 1, kind: 'booking_review', items: [{ ...item, methodOptions }],
    }) + '\n```',
  }] })
  show(['card', 'unknown'])
  expect(() => button('카드결제 준비')).toThrow()
  show(item.methodOptions)
  expect(() => button('네이버페이 준비')).toThrow()
  click('카드결제 준비')
  const draft = requests().find(entry => entry.action === 'draft')?.payload.text
  expect(draft).toContain('A-06')
  expect(draft).toContain('150,000원')
  expect(draft).toContain('공식 결제 화면까지만')
  expect(requests().some(entry => entry.action === 'send' || entry.action === 'steer')).toBe(false)
})

it('drafts a read-only follow-up for the exact offer without submitting a reservation action', () => {
  mount()
  const value = JSON.stringify({
    version: 1, currency: 'KRW', checkIn: '2026-12-01', checkOut: '2026-12-02', guests: 4,
    stays: [{ name: '시험 캠핑장', room: '자리 A-04', area: '시험 지역', url: 'https://example.org/camp/a-04',
      checkedAt: '2026-11-24T20:10:00+09:00', online: 90000, onsite: 0, total: 90000, available: true }],
  })
  snapshot({ ...base, messages: [{ id: 'stay-details', role: 'assistant', text: '```stays\n' + value + '\n```' }] })
  host.querySelector('details')!.open = true
  click('집순이에게 더 물어보기')
  const draft = requests().find(entry => entry.action === 'draft')?.payload.text
  expect(draft).toContain('자리 A-04')
  expect(draft).toContain('2026-12-01 ~ 2026-12-02에 4명')
  expect(draft).toContain('진행 중인 다른 예약이나 선택은 그대로')
  expect(requests().some(entry => entry.action === 'send' || entry.action === 'steer')).toBe(false)
})

it('overlays only available sites on the matching map and drafts a recheck', () => {
  mount()
  const map = 'https://example.org/camp/layout.png'
  const value = JSON.stringify({
    version: 1, kind: 'camp_sites', items: [{ title: '시험 캠핑장', mapUrl: 'https://example.org/camp',
      mapImageUrl: map, inventoryUrl: 'https://example.org/booking', checkedAt: '2026-11-24T20:10:00+09:00',
      dates: '2026-12-01 ~ 2026-12-02', party: '4명', availableSites: 'A-04, A-12',
      pins: [{ site: 'A-12', x: 10, y: 10 }] }],
  })
  snapshot({ ...base, messages: [{ id: 'camp-map', role: 'assistant', text: '```service-result\n' + value + '\n```' }] })
  const response = (imageUrl: string) => act(() => {window.dispatchEvent(new CustomEvent('ziphap:stayPhoto', {detail: {
    messageId: 'camp-map', index: 0, kind: 'map', imageUrl, src: 'data:image/jpeg;base64,/9j/',
    pins: [{ site: 'A-04', x: 40, y: 65 }, { site: 'A-09', x: 65, y: 40 }, { site: 'A-12', x: 160, y: 20 }],
  }}))})
  click('채팅에서 배치도 보기')
  expect(requests().find(entry => entry.action === 'stayPhoto')?.payload).toEqual({ messageId: 'camp-map', index: 0, kind: 'map' })
  response('https://example.org/camp/wrong.png')
  expect(host.querySelector('.camp-map-pin')).toBeNull()
  click('채팅에서 배치도 보기')
  response(map)
  expect(host.querySelectorAll('.camp-map-pin')).toHaveLength(1)
  click('배치도 확대')
  expect(host.querySelector('.camp-map-picture.is-zoomed')).not.toBeNull()
  act(() => {host.querySelector<HTMLButtonElement>('[aria-label="빈자리 A-04"]')!.click()})
  click('이 자리 다시 확인')
  const draft = requests().find(entry => entry.action === 'draft')?.payload.text
  expect(draft).toContain('자리 A-04')
  expect(draft).toContain('2026-12-01 ~ 2026-12-02, 4명')
  expect(requests().some(entry => entry.action === 'send' || entry.action === 'steer')).toBe(false)
})

it('loads a selected photo using the original row after price sorting', () => {
  mount()
  const source = {
    room: '테스트 객실', area: '테스트 지역', checkedAt: '2026-11-24T20:10:00+09:00',
    onsite: 0, available: true, cancellation: null
  }
  const stays = [
    { ...source, name: '두 번째로 보이는 숙소', url: 'https://example.org/stay/a', online: 280000, total: 280000 },
    { ...source, name: '처음 보이는 숙소', url: 'https://example.org/stay/b', online: 90000, total: 90000 }
  ]
  const value = JSON.stringify({ version: 1, currency: 'KRW', checkIn: '2026-12-01', checkOut: '2026-12-02', guests: 2, stays })
  snapshot({ ...base, messages: [{ id: 'stay-answer', role: 'assistant', text: '```stays\n' + value + '\n```' }] })
  expect(requests().some(entry => entry.action === 'stayPhoto')).toBe(false)
  const row = host.querySelector('details')!
  row.open = true
  act(() => { row.querySelector<HTMLButtonElement>('.stay-actions button')!.click() })
  expect(requests().find(entry => entry.action === 'stayPhoto')?.payload).toEqual({ messageId: 'stay-answer', index: 1 })
  act(() => { window.dispatchEvent(new CustomEvent('ziphap:stayPhoto', {
    detail: { messageId: 'stay-answer', index: 1, src: 'data:image/jpeg;base64,/9j/', representative: true }
  })) })
  expect(row.querySelector('figcaption')?.textContent).toBe('숙소 대표 사진')
  expect(row.querySelector<HTMLImageElement>('.stay-thumbnail')?.getAttribute('src')).toBe('data:image/jpeg;base64,/9j/')
  const prepare = [...row.querySelectorAll('button')].find(button => button.textContent === '예약 준비')!
  act(() => { prepare.click() })
  const draft = requests().reverse().find(entry => entry.action === 'draft')?.payload.text
  expect(draft).toContain('총액 90,000원')
  expect(draft).toContain(stays[1].url)
  expect(draft).not.toContain(stays[0].url)
  expect(requests().some(entry => entry.action === 'send')).toBe(false)
})
