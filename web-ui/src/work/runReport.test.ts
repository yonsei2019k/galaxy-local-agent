import { afterEach, describe, expect, it, vi } from 'vitest'
import { postIntent, readSnapshot } from '../bridge'
import type { ConversationMessage, LiveWorkReport, Receipt, Snapshot, Task } from '../bridge'
import { runReport } from './runReport'
import { workHistory } from './workHistory'

const baseTask: Task = { id: 'run', label: '노트 정리', detail: '', phase: 'completed', canCancel: false, assistantMessageId: 'answer' }
const verified: Receipt = { complete: true, items: [{ title: '노트 저장', status: 'verified', verified: true, fields: [] }] }
const answer: ConversationMessage = { id: 'answer', role: 'assistant', text: '끝났어요', receipt: verified }
function update(id: string, state: LiveWorkReport['updates'][number]['state']) {
  return { id, state, label: '노트 조회', detail: '' }
}

describe('per-run chat history', () => {
  it('keeps one report for repeated page reads and distinct results', () => {
    const detail = '교육 설문 · docs.google.com'
    const report = runReport({ ...baseTask, liveReport: {
      plan: ['설문을 살펴봐요.', '설문을 살펴봐요', '개인 기억 검색'],
      updates: ['사이트 열기', '사이트 화면 확인', '사이트 조작'].map((label, index) =>
        ({ id: String(index), label, detail, state: 'verified' as const })).concat(
        { id: 'answer', label: '사이트 조작', detail: '설문 답변을 입력했어요', state: 'verified' }),
    } })
    expect(report.plan).toEqual(['설문을 살펴봐요.'])
    expect(report.updates.map(row => row.detail)).toEqual([detail, '설문 답변을 입력했어요'])
  })
  it('requires a matched terminal answer and a verified whole-request receipt to show completion', () => {
    expect(runReport(baseTask, answer).outcome).toBe('작업 완료')
    expect(runReport({ ...baseTask, goalVerified: true }).outcome).toBe('작업 완료')
    for (const other of [
      { ...answer, id: 'other' }, { ...answer, role: 'user' as const }, { ...answer, receipt: undefined },
      { ...answer, receipt: { complete: false, items: verified.items } },
      { ...answer, receipt: { complete: true, items: [] } },
      { ...answer, receipt: { complete: true, items: [{ ...verified.items[0], status: 'prepared' as const, verified: false }] } },
      { ...answer, runStatus: { phase: 'incomplete', label: '작업 미완료' } },
    ]) expect(runReport(baseTask, other).outcome).not.toBe('작업 완료')
    for (const phase of ['waiting_goal', 'failed', 'paused', 'cancelled']) {
      expect(runReport({ ...baseTask, phase }, answer).outcome).not.toBe('작업 완료')
    }
  })

  it('keeps everyday answers free of a work card but preserves standalone goals and plans', () => {
    const ordinary = runReport({ ...baseTask, evidence: [{ id: 'x', label: '모델 추론', detail: '응답 처리' }] },
      { ...answer, receipt: undefined })
    expect(ordinary.hasWork).toBe(false)
    expect(ordinary.goal).toBe('')
    expect(runReport(baseTask, { ...answer, id: 'other' }).hasWork).toBe(false)
    const planned = runReport({ ...baseTask, liveReport: { plan: [' 노트 찾기 ', '노트 찾기'], updates: [] } })
    expect(planned.plan).toEqual(['노트 찾기'])
    expect(planned.goal).toBe(baseTask.label)
    expect(runReport({ ...baseTask, liveReport: { goal: '일정 겹침 확인', plan: [], updates: [] } }).hasWork).toBe(true)
  })

  it('merges compact and detailed events by durable ID and preserves retries and obstacles', () => {
    const checked = { ...update('result', 'verified'), detail: '노트 한 개' }
    const task: Task = { ...baseTask, liveReport: { plan: ['노트 찾기'], updates: [
      update('obstacle', 'failed'), update('result', 'running'), checked, update('open', 'running'),
    ] }, evidence: [
      { id: 'plan', kind: 'plan', label: '계획', detail: '노트 찾기' },
      { kind: 'action', ...update('read', 'verified'), at: 50 },
      { ...checked, kind: 'result', at: 50 },
      { id: 'approve', kind: 'approval', label: '승인', detail: '저장 승인 대기', at: 60 },
    ] }
    const history = runReport(task)
    expect(history.updates.map(row => row.id)).toEqual(['read', 'obstacle', 'result', 'open'])
    expect(history.updates[2]).toMatchObject({ state: 'verified', at: 50, detail: '노트 한 개' })
    expect(history.latest?.state).toBe('unverified')
    expect(runReport({ ...task, phase: 'running' }).latest?.state).toBe('running')
    expect(history.additionalEvidence.map(row => row.id)).toEqual(['approve'])
    expect(task.liveReport!.updates.at(-1)?.state).toBe('running')
  })
})

