import { useId, useLayoutEffect, useRef, type ReactNode } from 'react'
import './ui.css'

/**
 * 6. Bottom sheet: white, top radius 20, a drag handle, an optional title and list rows (pass ListRow children;
 * they are wrapped in one list). The handle is also the close button, so the sheet closes by touch, Escape and a
 * tap outside. Same as ZipSheet in Compose.
 */
export function Sheet({ open, title, onClose, closeLabel = '닫기', label, header, children, footer }: {
  open: boolean
  title?: string
  onClose(): void
  /** Spoken name of the handle. */
  closeLabel?: string
  /** Spoken name of the sheet when there is no title. */
  label?: string
  /** Optional content between the title and the rows (a face and a name, for example). */
  header?: ReactNode
  children: ReactNode
  /** Optional pills under the rows. */
  footer?: ReactNode
}) {
  const dialog = useRef<HTMLDialogElement>(null)
  const titleId = useId()
  useLayoutEffect(() => {
    const element = dialog.current
    if (!element) return
    if (open && !element.open) {
      if (typeof element.showModal === 'function') element.showModal()
      else element.setAttribute('open', '')
    }
    if (!open && element.open) {
      if (typeof element.close === 'function') element.close()
      else element.removeAttribute('open')
    }
  }, [open])
  return <dialog ref={dialog} className="zu-sheet" aria-label={title ? undefined : label} aria-labelledby={title ? titleId : undefined}
    onClose={onClose} onClick={event => { if (event.target === event.currentTarget) onClose() }}>
    {open && <div className="zu-sheet-body">
      <button type="button" className="zu-sheet-handle" aria-label={closeLabel} onClick={onClose} />
      {title && <h2 className="zu-sheet-title" id={titleId}>{title}</h2>}
      {header}
      <ul className="zu-group-rows">{children}</ul>
      {footer}
    </div>}
  </dialog>
}
