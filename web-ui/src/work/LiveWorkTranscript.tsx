import type { Task } from '../bridge'
import { Character } from '../character/Character'
import { useCharacter } from '../character/useCharacter'
import { situationForPhase } from '../character/useCharacterMood'
import { workPresentation } from './workPresentation'
import { MeasuredProgress } from './WorkCard'
import { planLines, sameWorkCopy, workCopy, workUpdates } from './workCopy'

const stateLabels = {
  running: '확인 중',
  verified: '',
  prepared: '준비됨',
  failed: '막혔어요',
  unverified: '확인 필요',
}

export function LiveWorkTranscript({ task, onOpen }: { task: Task; onOpen(id: string): void }) {
  const [character] = useCharacter()
  const report = task.liveReport
  if (!report) return null
  const plan = planLines(report.plan)
  const updates = workUpdates(report.updates)
  const title = workPresentation(task).title
  const detail = workCopy(task.detail ?? '')
  const running = task.phase === 'running'
  const current = running && updates.at(-1)?.state === 'running'
  return (
    <section className="live-work" id={`work-${task.id}`} tabIndex={-1} aria-label="집순이 작업 보고">
      <div className="live-work-face"><Character choice={character} situation={situationForPhase(task.phase)} size={30} decorative /></div>
      <div className="live-work-body">
        <div className="live-work-summary">
          <strong>{title}</strong>
          {!current && detail && !sameWorkCopy(title, detail) && <p dir="auto">{detail}</p>}
          {task.progress && <MeasuredProgress progress={task.progress} />}
        </div>
        {plan.length > 0 && <details className="live-work-plan" open={running && updates.length === 0}>
          <summary className="live-work-label">{running ? '이렇게 할게요' : '작업 계획'}</summary>
          {plan.map(line => <p key={line} dir="auto">{line}</p>)}
        </details>}
        {updates.length > 0 && <ol className="live-work-updates" aria-label="작업 중간 보고">
          {updates.map(row => {
            const state = !running && row.state === 'running' ? 'unverified' : row.state
            return <li key={row.id} className={`live-work-update live-work-update--${state}`}>
              {stateLabels[state] && <span className="live-work-label">{stateLabels[state]}</span>}
              <div dir="auto"><strong>{state === 'verified' && row.detail ? row.detail : row.label}</strong>
                {state !== 'verified' && row.detail && <p>{row.detail}</p>}</div>
            </li>
          })}
        </ol>}
        <button type="button" className="live-work-details" onClick={() => onOpen(task.id)}>상세 기록</button>
      </div>
    </section>
  )
}
