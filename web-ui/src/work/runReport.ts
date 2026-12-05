import type { ConversationMessage, Evidence, LiveWorkReport, Task } from '../bridge'
import { workPresentation } from './workPresentation'
import { planLines, publicWorkDetail, sameWorkCopy, workUpdate, workUpdates } from './workCopy'

export type ReportEntry = LiveWorkReport['updates'][number]

/** The chat preview and its expandable history share the same host facts. No inference from answer prose. */
export function runReport(task: Task, answer?: ConversationMessage) {
  const live = task.liveReport
  const plan = planLines(live?.plan ?? [])
  const publicEvidence = new Map<string, Evidence>()
  for (const event of task.evidence ?? []) publicEvidence.set(event.id, event)
  const milestones = new Map<string, ReportEntry>()
  const additionalEvidence: Evidence[] = []
  const preview = new Map((live?.updates ?? []).map(event => [event.id, event]))
  // A compact snapshot can retain an early failure outside the current detail page.
  // Keep its position relative to the next shared event, even if their clocks coincide.
  const before = new Map<string, ReportEntry[]>()
  let unplaced: ReportEntry[] = []
  for (const row of preview.values()) {
    if (publicEvidence.has(row.id)) {
      before.set(row.id, unplaced)
      unplaced = []
    } else unplaced.push(row)
  }

  for (const event of publicEvidence.values()) {
    for (const earlier of before.get(event.id) ?? []) milestones.set(earlier.id, earlier)
    const row = preview.get(event.id)
    if (row) {
      milestones.set(event.id, { ...row, at: row.at ?? event.at })
    } else if (event.state && (event.kind === 'action' || event.kind === 'result' || event.kind === 'file')) {
      milestones.set(event.id, { ...event, state: event.state })
    } else if (event.kind !== 'plan' || !plan.includes(event.detail.trim())) {
      const copy = workUpdate(event.label, event.detail, event.state)
      if (copy && !additionalEvidence.some(row => sameWorkCopy(row.label, copy.label) && sameWorkCopy(row.detail, copy.detail))) {
        additionalEvidence.push({ ...event, ...copy })
      }
    }
  }
  for (const row of unplaced) milestones.set(row.id, row)

  const active = task.phase === 'running'
  const updates = workUpdates([...milestones.values()].map(row => ({
    ...row, state: row.state === 'running' && !active ? 'unverified' : row.state,
  })))

  const bound = answer?.role === 'assistant' && answer.id === task.assistantMessageId ? answer : undefined
  const receipt = bound?.receipt
  const verifiedReceipt = receipt?.complete && receipt.items.length > 0 && receipt.items.every(item => item.verified && item.status === 'verified')
  const confirmed = task.phase === 'completed' && (!bound?.runStatus || bound.runStatus.phase === 'completed') &&
    (task.goalVerified || verifiedReceipt)
  const outcome = confirmed ? '작업 완료' : workPresentation(task).title
  const detail = publicWorkDetail(task.detail)
  const hasWork = !!(live?.goal?.trim() || plan.length || updates.length || receipt || task.progress || task.goalVerified ||
    bound?.resultCards?.some(card => card.rows.length > 0) || task.historyHasEarlier ||
    additionalEvidence.some(item => item.kind !== undefined))
  // The compact host stream stays in trace order even while a different page of details is loaded.
  const latest = updates.at(-1)
  return { goal: live?.goal?.trim() || (hasWork ? task.label.trim() : ''), plan, updates, latest,
    additionalEvidence, outcome, detail: sameWorkCopy(detail, outcome) ? '' : detail, hasWork }
}
