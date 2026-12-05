import { Fragment, useLayoutEffect, useRef, useState } from 'react'
import { hideSheet, showSheet } from '../ui/sheetFocus'
import '../sheet.css'
import './work.css'
import { Character } from '../character/Character'
import { useCharacter } from '../character/useCharacter'
import { situationForPhase } from '../character/useCharacterMood'
import { Icon } from '../Icon'
import { Clay, type ClayName } from '../icons/Clay'
import { StickerText, withStickers } from '../icons/Sticker'
import type { ConversationMessage, Task } from '../bridge'
import { detailLine, friendlyStep, friendlySteps, verbatimSteps, workPresentation } from './workPresentation'
import { useWorkDuration } from './workHistory'
import { runReport } from './runReport'
import { publicWorkDetail, sameWorkCopy, workHeading, workPlanCopy, workUpdate } from './workCopy'
import { ReportDay, ReportStep, ReportTime } from './LiveWorkTranscript'

type WorkHistoryRows = { active: Task[]; recent: Task[] }

function SavedAnswer({ answer, enabled, onReadFullMessage }: {
  answer: ConversationMessage; enabled: boolean; onReadFullMessage?(id: string): void
}) {
  const [expanded, setExpanded] = useState(false)
  const text = answer.text
  // Fold at a Unicode code point boundary. Keep the saved original available at one tap.
  const prefix = Array.from(text.slice(0, 481)).slice(0, 240).join('')
  const long = prefix.length < text.length
  return <div className="report-saved-answer">
    <p dir="auto">{answer.textHasMore || (long && !expanded) ? prefix.trimEnd() + '…' : text}</p>
    {answer.textHasMore ? <button type="button" className="full-message-link" disabled={!enabled || !onReadFullMessage}
      onClick={() => onReadFullMessage?.(answer.id)}>전체 내용 읽기</button>
      : long && <button type="button" className="live-work-details" aria-expanded={expanded}
        onClick={() => setExpanded(!expanded)}>{expanded ? '답변 접기' : '답변 전체 보기'}</button>}
  </div>
}

// Clay icon at the leading edge of each row (design 2.0 icon rule): one per kind of state.
const historyClay: Record<string, ClayName> = { active: 'running', waiting: 'running', complete: 'tasks', review: 'bell', failed: 'bell' }

function HistoryRow({ task, request, onSelect }: { task: Task; request?: string; onSelect?(id: string): void }) {
  const state = workPresentation(task)
  const elapsed = useWorkDuration(task)
  return <li>
    <button type="button" data-work-id={task.id} className={`work-history-row work-card--${state.tone}`}
      onClick={() => onSelect?.(task.id)}>
      <Clay name={historyClay[state.tone] ?? 'running'} />
      <span className="work-text">
        <span className="work-title" dir="auto">{withStickers(workHeading(task, request))}</span>
        <span className="work-list-state"><StickerText text={[state.title, elapsed,
          sameWorkCopy(publicWorkDetail(task.detail), state.title) ? '' : detailLine(publicWorkDetail(task.detail))].filter(Boolean).join(' · ')} /></span>
      </span>
      <Icon name="chevronRight" className="work-chevron" />
    </button>
  </li>
}

