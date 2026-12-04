import type { ReactNode } from 'react'
import { Icon } from '../Icon'
import { Clay, type ClayName } from '../icons/Clay'
import { StatusChip, type StatusTone } from './StatusChip'
import './ui.css'

/** The one thing on the right of a row: a status chip, a short value or a chevron. */
export type ListRowTrailing =
  | { chip: { label: string; tone?: StatusTone } }
  | { value: string }
  | 'chevron'
  /** Nothing on the right (drawer rows). */
  | 'none'

/**
 * A group of rows on the light grey group colour (radius 20), 4 between rows and no dividers.
 * Separate groups by 24 (wrap them in `.zu-groups`). Same as ZipListGroup in Compose.
 */
export function ListGroup({ label, children }: { label?: string; children: ReactNode }) {
  return <section className="zu-group" aria-label={label}>
    {label && <h2 className="zu-group-label">{label}</h2>}
    <ul className="zu-group-rows">{children}</ul>
  </section>
}

/**
 * 3. Grouped list row: clay icon 28 at the leading edge, title, secondary text and at most one trailing item.
 * With `onClick` the whole row is one button and shows a chevron unless `trailing` says otherwise.
 * Same as ZipListRow in Compose.
 */
export function ListRow({ clay, title, secondary, trailing, onClick, disabled }: {
  clay?: ClayName
  title: string
  secondary?: string
  trailing?: ListRowTrailing
  onClick?(): void
  disabled?: boolean
}) {
  const end = trailing ?? (onClick ? 'chevron' : undefined)
  const body = <>
    {clay && <Clay name={clay} />}
    <span className="zu-row-text">
      <span className="zu-row-title">{title}</span>
      {secondary && <span className="zu-row-secondary">{secondary}</span>}
    </span>
    {end === 'chevron' && <span className="zu-row-chevron" aria-hidden="true"><Icon name="chevronRight" /></span>}
    {end && end !== 'chevron' && end !== 'none' && 'chip' in end && <StatusChip label={end.chip.label} tone={end.chip.tone} />}
    {end && end !== 'chevron' && end !== 'none' && 'value' in end && <span className="zu-row-value">{end.value}</span>}
  </>
  return <li>
    {onClick
      ? <button type="button" className="zu-row" disabled={disabled} onClick={onClick}>{body}</button>
      : <div className="zu-row" aria-disabled={disabled || undefined}>{body}</div>}
  </li>
}
