import type { ReactNode } from 'react'
import { Icon, type IconName } from '../Icon'
import './ui.css'

export type PillKind = 'primary' | 'secondary'
export type PillSize = 'regular' | 'small'

/**
 * 5. Pill button: primary is black, secondary is light grey. Regular is 48 high; small is drawn 36 inside a
 * 48 touch target. An optional black line icon goes before the label. Same as ZipPill in Compose.
 */
export function Pill({ children, onClick, kind = 'primary', size = 'regular', icon, disabled, fullWidth, type = 'button', label }: {
  children: ReactNode
  onClick?(): void
  kind?: PillKind
  size?: PillSize
  icon?: IconName
  disabled?: boolean
  fullWidth?: boolean
  type?: 'button' | 'submit'
  /** Spoken name when the visible words are not enough. */
  label?: string
}) {
  const classes = ['zu-pill', `zu-pill--${kind}`, size === 'small' && 'zu-pill--small', fullWidth && 'zu-pill--full']
    .filter(Boolean).join(' ')
  return <button type={type} className={classes} disabled={disabled} aria-label={label} onClick={onClick}>
    {icon && <Icon name={icon} />}
    <span>{children}</span>
  </button>
}
