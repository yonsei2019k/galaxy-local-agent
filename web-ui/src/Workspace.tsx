import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { Icon } from './Icon'
import type { IconName } from './Icon'
import { Clay, type ClayName } from './icons/Clay'
import { Character } from './character/Character'
import { CHARACTER_SIZE } from './character/characterSizes'
import { CharacterPicker } from './character/CharacterPicker'
import { useCharacter } from './character/useCharacter'
import { situationForMood, useCharacterMood } from './character/useCharacterMood'
import type { Panel, Snapshot } from './bridge'
import { runControls } from './composer'
import { ComposerSheet } from './ComposerSheet'
import { HeaderProgress, HeaderWorkLine, hasWork, workSummary } from './work/HeaderWorkLine'
import { ListRow, Pill, Sheet } from './ui'
import { characterName } from './character/characterData'
import { StickerText, withoutEmoji } from './icons/Sticker'
import { QuickJobs } from './QuickJobs'

// Each destination has its own clay icon and color (S8, owner direction 2026-11-28); the label carries the meaning.
const shortcuts: { panel: Panel; label: string; clay: ClayName }[] = [
  { panel: 'capabilities', label: '할 수 있는 일', clay: 'sparkle' },
  { panel: 'services', label: '앱과 서비스 연결', clay: 'contacts' },
  { panel: 'images', label: '이미지 만들기', clay: 'image' },
  { panel: 'settings', label: '설정', clay: 'settings' },
]

/**
 * Design 2.0 drawer (single conversation, plan section 1): search, 새 대화, recent conversations, then one group of
 * destinations and the 나의 집순이 card at the bottom. The bottom tabs are gone; 연락처 moved under 앱과 서비스 연결 >
 * 내 휴대폰, 이 대화 moved to each recent row's ⋯ and the character menu, 기본 채팅 to 새 대화 and the recent list.
 */
export const drawerDestinations: { panel: Panel; label: string; clay: ClayName }[] = [
  { panel: 'capabilities', label: '할 수 있는 일', clay: 'sparkle' },
  { panel: 'history', label: '보관함', clay: 'archive' },
  { panel: 'services', label: '앱과 서비스 연결', clay: 'connections' },
  { panel: 'appSettings', label: '설정', clay: 'settings' },
]

