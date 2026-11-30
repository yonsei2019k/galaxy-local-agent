import type { Task } from '../bridge'
import { Character } from '../character/Character'
import { useCharacter } from '../character/useCharacter'
import { situationForPhase } from '../character/useCharacterMood'
import { workPresentation } from './workPresentation'
import { MeasuredProgress } from './WorkCard'

const stateLabels = {
  running: '확인 중',
  verified: '확인함',
  prepared: '준비했어요',
  failed: '막힌 지점',
  unverified: '확인 필요',
}

export function LiveWorkTranscript({ task, onOpen }: { task: Task; onOpen(id: string): void }) {
  const [character] = useCharacter()
  const report = task.liveReport
  if (!report) return null
  const running = task.phase === 'running'
  const current = running && report.updates.at(-1)?.state === 'running'
  return (
    <section className="live-work" id={`work-${task.id}`} tabIndex={-1} aria-label="집순이 작업 보고">
      <div className="live-work-face"><Character choice={character} situation={situationForPhase(task.phase)} size={30} decorative /></div>
      <div className="live-work-body">
        <div className="live-work-summary">
          <strong>{workPresentation(task).title}</strong>
          {!current && task.detail && <p dir="auto">{task.detail}</p>}
          {task.progress && <MeasuredProgress progress={task.progress} />}
        </div>
        {report.plan.length > 0 && <details className="live-work-plan" open={running}>
          <summary className="live-work-label">{running ? '이렇게 할게요' : '작업 계획'}</summary>
          {report.plan.map((line, index) => <p key={index} dir="auto">{line}</p>)}
        </details>}
        {report.updates.length > 0 && <ol className="live-work-updates" aria-label="작업 중간 보고">
          {report.updates.map(row => {
            const state = !running && row.state === 'running' ? 'unverified' : row.state
            return <li key={row.id} className={`live-work-update live-work-update--${state}`}>
              <span className="live-work-label">{stateLabels[state]}</span>
              <div dir="auto"><strong>{row.label}</strong>{row.detail && <p>{row.detail}</p>}</div>
            </li>
          })}
        </ol>}
        <button type="button" className="live-work-details" onClick={() => onOpen(task.id)}>상세 기록</button>
      </div>
    </section>
  )
}