export function WorkSheet({ task, answer, enabled, steps, history, requestFor, onSelect, onBack, onClose, onStopGoalWait, onResumeGoalWait, onLoadEarlier, onReadFullMessage }: {
  task: Task | null
  answer?: ConversationMessage
  enabled: boolean
  /** Replaces the steps derived from the task's evidence (website card live steps, shown verbatim). */
  steps?: string[]
  history?: WorkHistoryRows
  requestFor?(task: Task): string | undefined
  onSelect?(id: string): void
  onBack?(): void
  onClose(): void
  onStopGoalWait(runId: string): void
  onResumeGoalWait?(runId: string): void
  onLoadEarlier?(runId: string): void
  onReadFullMessage?(id: string): void
}) {
  const dialog = useRef<HTMLDialogElement>(null)
  const [character] = useCharacter()
  const open = task !== null || history !== undefined
  const elapsed = useWorkDuration(task ?? undefined)
  useLayoutEffect(() => {
    const element = dialog.current
    if (!element) return
    if (open) showSheet(element)
    else hideSheet(element)
  }, [open])
  useLayoutEffect(() => {
    const element = dialog.current
    if (!element?.open) return
    element.scrollTop = 0
    element.querySelector<HTMLButtonElement>(task ? '.work-history-back' : '.work-history-row, .work-history-heading button')?.focus()
  }, [open, task?.id])

  const presentation = task && workPresentation(task)
  const boundAnswer = answer?.role === 'assistant' && answer.id === task?.assistantMessageId ? answer : undefined
  const report = task && runReport(task, boundAnswer)
  const request = task ? requestFor?.(task) ?? '' : ''
  const heading = task ? workHeading(task, request) : ''
  const planCopy = task && report ? workPlanCopy(task.liveReport?.goal ?? '', report.plan, request, heading) : []
  const structured = Boolean(task?.liveReport || report?.updates.length)
  const showOutcome = structured || !!boundAnswer?.text.trim()
  const savedEvidence = structured ? report?.additionalEvidence ?? [] : (task?.evidence ?? []).flatMap(row => {
    const copy = workUpdate(row.label, row.detail, row.state)
    return copy ? [{ ...row, ...copy }] : []
  })
  const timeline = savedEvidence.filter(item => (friendlyStep(item.label) || item.detail))
    .sort((a, b) => (a.at ?? Number.MAX_SAFE_INTEGER) - (b.at ?? Number.MAX_SAFE_INTEGER))
  const hasTiming = timeline.some(item => item.at !== undefined)
  const stepList = task ? (steps ? verbatimSteps(steps).filter(step => !report?.updates.some(row => row.label === step || row.detail === step))
    : hasTiming || structured ? [] : friendlySteps(savedEvidence.map(row => row.label))) : []
  const evidence = savedEvidence.filter(item => item.detail)
  return <dialog ref={dialog} className={`sheet sheet--motion work-sheet${history ? ' work-sheet--history' : ''}`}
    aria-label={task ? `${heading} 상세` : history ? '작업 목록' : '작업 상세'}
    onClose={onClose} onClick={event => { if (event.target === event.currentTarget) onClose() }}>
    {!task && history && <div className="sheet-body work-history-list">
      <header className="work-history-heading"><h2>작업 목록</h2>
        <button type="button" className="sheet-close" onClick={onClose}>닫기</button>
      </header>
      {([['진행·대기 중', history.active], ['최근 작업', history.recent]] as const).map(([label, items]) =>
        items.length > 0 && <section key={label} aria-label={label}>
          <h2>{label} <span>{items.length}건</span></h2>
          <ul>{items.map(item => <HistoryRow key={item.id} task={item} request={requestFor?.(item)} onSelect={onSelect} />)}</ul>
        </section>)}
      {!history.active.length && !history.recent.length && <p>이 대화에 표시할 작업이 없어요.</p>}
    </div>}
    {task && presentation && <div className="sheet-body">
      {history && <button type="button" className="work-history-back" onClick={onBack}>
        <Icon name="back" /> 작업 목록
      </button>}
      <header className={`work-sheet-head work-card--${presentation.tone}`}>
        <Character choice={character} situation={situationForPhase(task.phase)} size={64} decorative />
        <div className="work-text">
          <h2 className="work-sheet-title" dir="auto">{withStickers(heading)}</h2>
          <p className="work-state">{[report?.outcome ?? presentation.title, elapsed].filter(Boolean).join(' · ')}</p>
        </div>
      </header>
      {planCopy.length > 0 && <section aria-label="작업 계획"><h2>계획</h2>
        <ol className="report-plan-list">{planCopy.map(line => <li key={line} dir="auto">{line}</li>)}</ol>
      </section>}
      {report?.detail && !showOutcome && <p className="work-sheet-detail" dir="auto"><StickerText text={report.detail} /></p>}
      {stepList.length > 0 && <section aria-label="진행 단계">
        <h2>진행 단계</h2>
        <ol className="work-steps">{stepList.map(step => <li key={step} dir="auto"><StickerText text={step} /></li>)}</ol>
      </section>}
      {task.historyHasEarlier && onLoadEarlier && <button type="button" className="work-page-link"
        disabled={!enabled || task.historyLoading} onClick={() => onLoadEarlier(task.id)}>
        {task.historyLoading ? '기록 불러오는 중' : '앞선 작업 기록 보기'}
      </button>}
      {!!report?.updates.length && <section aria-label="시간순 작업 기록">
        <h2>시간순 작업 기록</h2><ol className="report-timeline">{report.updates.map((row, i) => <Fragment key={row.id}>
          <ReportDay at={row.at} previous={report.updates[i - 1]?.at} /><ReportStep row={row} />
        </Fragment>)}</ol>
      </section>}
      {hasTiming ? <section aria-label={structured ? '추가 기록' : '시간순 작업 기록'}>
        <h2>{structured ? '추가 기록' : '시간순 작업 기록'}</h2>
        <ol className="work-timeline">{timeline.map((item, i) => <Fragment key={item.id}><ReportDay at={item.at} previous={timeline[i - 1]?.at} /><li>
          <ReportTime at={item.at} />
          <div>{friendlyStep(item.label) && <strong dir="auto"><StickerText text={friendlyStep(item.label)} /></strong>}
            {item.detail && <p dir="auto"><StickerText text={item.detail} /></p>}</div>
        </li></Fragment>)}</ol>
      </section> : evidence.length > 0 && <section aria-label="확인한 내용">
        <h2>확인한 내용</h2>
        <ul className="work-evidence">{evidence.map(item => <li key={item.id}>
          {friendlyStep(item.label) && <div className="evidence-label"><StickerText text={friendlyStep(item.label)} /></div>}
          <p dir="auto"><StickerText text={item.detail} /></p>
        </li>)}</ul>
      </section>}
      {showOutcome && report && <section aria-label="작업 결과">
        <h2>{task.finishedAt !== undefined || ['completed', 'failed', 'incomplete', 'interrupted', 'cancelled', 'handed_off'].includes(task.phase) ? '결과' : '현재 상태'}</h2>
        <div className="report-outcome"><strong>{report.outcome}</strong><ReportTime at={task.finishedAt} full /></div>
        {report.detail && !sameWorkCopy(report.detail, boundAnswer?.text ?? '') && <p dir="auto">{report.detail}</p>}
        {boundAnswer?.text.trim() && <SavedAnswer key={boundAnswer.id} answer={boundAnswer} enabled={enabled} onReadFullMessage={onReadFullMessage} />}
      </section>}
      {task.phase === 'waiting_goal' && task.canResumeGoal && enabled && onResumeGoalWait &&
        <button type="button" className="sheet-close" onClick={() => onResumeGoalWait(task.id)}>지금 이어가기</button>}
      {task.phase === 'waiting_goal' && task.canCancel && enabled &&
        <button type="button" className="work-stop" onClick={() => onStopGoalWait(task.id)}>예약 중지</button>}
      <button type="button" className="sheet-close" onClick={onClose}>닫기</button>
    </div>}
  </dialog>
}