export function Sidebar({ snapshot, enabled, collaborationOpen, onSelect, onOpenOffice, onNavigate, onClose, onChooseJob, jobsDisabled, onManage, onNewChat }: {
  snapshot: Snapshot | null
  enabled: boolean
  collaborationOpen: boolean
  onSelect(id: string): void
  onOpenOffice(): void
  onNavigate(panel: Panel): void
  onClose?(): void
  onChooseJob?(text: string): void
  jobsDisabled?: boolean
  /** Opens the conversation actions (rename, delete, export...) for the thread with this id. */
  onManage?(id: string): void
  onNewChat?(): void
}) {
  const [character] = useCharacter()
  const staff = snapshot?.staffRooms
  const threads = staff ?? snapshot?.threads ?? []
  const single = snapshot?.singleConversation === true
  // One conversation app: the recent list holds the open conversation only (no room switcher).
  if (single) return <Drawer snapshot={snapshot} enabled={enabled} threads={(snapshot?.threads ?? []).filter(thread => thread.selected)} onSelect={onSelect} onNavigate={onNavigate}
    onClose={onClose} onChooseJob={onChooseJob} jobsDisabled={jobsDisabled} onManage={onManage} onNewChat={onNewChat} />
  return (
    <div className="sidebar-content">
      <div className="sidebar-brand">
        <span className="wordmark"><Character choice={character} size={32} decorative /> ZipHap<span className="wordmark-sub">.Agent</span></span>
        {onClose && <button type="button" className="icon-button" aria-label="사이드바 닫기" onClick={onClose}><Icon name="close" /></button>}
      </div>
      <nav className="shared-rooms" aria-label="메인 채팅">
        <button type="button" className="sidebar-row" disabled={!enabled}
          aria-current={snapshot?.officeSelected && !collaborationOpen ? 'page' : undefined} onClick={onOpenOffice}>
          <Clay name="contacts" /><span>사무실</span><Icon name="chevronRight" className="row-chevron" />
        </button>
      </nav>
      <nav className={`thread-nav${staff ? ' staff-rooms' : ''}`} aria-label={staff ? '직원 채팅방' : '대화 목록'}>
        <h2>{staff ? '직원' : '대화 목록'}</h2>
        {threads.length > 0 ? <ul>{threads.map(thread => (
          <li key={thread.id}>
            <button type="button" className="sidebar-row" aria-current={thread.selected && !collaborationOpen ? 'page' : undefined}
              disabled={!enabled} onClick={() => onSelect(thread.id)}>
              <Clay name="chat" /><span><StickerText text={thread.title || '제목 없는 대화'} /></span>
              {thread.working && <span className="room-working" role="status" aria-label="작업 중" title="작업 중" />}
              <Icon name="chevronRight" className="row-chevron" />
            </button>
          </li>
        ))}</ul> : snapshot?.ready && <p className="no-threads">대화가 없습니다.</p>}
      </nav>
      <nav className="shared-rooms" aria-label="외부 협업">
        <button type="button" className="sidebar-row" disabled={!enabled}
          aria-current={collaborationOpen ? 'page' : undefined} onClick={() => onNavigate('collab')}>
          <Clay name="contacts" /><span>협력사 핫라인</span><Icon name="chevronRight" className="row-chevron" />
        </button>
      </nav>
      <nav className="utility-nav" aria-label="앱 메뉴">
        {shortcuts.map(({ panel, label, clay }) => (
          <button key={panel} type="button" className="sidebar-row" disabled={!enabled} onClick={() => onNavigate(panel)}>
            <Clay name={clay} /><span>{label}</span><Icon name="chevronRight" className="row-chevron" />
          </button>
        ))}
      </nav>
    </div>
  )
}

function Drawer({ snapshot, enabled, threads, onSelect, onNavigate, onClose, onChooseJob, jobsDisabled, onManage, onNewChat }: {
  snapshot: Snapshot | null
  enabled: boolean
  threads: Snapshot['threads']
  onSelect(id: string): void
  onNavigate(panel: Panel): void
  onClose?(): void
  onChooseJob?(text: string): void
  jobsDisabled?: boolean
  onManage?(id: string): void
  onNewChat?(): void
}) {
  const [character] = useCharacter()
  const name = characterName(character)
  return (
    <div className="sidebar-content drawer" data-testid="drawer">
      <div className="drawer-top">
        <button type="button" className="drawer-search" aria-label="대화 검색" disabled={!enabled}
          onClick={() => onNavigate('historySearch')}><Icon name="search" /><span>대화 찾기</span></button>
        {onClose && <button type="button" className="icon-button" aria-label="사이드바 닫기" onClick={onClose}><Icon name="close" /></button>}
      </div>
      <nav className="drawer-nav" aria-label="앱 메뉴">
        <ul className="zu-group-rows drawer-rows">
          <ListRow clay="newChat" title="새 대화" trailing="none" disabled={!enabled || !onNewChat} onClick={() => onNewChat?.()} />
        </ul>
        <section className="drawer-recent" aria-label="최근 대화">
          <h2>최근</h2>
          {threads.length > 0 ? <ul className="zu-group-rows drawer-rows">{threads.map(thread => {
            const title = thread.title || '제목 없는 대화'
            return <li key={thread.id} className="drawer-thread">
              <button type="button" className="zu-row" aria-current={thread.selected ? 'page' : undefined} disabled={!enabled}
                onClick={() => onSelect(thread.id)}>
                <Clay name="conversation" />
                <span className="zu-row-text"><span className="zu-row-title"><StickerText text={title} /></span></span>
                {thread.working && <span className="room-working" role="status" aria-label="작업 중" title="작업 중" />}
              </button>
              {onManage && <button type="button" className="zu-iconbutton drawer-thread-more" aria-label={`${withoutEmoji(title)} 대화 메뉴`}
                aria-haspopup="dialog" disabled={!enabled} onClick={() => onManage(thread.id)}><span><Icon name="more" /></span></button>}
            </li>
          })}</ul> : snapshot?.ready && <p className="no-threads">대화가 없습니다.</p>}
        </section>
        <ul className="zu-group-rows drawer-rows drawer-destinations">
          {drawerDestinations.map(({ panel, label, clay }) =>
            <ListRow key={panel} clay={clay} title={label} trailing="none" disabled={!enabled} onClick={() => onNavigate(panel)} />)}
        </ul>
      </nav>
      {onChooseJob && <QuickJobs disabled={jobsDisabled === true} onChoose={onChooseJob} />}
      <button type="button" className="drawer-me-card" data-testid="drawer-me-card" aria-label={`나의 ${name}`} disabled={!enabled}
        onClick={() => onNavigate('settings')}>
        <Character choice={character} size={CHARACTER_SIZE.drawerCard} decorative />
        <span className="zu-row-text">
          <span className="zu-row-title">{name}</span>
          <span className="zu-row-secondary">모습 · 한 일 · 사용량</span>
        </span>
      </button>
    </div>
  )
}

