import type { ConversationMessage, Task } from '../bridge'
import { CHARACTER_SIZE } from '../character/characterSizes'
import { withStickers } from '../icons/Sticker'
import { Character } from '../character/Character'
import { characterName } from '../character/characterData'
import { useCharacter } from '../character/useCharacter'
import { situationForPhase } from '../character/useCharacterMood'
import { workPresentation } from './workPresentation'
import { runReport, type ReportEntry } from './runReport'
import { sameWorkCopy, workHeading, workPlanCopy } from './workCopy'
import { MeasuredProgress } from './WorkCard'

const stateLabels = {
  running: '확인 중', verified: '', prepared: '준비됨', failed: '막혔어요', unverified: '확인 필요',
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
    {(stateLabels[row.state] || row.at !== undefined) &&
      <div className="report-step-meta">{stateLabels[row.state] && <span className="live-work-label">{stateLabels[row.state]}</span>}<ReportTime at={row.at} /></div>}
    <div dir="auto"><strong>{row.state === 'verified' && row.detail ? row.detail : row.label}</strong>
      {row.state !== 'verified' && row.detail && <p>{row.detail}</p>}</div>
  </li>
}

/**
 * The chat keeps a short account as the concept work card: a light grey rounded card with the 44 character face,
 * the work's title in bold, one grey line (state, time, the latest step or the plan), a progress bar while it runs
 * and a small "자세히" text button. The detail sheet owns the complete, dated timeline.
 */
export function LiveWorkTranscript({ task, answer, request = '', onOpen }: {
  task: Task; answer?: ConversationMessage; request?: string; onOpen(id: string): void
}) {
  const [character] = useCharacter()
  const report = runReport(task, answer)
  const live = task.phase === 'running' || task.phase === 'queued'
  const latest = report.latest
  const heading = workHeading(task, request)
  const opening = live ? workPlanCopy(task.liveReport?.goal ?? '', report.plan, request, heading)
    .filter(line => ![latest?.label, latest?.detail].some(update => update && sameWorkCopy(line, update)))
    .slice(0, latest ? 1 : 2) : []
  const summary = report.detail
  const usefulDetail = summary && ![request, heading, report.goal, ...opening, latest?.label, latest?.detail, answer?.text]
    .some(line => line && sameWorkCopy(line, summary))
  return (
    <section className={`live-work work-card--${workPresentation(task).tone}`} id={`work-${task.id}`} tabIndex={-1} aria-label={`${characterName(character)} 작업 보고`}>
      <div className="live-work-face"><Character choice={character} situation={situationForPhase(task.phase)} size={CHARACTER_SIZE.workCard} decorative /></div>
      <div className="live-work-body">
        <strong className="live-work-title" dir="auto">{withStickers(heading)}</strong>
        {opening.length > 0 && <div className="live-work-plan report-preview">
          {opening.map(line => <p key={line} dir="auto">{line}</p>)}
        </div>}
        <div className="live-work-summary">
          <span className="report-state">{report.outcome}</span><ReportTime at={task.finishedAt ?? task.startedAt} />
        </div>
        {usefulDetail && (!live || !latest) && <p className="report-detail" dir="auto">{summary}</p>}
        {latest && <ol className="live-work-updates" aria-label="최근 작업"><ReportStep row={latest} /></ol>}
        {task.progress ? <MeasuredProgress progress={task.progress} />
          : task.phase === 'running' && <span className="work-progress" role="progressbar" aria-label="작업 진행 중"><span /></span>}
        <button type="button" className="live-work-details" aria-haspopup="dialog" onClick={() => onOpen(task.id)}>자세히</button>
      </div>
    </section>
  )
}
