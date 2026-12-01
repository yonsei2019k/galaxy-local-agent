import type { ConversationMessage, Task } from '../bridge'
import { Icon } from '../Icon'
import { Character } from '../character/Character'
import { useCharacter } from '../character/useCharacter'
import { situationForPhase } from '../character/useCharacterMood'
import { workPresentation } from './workPresentation'
import { runReport, type ReportEntry } from './runReport'
import { MeasuredProgress } from './WorkCard'

const stateLabels = {
  running: '확인 중', verified: '확인함', prepared: '준비함', failed: '막힌 지점', unverified: '확인 필요',
}
const clock = new Intl.DateTimeFormat('ko-KR', { hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
const datedClock = new Intl.DateTimeFormat('ko-KR', { dateStyle: 'medium', timeStyle: 'short' })
const reportDate = new Intl.DateTimeFormat('ko-KR', { dateStyle: 'long' })

export function ReportTime({ at, full = false }: { at?: number; full?: boolean }) {
  if (at === undefined || !Number.isFinite(new Date(at).getTime())) return null
  return <time dateTime={new Date(at).toISOString()} title={datedClock.format(at)}>
    {(full ? datedClock : clock).format(at)}
  </time>
}

export function ReportDay({ at, previous }: { at?: number; previous?: number }) {
  if (at === undefined || !Number.isFinite(new Date(at).getTime())) return null
  const label = reportDate.format(at)
  if (previous !== undefined && Number.isFinite(new Date(previous).getTime()) && reportDate.format(previous) === label) return null
  return <li className="report-day" role="presentation"><time dateTime={new Date(at).toISOString()}>{label}</time></li>
}

export function ReportStep({ row }: { row: ReportEntry }) {
  return <li className={`live-work-update live-work-update--${row.state}`}>
    <div className="report-step-meta"><span className="live-work-label">{stateLabels[row.state]}</span><ReportTime at={row.at} /></div>
    <div dir="auto"><strong>{row.label}</strong>{row.detail && row.detail !== row.label && <p>{row.detail}</p>}</div>
  </li>
}

/** The chat preserves a short account. The detail sheet owns the complete, dated timeline. */
export function LiveWorkTranscript({ task, answer, onOpen }: {
  task: Task; answer?: ConversationMessage; onOpen(id: string): void
}) {
  const [character] = useCharacter()
  const report = runReport(task, answer)
  const live = task.phase === 'running' || task.phase === 'queued'
  const latest = report.latest
  const summary = task.detail.trim()
  const usefulDetail = summary && summary !== report.outcome && summary !== report.goal &&
    summary !== latest?.label && summary !== latest?.detail && summary !== answer?.text.trim()
  const showGoal = !!task.liveReport?.goal && report.goal !== report.plan[0]
  return (
    <section className={`live-work work-card--${workPresentation(task).tone}`} id={`work-${task.id}`} tabIndex={-1} aria-label="집순이 작업 보고">
      <div className="live-work-face"><Character choice={character} situation={situationForPhase(task.phase)} size={26} decorative /></div>
      <div className="live-work-body">
        <header className="live-work-summary">
          <span className="report-state">{report.outcome}</span><ReportTime at={task.finishedAt ?? task.startedAt} />
          <button type="button" className="live-work-details" aria-haspopup="dialog" onClick={() => onOpen(task.id)}>상세 기록<Icon name="chevronRight" /></button>
        </header>
        {showGoal && <div className="report-preview"><span className="live-work-label">목표</span><p dir="auto">{report.goal}</p></div>}
        {live && report.plan.length > 0 && <div className="live-work-plan report-preview">
          <span className="live-work-label">계획</span><p dir="auto">{report.plan[0]}</p>
        </div>}
        {usefulDetail && (!live || !latest) && <p className="report-detail" dir="auto">{summary}</p>}
        {latest && <ol className="live-work-updates" aria-label="최근 작업"><ReportStep row={latest} /></ol>}
        {task.progress && <MeasuredProgress progress={task.progress} />}
      </div>
    </section>
  )
}