export function MobileSidebar({ open, onClose, children }: { open: boolean; onClose(): void; children: ReactNode }) {
  const dialog = useRef<HTMLDialogElement>(null)
  useLayoutEffect(() => {
    const element = dialog.current
    if (!element) return
    if (open && !element.open) element.showModal()
    if (!open && element.open) element.close()
  }, [open])

  return <dialog ref={dialog} className="mobile-sidebar" aria-label="대화 및 앱 메뉴"
    onClose={onClose} onClick={event => { if (event.target === event.currentTarget) onClose() }}>
    {open && children}
  </dialog>
}

export function Header({ snapshot, enabled, onMenu, onManage, onRename, onOpenWork, onOpenTools, onNewChat, onNavigate, pickerOpen, onPickerOpen, onPickerClose, onCharacterPickerShown }: {
  snapshot: Snapshot | null
  /** The one character picker is opened from the header, the empty chat, or 나의 집순이 (native flag). */
  pickerOpen: boolean
  onPickerOpen(): void
  onPickerClose(): void
  /** Acknowledges the native openCharacterPicker flag so the host clears it. */
  onCharacterPickerShown(epoch: number): void
  enabled: boolean
  onMenu(): void
  onManage(): void
  onRename(title: string): boolean
  onOpenWork(): void
  onOpenTools(): void
  /** Character menu rows: 새 대화 and 나의 집순이. */
  onNewChat?(): void
  onNavigate?(panel: Panel): void
}) {
  const [menuOpen, setMenuOpen] = useState(false)
  const currentThread = snapshot?.threads.find(thread => thread.selected)
  const [titleDraft, setTitleDraft] = useState<string | null>(null)
  const [character, setCharacter] = useCharacter()
  const mood = useCharacterMood(snapshot)
  const single = snapshot?.singleConversation === true
  // Native 나의 집순이 > 집순이 모습 바꾸기 sets a bounded epoch; open once per epoch and tell the host to clear it.
  const pickerEpoch = snapshot?.ready && single ? snapshot.openCharacterPicker : undefined
  const handledEpoch = useRef<number | null>(null)
  useEffect(() => {
    if (pickerEpoch === undefined || handledEpoch.current === pickerEpoch) return
    handledEpoch.current = pickerEpoch
    onPickerOpen()
    onCharacterPickerShown(pickerEpoch)
  }, [pickerEpoch, onPickerOpen, onCharacterPickerShown])

  // The header face stays calm (S8, 2026-11-28): a paused or failed run shows its own face on its work card,
  // so the small 집순이 here never turns worried. Its motion (data-mood on the button) still follows the run.
  const headerSituation = situationForMood(mood) === 'blocked' ? 'idle' : situationForMood(mood)
  const name = characterName(character)
  const work = hasWork(snapshot)
  // Each row closes the menu first, then runs the same handler the old header buttons used.
  const fromMenu = (action: () => void) => () => { setMenuOpen(false); action() }

  return (<>
    <header className={single ? 'topbar topbar--center' : 'topbar'}>
      <div className="topbar-context">
        <button type="button" className="icon-button menu-button" aria-label="대화 및 앱 메뉴 열기" onClick={onMenu}><Icon name="menu" /></button>
        {single && <>
          <div className="topbar-who">
            <button type="button" className="character-button" data-mood={mood} aria-label={`${name} 메뉴 열기`} title={`${name} 메뉴`}
              aria-haspopup="dialog" onClick={() => setMenuOpen(true)}>
              <Character choice={character} situation={headerSituation} size={CHARACTER_SIZE.header} decorative />
              {mood === 'thinking' && <span className="character-thinking" aria-hidden="true"><i /><i /><i /></span>}
              {mood === 'done' && <span className="character-burst" aria-hidden="true"><i /><i /><i /><i /><i /></span>}
            </button>
            <span className="topbar-title" title={currentThread?.title ? withoutEmoji(currentThread.title) : undefined}><StickerText text={currentThread?.title || name} /></span>
          </div>
          {/* Owner decision 2026-12-05: the character opens the header menu; the right-side buttons moved here. */}
          <Sheet open={menuOpen} onClose={() => setMenuOpen(false)} label={`${name} 메뉴`}
            header={<div className="character-menu-head" data-testid="character-menu">
              <Character choice={character} size={CHARACTER_SIZE.characterMenu} name={name} />
              <span className="character-menu-name">{name}</span>
              <Pill kind="secondary" size="small" onClick={fromMenu(onPickerOpen)}>모습·이름 바꾸기</Pill>
            </div>}>
            <ListRow clay="newChat" title="새 대화" disabled={!enabled || !onNewChat} onClick={fromMenu(() => onNewChat?.())} />
            {work && <ListRow clay="running" title="진행 중인 작업" secondary={workSummary(snapshot)} onClick={fromMenu(onOpenWork)} />}
            <ListRow clay="conversation" title="이 대화" secondary="이름 바꾸기, 지우기, 내보내기" disabled={!enabled} onClick={fromMenu(onManage)} />
            <ListRow clay="me" title={`나의 ${name}`} disabled={!enabled || !onNavigate} onClick={fromMenu(() => onNavigate?.('settings'))} />
          </Sheet>
          <CharacterPicker open={pickerOpen} value={character} onChange={setCharacter} onClose={onPickerClose} />
        </>}
        {!single && <div className="topbar-heading">
          <span className="topbar-title" title={currentThread?.title ? withoutEmoji(currentThread.title) : undefined}><StickerText text={currentThread?.title || '집순이'} /></span>
          <HeaderWorkLine snapshot={snapshot} onOpen={onOpenWork} />
        </div>}
        {snapshot?.singleConversation !== true && currentThread && titleDraft === null && <button type="button" className="rename-thread" disabled={!enabled}
          onClick={() => setTitleDraft(currentThread.title)}><Icon name="edit" /><span className="rename-thread-label">이름 변경</span></button>}
        {titleDraft !== null && <form className="rename-thread-form" onSubmit={event => {
          event.preventDefault()
          const title = titleDraft.trim()
          if (enabled && title && onRename(title)) setTitleDraft(null)
        }}>
          <input aria-label="대화 이름" autoFocus value={titleDraft} maxLength={128}
            onChange={event => setTitleDraft(event.target.value)} />
          <button type="submit" disabled={!enabled || !titleDraft.trim()}>저장</button>
          <button type="button" onClick={() => setTitleDraft(null)}>취소</button>
        </form>}
      </div>
      {!single && <div className="topbar-actions">
        <button type="button" className="icon-button topbar-round" aria-label="이 대화" title="이 대화" disabled={!enabled} onClick={onManage}><Icon name="chat" /></button>
      </div>}
    </header>
    {single && <HeaderProgress snapshot={snapshot} onOpen={onOpenWork} />}
  </>)
}