const snapshot: Snapshot = {
  ready: true, threadId: 'room', branchId: 'branch', draft: '', busy: false, status: '',
  modelId: 'auto', modelLabel: '', threads: [], models: [], messages: [], tasks: [baseTask],
}
afterEach(() => { delete window.ziphapNative })

describe('historical page bridge', () => {
  it('keeps an outstanding owner response or login in the pending list when the room is revisited', () => {
    const history = workHistory({ ...snapshot, tasks: ['completed', 'waiting_login', 'waiting_input', 'incomplete']
      .map(phase => ({ ...baseTask, id: phase, phase })) })
    expect(history.active.map(row => row.phase)).toEqual(['waiting_login', 'waiting_input'])
    expect(history.recent.map(row => row.phase)).toEqual(['incomplete', 'completed'])
  })
  it('reads legacy snapshots and checks typed projection fields before accepting a new snapshot', () => {
    expect(readSnapshot(snapshot)).not.toBeNull()
    const task: Task = { ...baseTask, historyHasEarlier: true, evidence: [{ ...update('one', 'verified'), kind: 'file', at: 1 }],
      liveReport: { goal: '자료 정리', plan: [], updates: [{ ...update('one', 'verified'), at: 1 }] } }
    expect(readSnapshot({ ...snapshot, tasks: [task], hasNewerMessages: true })).not.toBeNull()
    for (const changed of [
      { ...task, liveReport: { ...task.liveReport, goal: 99 } }, { ...task, historyHasEarlier: 1 },
      { ...task, liveReport: { ...task.liveReport, updates: [{ ...update('one', 'verified'), at: -1 }] } },
      { ...task, evidence: [{ ...task.evidence![0], kind: 'unknown' }] },
      { ...task, evidence: [{ ...task.evidence![0], state: 'success' }] },
      { ...task, phase: 'failed', goalVerified: 'yes' },
    ]) expect(readSnapshot({ ...snapshot, tasks: [changed] })).toBeNull()
    expect(readSnapshot({ ...snapshot, hasEarlierMessages: 'true' })).toBeNull()
    expect(readSnapshot({ ...snapshot, messages: [{ ...answer, textHasMore: 'true' }] })).toBeNull()
    const settling = { ...task, phase: 'running', goalVerified: true as const }
    expect(readSnapshot({ ...snapshot, tasks: [settling] })).not.toBeNull()
    expect(runReport(settling, answer).outcome).toBe('진행 중')
  })

  it('allows only a page currently advertised for the bound conversation or run', () => {
    const send = vi.fn()
    window.ziphapNative = { postMessage: send }
    const scoped = { ...snapshot, hasEarlierMessages: true, tasks: [{ ...baseTask, historyHasEarlier: true }] }
    expect(postIntent(scoped, { action: 'pageEarlier' })).toBe(true)
    expect(postIntent(scoped, { action: 'pageNewer' })).toBe(false)
    expect(postIntent(scoped, { action: 'pageLatest' })).toBe(false)
    expect(postIntent(scoped, { action: 'loadEarlierWork', payload: { runId: 'other-room' } })).toBe(false)
    expect(postIntent({ ...scoped, tasks: [{ ...scoped.tasks[0], historyLoading: true }] },
      { action: 'loadEarlierWork', payload: { runId: 'run' } })).toBe(false)
    expect(postIntent(scoped, { action: 'loadEarlierWork', payload: { runId: 'run' } })).toBe(true)
    expect(JSON.parse(send.mock.calls[1][0])).toEqual({
      version: 1, action: 'loadEarlierWork', threadId: 'room', branchId: 'branch', payload: { runId: 'run' },
    })
    expect(postIntent({ ...scoped, hasNewerMessages: true }, { action: 'pageLatest' })).toBe(true)
    const visible = { ...scoped, messages: [{ ...answer, textHasMore: true }, { ...answer, id: 'short' }] }
    expect(postIntent(visible, { action: 'readFullMessage', payload: { messageId: 'answer' } })).toBe(true)
    for (const messageId of ['short', 'unknown']) {
      expect(postIntent(visible, { action: 'readFullMessage', payload: { messageId } })).toBe(false)
    }
  })
})
