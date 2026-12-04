import type { ReactNode } from 'react'
import { Icon, type IconName } from '../Icon'
import './ui.css'

/** One round light grey button with a black line icon: 40 drawn inside a 48 touch target. */
export function IconButton({ icon, label, onClick, disabled }: {
  icon: IconName
  /** Spoken name of the button. */
  label: string
  onClick(): void
  disabled?: boolean
}) {
  return <button type="button" className="zu-iconbutton" aria-label={label} disabled={disabled} onClick={onClick}>
    <span><Icon name={icon} /></span>
  </button>
}

export type TopBarLeading = 'menu' | 'back'

/**
 * 1. Top bar: left menu or back button, a centre slot and at most one right action, 56 high.
 * Same as ZipTopBar in Compose. Put TopBarTitle (or the character) in `center`.
 */
export function TopBar({ leading, leadingLabel, onLeading, center, action }: {
  leading: TopBarLeading
  leadingLabel: string
  onLeading(): void
  center?: ReactNode
  /** One IconButton or one small Pill. */
  action?: ReactNode
}) {
  return <header className="zu-topbar">
    <IconButton icon={leading === 'menu' ? 'menu' : 'back'} label={leadingLabel} onClick={onLeading} />
    <div className="zu-topbar-center">{center}</div>
    <div className="zu-topbar-end">{action}</div>
  </header>
}

/** Title text for the centre of the top bar: 17/700, one line. */
export function TopBarTitle({ children }: { children: ReactNode }) {
  return <h1 className="zu-topbar-title">{children}</h1>
}
