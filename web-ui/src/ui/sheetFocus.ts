/**
 * Opens a bottom-sheet <dialog> without putting a focus ring on its first control. showModal() focuses the first
 * focusable element (the drag handle, a name field that would pop the keyboard, ...); every sheet instead starts on
 * its title or on an empty `.zu-sheet-start` marker. Keyboard users then Tab into the rows as usual.
 */
export function showSheet(element: HTMLDialogElement) {
  if (element.open) return
  if (typeof element.showModal === 'function') element.showModal()
  else element.setAttribute('open', '')
  element.querySelector<HTMLElement>('.zu-sheet-title, .zu-sheet-start')?.focus({ preventScroll: true })
}

export function hideSheet(element: HTMLDialogElement) {
  if (!element.open) return
  if (typeof element.close === 'function') element.close()
  else element.removeAttribute('open')
}
