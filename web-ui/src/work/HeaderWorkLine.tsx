import './work.css'
import type { Snapshot } from '../bridge'
import { Clay } from '../icons/Clay'
import { withStickers, withoutEmoji } from '../icons/Sticker'
import { workPresentation } from './workPresentation'
import { useWorkDuration, workHistory } from './workHistory'
import { workHeading } from './workCopy'

/** The one-line summary of the current work: "label · state · 외 N개". */
function currentWorkText(snapshot: Snapshot | null) {
  const { active, recent } = workHistory(snapshot)
  const current = active[0]
  const request = current?.messageId ? snapshot?.messages.find(item => item.role === 'user' && item.id === current.messageId)?.text : undefined
  const detail = current && [workHeading(current, request), workPresentation(current).title,
    active.length > 1 ? `외 ${active.length - 1}개` : null].filter(Boolean).join(' · ')
  return { active, recent, current, detail }
}

/** The header's work entry in the staff rooms: one text line under the room name. */
export function HeaderWorkLine({ snapshot, onOpen }: { snapshot: Snapshot | null; onOpen(): void }) {
  const { current, recent, detail } = currentWorkText(snapshot)
  const elapsed = useWorkDuration(current)
  const input = snapshot?.ready && snapshot.websiteCard?.inputHeight ? snapshot.websiteCard : null
  if (input) return <button type="button" className="header-work"
    onClick={() => document.querySelector('[data-native-website-slot]')?.scrollIntoView?.({ block: 'nearest' })}>
    <span>{withStickers(input.title)}</span>
  </button>
  if (!current && !recent.length) return null
  return <button type="button" className="header-work" aria-label="작업 목록 열기"
    title={withoutEmoji([detail || '최근 작업', elapsed].filter(Boolean).join(' · '))}
    onClick={onOpen}>
    <span className="header-work-text">{withStickers(detail || '최근 작업')}</span>
    {elapsed && <span className="header-work-time"> · {elapsed}</span>}
  </button>
}

/**
 * Design 2.0 (single conversation): a slim row under the header while work is live, replacing the old clock button.
 * The running clay icon, the work title and elapsed time, and a small bar (measured when the run reports progress).
 * Tapping it opens the work list; a website login card scrolls to its slot instead.
 */
export function HeaderProgress({ snapshot, onOpen }: { snapshot: Snapshot | null; onOpen(): void }) {
  const { current, detail } = currentWorkText(snapshot)
  const elapsed = useWorkDuration(current)
  const input = snapshot?.ready && snapshot.websiteCard?.inputHeight ? snapshot.websiteCard : null
  if (!input && !current) return null
  const progress = !input ? current?.progress : undefined
  const measured = progress && progress.total > 0 ? Math.min(1, Math.max(0, progress.done / progress.total)) : null
  const text = input ? input.title : detail || '작업'
  return <div className="header-progress" data-testid="header-progress">
    <button type="button" className="header-work header-progress-row" aria-label={input ? undefined : '작업 목록 열기'}
      title={withoutEmoji([text, elapsed].filter(Boolean).join(' · '))}
      onClick={input ? () => document.querySelector('[data-native-website-slot]')?.scrollIntoView?.({ block: 'nearest' }) : onOpen}>
      <Clay name="running" />
      <span className="header-work-text">{withStickers(text)}</span>
      {elapsed && <span className="header-work-time"> · {elapsed}</span>}
    </button>
    {!input && (measured !== null
      ? <span className="header-progress-bar header-progress-bar--known" role="progressbar" aria-label="작업 진행"
          aria-valuemin={0} aria-valuemax={progress!.total} aria-valuenow={progress!.done}>
          <span style={{ transform: `scaleX(${measured})` }} />
        </span>
      : current?.phase === 'running' && <span className="header-progress-bar" role="progressbar" aria-label="작업 진행 중"><span /></span>)}
  </div>
}

/** Whether there is any work to list (live or recent): the character menu shows its work row only then. */
export function hasWork(snapshot: Snapshot | null) {
  const { active, recent } = workHistory(snapshot)
  return active.length > 0 || recent.length > 0
}

/** Short secondary text for the character menu's work row. */
export function workSummary(snapshot: Snapshot | null) {
  const { detail } = currentWorkText(snapshot)
  return detail || '최근 작업'
}
