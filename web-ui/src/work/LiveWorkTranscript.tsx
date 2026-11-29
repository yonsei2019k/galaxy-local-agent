import type { Task } from '../bridge'
import { Character } from '../character/Character'
import { useCharacter } from '../character/useCharacter'
import { isLiveTaskPhase } from '../composer'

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
  const active = isLiveTaskPhase(task.phase)
  const waiting = task.phase === 'approval' || task.phase === 'waiting_resource'
  const current = active && report.updates.some(row => row.state === 'running')
  return (
    <section className="live-work" id={`work-${task.id}`} tabIndex={-1} aria-label="집순이 작업 보고">
      <div className="live-work-face"><Character choice={character} situation={active ? 'working' : 'idle'} size={30} decorative /></div>
      <div className="live-work-body">
        {report.plan.length > 0 && <div className="live-work-plan">
          <span className="live-work-label">이렇게 할게요</span>
          {report.plan.map((line, index) => <p key={index} dir="auto">{line}</p>)}
        </div>}
        {report.updates.length > 0 && <ol className="live-work-updates" aria-label="작업 중간 보고">
          {report.updates.map(row => <li key={row.id} className={`live-work-update live-work-update--${row.state}`}>
            <span className="live-work-label">{stateLabels[row.state]}</span>
            <div dir="auto"><strong>{row.label}</strong>{row.detail && <p>{row.detail}</p>}</div>
          </li>)}
        </ol>}
        {(waiting || active && !current || task.phase === 'waiting_goal') && task.detail &&
          <p className="live-work-current" role="status">{task.detail}</p>}
        <button type="button" className="live-work-details" onClick={() => onOpen(task.id)}>상세 기록</button>
      </div>
    </section>
  )
}