const STATUS_VISIBLE_MS = 6_000

/** A host status line that appears when it changes and goes away on its own; the text present on mount is not new. */
function useBriefStatus(status: string) {
  const [shown, setShown] = useState('')
  const seen = useRef(status)
  useEffect(() => {
    if (status === seen.current) return
    seen.current = status
    setShown(status)
    if (!status) return
    const timer = window.setTimeout(() => setShown(''), STATUS_VISIBLE_MS)
    return () => window.clearTimeout(timer)
  }, [status])
  return shown
}

const MAX_REQUEST_LENGTH = 12_000
const MAX_STEER_LENGTH = 4_000

export function Composer({ snapshot, enabled, draft, pending, connectionNote, sheetOpen, onSheetChange: setSheetOpen, onDraft, onSubmit, onAttach, onSelectModel, onStop, onRemoveAttachment,
  onCancelPreparation, onOpenWaitingApproval, onVoice, onCancelVoice, onOpenTalk, onShowProgress }: {
  snapshot: Snapshot | null
  enabled: boolean
  draft: string
  pending: boolean
  /** Only a problem reaching the app; ordinary work status is shown by the header work line. */
  connectionNote: string
  sheetOpen: boolean
  onSheetChange(open: boolean): void
  onDraft(text: string): void
  onSubmit(kind: 'send' | 'steer'): void
  onAttach(): void
  onSelectModel(id: string): void
  onOpenTalk?(): void
  onVoice(): void
  onCancelVoice(): void
  onStop(): void
  onRemoveAttachment(id: string): void
  onCancelPreparation(): void
  onOpenWaitingApproval(): void
  onShowProgress?(): void
}) {
  const statusId = useId()
  const briefStatus = useBriefStatus(snapshot?.ready ? snapshot.status : '')
  const hasText = draft.trim().length > 0
  const attachments = snapshot?.ready ? snapshot.attachments ?? [] : []
  const controls = runControls(snapshot)
  const busy = enabled && controls.active
  const canStop = enabled && controls.stop !== null
  const canSteer = enabled && controls.steer !== null && attachments.length === 0
  const tooLong = draft.length > MAX_REQUEST_LENGTH
  const tooLongForSteer = draft.length > MAX_STEER_LENGTH
  const voice = snapshot?.voicePrompt
  const voiceBusy = voice !== undefined
  const voiceLabel = voice === 'listening' ? '말하기 완료' : '음성으로 입력'
  const sendReady = enabled && !pending && !voiceBusy && !tooLong && (hasText || attachments.length > 0)
  const sendLabel = busy ? '다음에 보내기' : '보내기'
  const voiceStatus = voice === 'listening' ? '듣고 있어요. 다 말했으면 마이크를 다시 누르세요.'
    : voice === 'finishing' ? '음성을 글로 바꾸고 있어요.' : voice === 'permission' ? '마이크 권한을 확인하고 있어요.' : ''
  // Concept wording: an empty conversation starts with a message; later lines add to the same conversation.
  const startsConversation = !snapshot?.ready || (snapshot.messages.length === 0 && snapshot.tasks.length === 0)
  const note = voiceStatus || (tooLong ? '12,000자를 넘는 요청은 파일로 첨부해 주세요.' : connectionNote || briefStatus)

  return (
    <footer className="composer-footer">
      <div className="composer-width">
        <div className="composer-status-row">
          <div className="composer-status" id={statusId} role="status"><StickerText text={note} /></div>
          {enabled && onShowProgress && <button type="button" className="live-work-details" onClick={onShowProgress}>진행 보기</button>}
        </div>
        {enabled && snapshot?.otherApprovalPending && <button type="button" className="text-button" onClick={onOpenWaitingApproval}>확인이 필요한 대화 열기</button>}
        <form className={`composer ${attachments.length || voiceBusy || snapshot?.canCancelPreparation ? '' : 'composer--compact'}`} aria-label="메시지 작성" onSubmit={event => {
          event.preventDefault()
          if (sendReady) onSubmit('send')
        }}>
          {attachments.length > 0 && <div className="attachments" aria-label="첨부 파일">
            {attachments.map(attachment => <span className="attachment" key={attachment.id} title={withoutEmoji(attachment.name)}>
              <Icon name="file" /><span><StickerText text={attachment.name} /></span>
              <button type="button" className="icon-button icon-button--compact" aria-label={`${attachment.name} 빼기`}
                disabled={!enabled || pending} onClick={() => onRemoveAttachment(attachment.id)}><Icon name="close" /></button>
            </span>)}
          </div>}
          <div className="editor">
            <div className="editor-size" aria-hidden="true">{draft}{'\n'}</div>
            <textarea aria-label="메시지" aria-describedby={note ? statusId : undefined} aria-invalid={tooLong || undefined}
              placeholder={startsConversation ? '메시지 보내기' : '추가로 말하기'} dir="auto" rows={1} disabled={!enabled || voiceBusy} value={draft}
              onChange={event => onDraft(event.currentTarget.value)} onKeyDown={event => {
                if (event.key === 'Enter' && (event.ctrlKey || event.metaKey) && !event.nativeEvent.isComposing &&
                  event.nativeEvent.keyCode !== 229 && !event.repeat) {
                  event.preventDefault()
                  if (sendReady) onSubmit('send')
                }
              }} />
          </div>
          <div className="composer-tools">
            <div className="composer-actions">
              {!voiceBusy && <button type="button" className="icon-button attach-button" disabled={!enabled} aria-label="더하기 메뉴" title="더하기 메뉴" aria-haspopup="dialog" onClick={() => setSheetOpen(true)}><Clay name="attach" /></button>}
              {snapshot?.voiceDraftEpoch !== undefined && <button type="button" className="icon-button voice-button"
                disabled={!enabled || pending || tooLong || voice === 'permission' || voice === 'finishing'}
                aria-label={voiceLabel} title={voiceLabel} aria-pressed={voice === 'listening'} onClick={() => { setSheetOpen(false); onVoice() }}>
                <Clay name="mic" />
              </button>}
              {!voiceBusy && onOpenTalk && <button type="button" className="icon-button voice-button"
                disabled={!enabled || pending} aria-label="음성 대화" title="음성 대화"
                onClick={() => { setSheetOpen(false); onOpenTalk() }}><Clay name="voice" /></button>}
              {(voice === 'listening' || voice === 'finishing') && <button type="button" className="icon-button"
                aria-label="음성 입력 취소" title="음성 입력 취소" onClick={onCancelVoice}><Icon name="close" /></button>}
            </div>
            <div className="composer-actions">
              {enabled && snapshot?.canCancelPreparation === true && <button type="button" className="text-button" onClick={onCancelPreparation}>준비 취소</button>}
              {canStop && <button type="button" className="icon-button stop-button" aria-label="현재 작업 중단" title="현재 작업 중단" onClick={onStop}><Icon name="stop" /></button>}
              {canSteer && <button type="button" className="steer-button" disabled={!sendReady || !hasText || tooLongForSteer}
                aria-label="추가 지시" title={tooLongForSteer ? '추가 지시는 4,000자까지 입력할 수 있어요.' : '실행 중인 작업에 추가 지시'} onClick={() => onSubmit('steer')}>
                <Icon name="steer" />
              </button>}
              <button type="submit" className="send-button" disabled={!sendReady} title={`${sendLabel} (Ctrl / Cmd + Enter)`} aria-label={sendLabel}>
                <Icon name="arrow" />
              </button>
            </div>
          </div>
        </form>
        <ComposerSheet open={sheetOpen && !voiceBusy} enabled={enabled} snapshot={snapshot}
          activeLabel={controls.active ? snapshot?.activeModelLabel : undefined}
          onAttach={onAttach} onSelectModel={onSelectModel} onClose={() => setSheetOpen(false)} />
      </div>
    </footer>
  )
}
