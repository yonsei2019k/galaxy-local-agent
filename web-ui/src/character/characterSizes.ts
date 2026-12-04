import { useSyncExternalStore } from 'react'

// Shared 집순이 sizes (design 2.0 plan, section 2). Later phases read these instead of local numbers.
export const CHARACTER_SIZE = {
  /** Header button figure. */
  header: 44,
  /** The empty conversation hero. */
  emptyState: 168,
  /** The empty conversation hero on screens COMPACT_HEIGHT_MAX tall or shorter. */
  emptyStateCompact: 132,
  /** The face on work, run status and receipt cards. */
  workCard: 44,
  /** The 나의 집순이 card in the drawer. */
  drawerCard: 40,
  /** The face at the top of the character menu sheet. */
  characterMenu: 88,
  /** The 나의 집순이 screen. */
  myCharacter: 200,
} as const

/** Screens this tall or shorter use the compact empty-state size. */
export const COMPACT_HEIGHT_MAX = 700

const compactQuery = `(max-height: ${COMPACT_HEIGHT_MAX}px)`
const isCompact = () => typeof matchMedia === 'function' && !!matchMedia(compactQuery)?.matches
function subscribeCompact(listener: () => void) {
  if (typeof matchMedia !== 'function') return () => {}
  const query = matchMedia(compactQuery)
  query?.addEventListener?.('change', listener)
  return () => query?.removeEventListener?.('change', listener)
}

/** The empty-state figure size for the current viewport height. */
export function useEmptyStateCharacterSize(): number {
  const compact = useSyncExternalStore(subscribeCompact, isCompact, () => false)
  return compact ? CHARACTER_SIZE.emptyStateCompact : CHARACTER_SIZE.emptyState
}
