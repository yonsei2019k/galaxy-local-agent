import { useEffect, useRef, useState } from 'react'
import './work.css'
import { withStickers } from '../icons/Sticker'
import type { RunProgress, Task } from '../bridge'
import { Character } from '../character/Character'
import { CHARACTER_SIZE } from '../character/characterSizes'
import { useCharacter } from '../character/useCharacter'
import { situationForPhase } from '../character/useCharacterMood'
import { detailLine, workPresentation } from './workPresentation'
import { useWorkDuration } from './workHistory'
import { publicWorkDetail, sameWorkCopy, workHeading } from './workCopy'

export function MeasuredProgress({ progress }: { progress: RunProgress }) {
  const lecture = progress.unit === 'lecture'
  const unit = lecture ? '강' : '개'
  const label = lecture ? '기록한 강의' : '완료 조건'
  const value = `${progress.total}${unit} 중 ${progress.done}${unit}`
  return <>
    <span className="work-progress-label">{value} · {label}</span>
    <span className="work-progress work-progress--known" role="progressbar" aria-label={label}
      aria-valuenow={progress.done} aria-valuemin={0} aria-valuemax={progress.total} aria-valuetext={value}>
      <span style={{ transform: `scaleX(${progress.done / progress.total})` }} />
    </span>
  </>
}

/**
 * One run as a grey rounded card (concept match 2026-11-28): the owner's 집순이 face shows the run's own phase,
 * a bold title, one grey line, and an ink bar while it runs. Everything comes from the structured task record;
 * nothing is read out of model text. The run reports no amount done, so the bar is indeterminate.
 */
export function WorkCard({ task, request = '', onOpen }: { task: Task; request?: string; onOpen(taskId: string): void }) {
  const [character] = useCharacter()
  const presentation = workPresentation(task)
  const detail = publicWorkDetail(task.detail ?? '')
  const heading = workHeading(task, request)
  const line = [request, heading, presentation.title].some(value => sameWorkCopy(detail, value)) ? '' : detailLine(detail)
  const elapsed = useWorkDuration(task)
  const progress = task.progress
  const previous = useRef(task.phase)
  const [justFinished, setJustFinished] = useState(false)
  useEffect(() => {
    setJustFinished(previous.current !== 'completed' && task.phase === 'completed')
    previous.current = task.phase
  }, [task.phase])
  return (
    <button type="button" id={`work-${task.id}`} className={`work-card work-card--${presentation.tone}`}
      onClick={() => onOpen(task.id)}>
      <span className={`work-icon${justFinished ? ' work-icon--just-finished' : ''}`}>
        <Character choice={character} situation={situationForPhase(task.phase)} size={CHARACTER_SIZE.workCard} decorative />
      </span>
      <span className="work-text">
        <span className="work-title" dir="auto">{withStickers(heading)}</span>
        <span className="work-meta">
          <span className="work-state">{presentation.title}</span>
          {elapsed && <span className="work-duration"> · {elapsed}</span>}
          {line && <span className="work-detail" dir="auto"> · {withStickers(line)}</span>}
        </span>
        {progress ? <MeasuredProgress progress={progress} />
          : task.phase === 'running' && <span className="work-progress" role="progressbar" aria-label="작업 진행 중"><span /></span>}
      </span>
    </button>
  )
}
