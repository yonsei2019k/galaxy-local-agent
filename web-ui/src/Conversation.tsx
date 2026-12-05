import { Fragment, useCallback, useEffect, useId, useLayoutEffect, useMemo, useRef, useState } from 'react'
import type { MouseEvent as ReactMouseEvent, PointerEvent as ReactPointerEvent } from 'react'
import { MotionField } from './MotionField'
import { Icon } from './Icon'
import { StickerText, withStickers } from './icons/Sticker'
import { RichAnswer } from './RichAnswer'
import { ReceiptCard, RunStatusCard } from './RunCards'
import { ObservedResults } from './ObservedResults'

/** Existing UI actions for runStatus action ids; an id without one shows no button. */
export type RunStatusActions = Partial<Record<string, () => void>>

/** Live runs already have their work card (and approval card), so their empty answer shows no second status. */
const LIVE_STATUS_PHASES = new Set(['queued', 'running', 'waiting_approval'])

/**
 * A partial answer may contain a useful finding even when the work still needs a reply or a connection.
 * Keep its recorded outcome and next action reachable alongside the answer.
 */
export function statusCardFor(message: ConversationMessage) {
  const status = message.runStatus
  if (message.role !== 'assistant' || !status || LIVE_STATUS_PHASES.has(status.phase)) return undefined
  if (status.phase === 'completed' && message.text.trim()) return undefined
  if (status.phase === 'completed' && (message.receipt || message.resultCards?.length) && !status.reason && !message.executionReport?.length) return undefined
  return status
}
import type { BookingPaymentAction, ConversationMessage, Panel, ResultPreview, Snapshot, Task } from './bridge'
import { BookingPaymentCard } from './BookingPaymentCard'
import { isLiveTaskPhase } from './composer'
import { attachmentsBlockReply } from './bridge'
import { Character } from './character/Character'
import { CHARACTER_SIZE, useEmptyStateCharacterSize } from './character/characterSizes'
import { useCharacter } from './character/useCharacter'
import { situationForMood, useCharacterMood } from './character/useCharacterMood'
import { characterName, endsWithConsonant, withCopula, type CharacterSituation } from './character/characterData'
import { WorkCard } from './work/WorkCard'
import { WorkSheet } from './work/WorkSheet'
import { LiveWorkTranscript } from './work/LiveWorkTranscript'
import { websiteWorkFor, workHistory } from './work/workHistory'
import { taskPhase, workPresentation } from './work/workPresentation'
import { runReport } from './work/runReport'
import { publicWorkDetail, reportLines, sameWorkCopy, workCopy, workHeading } from './work/workCopy'
import { QuickJobs } from './QuickJobs'

export { taskPhase }

/**
 * Empty-state suggestions (owner direction 2026-11-27): a tap sends the fixed sentence as an ordinary request. The chip
 * carries only text; the model interprets it like any typed message and any permission follows the normal flow.
 */
const roomSuggestions: string[] = [
  '내일 오전 일정 정리해 줘',
  '이번 주말 서울 날씨 찾아 줘',
  '오늘 할 일 같이 정리해 줘',
]

function Welcome({ staff, guide, compact, situation, calendarGranted, hasDraft, onSendExample, onNavigate, onDismiss, onCalendar, onChangeCharacter }: {
  staff?: string
  /** Opens the one character picker (the header's); shown as a small text button on the plain first screen. */
  onChangeCharacter?(): void
  situation?: CharacterSituation
  onSendExample?(text: string): void
  guide: boolean
  compact?: boolean
  single?: boolean
  calendarGranted: boolean
  hasDraft: boolean
  onNavigate(panel: Panel): void
  onDismiss(): void
  onCalendar(): void
}) {
  const [character] = useCharacter()
  const name = characterName(character)
  const heroSize = useEmptyStateCharacterSize()
  // The plain first screen only (staff rooms and the first-run guide keep their own flows).
  const suggestions = staff || guide || !onSendExample ? [] : roomSuggestions
  const plain = !staff && !guide
  return (
    <div className={compact ? "welcome welcome--compact" : plain ? "welcome welcome--plain" : "welcome"}>
      {/* Concept match (2026-11-28): one big 집순이 on white, no room scene; the situation still drives its motion. */}
      {!compact && <div className="welcome-hero">
        <MotionField className="welcome-character"><Character choice={character} situation={situation} size={heroSize} name={name} /></MotionField>
        <h1>{staff ? `${staff}에게 말 걸기` : guide ? `안녕하세요, ${withCopula(name)}!` : '무엇을 해 둘까요?'}</h1>
        {staff && <p>이 직원이 맡은 일을 확인하거나 간단한 일을 직접 부탁해 보세요.</p>}
        {plain && <p className="welcome-subtitle">말만 하면 끝까지 챙길게요</p>}
        {plain && onChangeCharacter && <button type="button" className="text-button welcome-character-change" onClick={onChangeCharacter}>모습·이름 바꾸기</button>}
      </div>}
      {compact && <h1>{staff ? `${staff}에게 말 걸기` : `${name}${endsWithConsonant(name) ? '과' : '와'} 해볼 일`}</h1>}
      {/* Concept empty screen: one row of light grey pills (no border, no icon) that scrolls sideways. */}
      {!compact && suggestions.length > 0 && <div className="room-suggestions suggestion-pills" role="group" aria-label="해볼 일 예시">
        {suggestions.map(text => <button type="button" key={text} className="suggestion-pill" disabled={hasDraft}
          onClick={() => onSendExample?.(text)}>{text}</button>)}
      </div>}
      {guide && <>
        <p>바쁜 일을 하나씩 같이 챙겨요. 내일 일정을 정리하거나, 중요한 메일을 찾거나, 여행 숙소 가격을 비교해 드릴 수 있어요.</p>
        <section className="office-guide" aria-label="앱과 서비스 연결">
          <h2><Icon name="group" />앱과 서비스 연결</h2>
          <p>자주 쓰는 앱부터 연결해 볼까요? 필요할 때 하나씩 연결해도 좋아요.</p>
          <div className="office-guide-actions">
            {calendarGranted ? <span className="office-guide-done"><Icon name="check" />캘린더 연결됨</span> :
              <button type="button" onClick={onCalendar}><Icon name="calendar" />캘린더</button>}
            <button type="button" onClick={() => onNavigate('email')}><Icon name="mail" />이메일</button>
            <button type="button" onClick={() => onNavigate('contacts')}><Icon name="person" />연락처</button>
            <button type="button" onClick={() => onNavigate('maps')}><Icon name="globe" />위치·지도</button>
            <button type="button" className="office-guide-next" onClick={() => onNavigate('services')}>더보기<span className="sr-only"> · 전체 앱과 서비스</span></button>
          </div>
        </section>
        {onSendExample && <QuickJobs disabled={hasDraft} onChoose={onSendExample} />}
        <div className="office-guide-actions">
          <button type="button" className="office-guide-skip" onClick={onDismiss}>{compact ? '안내 닫기' : '바로 대화하기'}</button>
        </div>
      </>}
    </div>
  )
}

/** How long a finger rests on a message before its actions open (the platform's usual long-press time). */
const LONG_PRESS_MS = 500
const LONG_PRESS_SLOP = 10

/**
 * Long-press (touch), right-click and the context-menu key all open the same message actions. Presses that start on
 * a control or link inside the message keep their own behavior; a scroll or a lifted finger cancels the press.
 */
function useMessagePress(onPress: (() => void) | undefined) {
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null)
  const start = useRef<{ x: number; y: number } | null>(null)
  const firedAt = useRef(0)
  const cancel = useCallback(() => {
    if (timer.current !== null) clearTimeout(timer.current)
    timer.current = null
    start.current = null
  }, [])
  useEffect(() => cancel, [cancel])
  const ownTarget = (target: EventTarget | null) =>
    !(target instanceof Element && target.closest('button, a, input, textarea, select, summary, label, [role="menu"]'))
  if (!onPress) return {}
  return {
    onPointerDown(event: ReactPointerEvent) {
      if (event.button > 0 || !ownTarget(event.target)) return
      cancel()
      start.current = { x: event.clientX ?? 0, y: event.clientY ?? 0 }
      timer.current = setTimeout(() => {
        timer.current = null
        start.current = null
        firedAt.current = Date.now()
        window.getSelection?.()?.removeAllRanges()
        onPress()
      }, LONG_PRESS_MS)
    },
    onPointerMove(event: ReactPointerEvent) {
      const from = start.current
      if (from && Math.hypot((event.clientX ?? 0) - from.x, (event.clientY ?? 0) - from.y) > LONG_PRESS_SLOP) cancel()
    },
    onPointerUp: cancel,
    onPointerCancel: cancel,
    onPointerLeave: cancel,
    onContextMenu(event: ReactMouseEvent) {
      if (!ownTarget(event.target)) return
      event.preventDefault()
      cancel()
      // A touch long-press can also raise contextmenu; the press already opened the actions.
      if (Date.now() - firedAt.current < 800) return
      onPress()
    },
  }
}

function AnswerMenu({ messageId, enabled, onCopy, onMessageMenu, openRequest = 0, onClosed }: {
  messageId: string
  enabled: boolean
  onCopy(messageId: string): void
  onMessageMenu(messageId: string): void
  /** Each increase opens the menu (a long-press or right-click on the message). */
  openRequest?: number
  onClosed?(): void
}) {
  const [open, setOpen] = useState(false)
  const root = useRef<HTMLDivElement>(null)
  const trigger = useRef<HTMLButtonElement>(null)
  const first = useRef<HTMLButtonElement>(null)
  const menuId = useId()
  const close = useCallback((restore: boolean) => {
    setOpen(false)
    if (restore) trigger.current?.focus()
    onClosed?.()
  }, [onClosed])
  useEffect(() => { if (openRequest > 0 && enabled) setOpen(true) }, [openRequest, enabled])
  useLayoutEffect(() => { if (open) first.current?.focus() }, [open])
  useLayoutEffect(() => {
    if (!open) return
    const outside = (event: Event) => { if (!root.current?.contains(event.target as Node)) close(false) }
    document.addEventListener('pointerdown', outside)
    return () => document.removeEventListener('pointerdown', outside)
  }, [open, close])
  return (
    <div className="answer-menu" ref={root} onKeyDown={event => { if (event.key === 'Escape' && open) { event.stopPropagation(); close(true) } }}>
      <button type="button" ref={trigger} className="icon-button icon-button--compact" disabled={!enabled}
        aria-label="답변 메뉴" aria-haspopup="menu" aria-expanded={open} aria-controls={open ? menuId : undefined}
        onClick={() => { if (open) close(false); else setOpen(true) }}><Icon name="more" /></button>
      {open && <div className="answer-menu-list" role="menu" id={menuId} aria-label="답변 동작">
        <button type="button" role="menuitem" ref={first} onClick={() => { close(true); onCopy(messageId) }}>복사</button>
        <button type="button" role="menuitem" onClick={() => { close(true); onMessageMenu(messageId) }}>더 보기</button>
      </div>}
    </div>
  )
}

const conversationDate = new Intl.DateTimeFormat('ko-KR', { dateStyle: 'full' })

function dateLabel(message?: ConversationMessage) {
  return message?.sentAt === undefined ? null : conversationDate.format(message.sentAt)
}

function Message({ message, previous, previousHasCards, reportedWork, previews, enabled, latest, onCopy, onFiles, onReadFullMessage, onMessageMenu, onPrepareStay, onStayPhoto, onSpeak, speaking, statusActions }: {
  message: ConversationMessage
  /** The newest answer keeps its small action row in view; every other message opens its actions on long-press. */
  latest?: boolean
  statusActions?: RunStatusActions
  previous?: ConversationMessage
  previousHasCards: boolean
  reportedWork?: Task
  previews: ResultPreview[]
  enabled: boolean
  onCopy(messageId: string): void
  onFiles(messageId: string): void
  onReadFullMessage?(messageId: string): void
  onMessageMenu(messageId: string): void
  onSpeak?: (messageId: string) => void
  speaking?: boolean
  onPrepareStay?: (text: string) => void
  onStayPhoto?: (messageId: string, index: number, kind?: 'map') => boolean
}) {
  const [character] = useCharacter()
  const name = characterName(character)
  const user = message.role === 'user'
  const assistant = message.role === 'assistant'
  const photoRequest = useMemo(() => onStayPhoto ? { messageId: message.id, request: onStayPhoto } : undefined,
    [message.id, onStayPhoto])
  const author = assistant ? message.authorLabel ?? name : undefined
  const startsGroup = assistant && (previousHasCards || !(previous?.role === 'assistant' && (previous.authorLabel ?? name) === author))
  const printed = new Set((reportedWork ? runReport(reportedWork, message).updates : [])
    .flatMap(row => [row.label, row.detail, [row.label, row.detail].filter(Boolean).join(' · ')]))
  const report = reportLines(message.executionReport ?? []).filter(line => ![...printed].some(part => sameWorkCopy(line, part)))
  const reportActive = message.executionReportActive ?? !message.text.trim()
  const recentReport = report.slice(-8)
  const earlierReport = report.slice(0, -8)
  const hasText = !!message.text.trim()
  const statusCard = statusCardFor(message)
  const plainReply = hasText && !reportedWork && !statusCard && !report.length &&
    !message.resultCards?.length && !message.receipt && !message.fileFormats?.length && !previews.length
  const statusAction = statusCard?.action ? statusActions?.[statusCard.action] : undefined
  const statusAlreadyShown = statusCard && reportedWork &&
    (reportedWork.phase === statusCard.phase || sameWorkCopy(workPresentation(reportedWork).title, workCopy(statusCard.label))) &&
    (!statusCard.reason || sameWorkCopy(workCopy(reportedWork.detail), workCopy(statusCard.reason)))
  const hasActions = (assistant || user) && hasText
  const [menuRequest, setMenuRequest] = useState(0)
  const revealed = menuRequest > 0
  const hideActions = useCallback(() => setMenuRequest(0), [])
  const press = useMessagePress(!hasActions || !enabled ? undefined
    : user ? () => onMessageMenu(message.id) : () => setMenuRequest(value => value + 1))
  const actionsShown = assistant && (latest || speaking || revealed)
  if (assistant && reportedWork && !hasText && !report.length && (!statusCard || statusAlreadyShown) &&
      !statusCard?.instruction && !statusAction && !message.receipt && !message.resultCards?.length &&
      !message.fileFormats?.length && !previews.length) return null
  return (
    <article data-message-id={message.id} className={`message message--${message.role}${assistant && !startsGroup ? ' message--continued' : ''}`} aria-label={user ? '내 메시지' : assistant ? author + ' 답변' : '작업 기록'}
      {...press}>
      {startsGroup && <div className="message-label"><Character choice={character} size={24} decorative /> {author}</div>}
      {assistant ? <div className={plainReply ? 'assistant-text conversation-bubble' : 'assistant-text'}>
        {hasText && <RichAnswer text={message.text} onPrepareStay={onPrepareStay} photo={photoRequest} />}
        {statusCard && !statusAlreadyShown && <RunStatusCard status={statusCard} report={report} onAction={enabled ? statusAction : undefined} />}
        {statusAlreadyShown && statusCard.instruction && !sameWorkCopy(workCopy(statusCard.instruction), workCopy(statusCard.reason ?? statusCard.label)) &&
          <p className="run-status-instruction" dir="auto">{workCopy(statusCard.instruction)}</p>}
        {statusAlreadyShown && statusAction && statusCard.actionLabel &&
          <button type="button" className="run-status-action" disabled={!enabled} onClick={statusAction}>{statusCard.actionLabel}</button>}
        {/* The host's structured run report (not model text) as a grey card with a resting 집순이 face. */}
        {(!statusCard || statusAlreadyShown) && !!report.length && <details className="execution-report" aria-label="확인한 내용" open={reportActive} key={reportActive ? "in-progress" : "settled"}>
          <summary>확인한 내용</summary>
          <div className="execution-report-content">
            <span className="execution-report-face" aria-hidden="true"><Character choice={character} size={CHARACTER_SIZE.workCard} decorative /></span>
            <div className="execution-report-steps">
              <ol>{recentReport.map((line, index) => <li key={index}>{line}</li>)}</ol>
              {!!earlierReport.length && <details>
                <summary>앞서 확인한 단계 {earlierReport.length}개</summary>
                <ol>{earlierReport.map((line, index) => <li key={index}>{line}</li>)}</ol>
              </details>}
            </div>
          </div>
        </details>}
        {message.resultCards?.map(card => <ObservedResults key={card.kind} card={card} />)}
        {assistant && message.receipt && <ReceiptCard receipt={message.receipt} />}
        {!!message.fileFormats?.length && <button type="button" className="attachment answer-files" disabled={!enabled}
          onClick={() => onFiles(message.id)}><Icon name="file" />
          {message.fileFormats.length === 1 ? message.fileFormats[0].toUpperCase() : `파일 ${message.fileFormats.length}개`} 열기·저장
        </button>}
        {previews.map(preview => <ResultFigure key={preview.kind + preview.src} preview={preview} />)}
      </div> : <div className="message-text" dir="auto"><StickerText text={message.text} /></div>}
      {message.textHasMore && (assistant || user) && <button type="button" className="full-message-link"
        disabled={!enabled || !onReadFullMessage} onClick={() => onReadFullMessage?.(message.id)}>전체 내용 읽기</button>}
      {hasActions && (
        <div className={`message-actions${actionsShown ? '' : ' message-actions--quiet'}`}>
          <button type="button" className="icon-button message-copy" disabled={!enabled}
            aria-label={user ? '내 메시지 복사' : '답변 복사'} title={user ? '내 메시지 복사' : '답변 복사'}
            onClick={() => onCopy(message.id)}><Icon name="copy" /></button>
          {assistant
            ? <>
                {onSpeak && <button type="button" className="icon-button icon-button--compact"
                  aria-label={speaking ? '답변 읽기 중지' : '답변 읽어주기'}
                  onClick={() => onSpeak(message.id)}><Icon name={speaking ? 'stop' : 'speaker'} /></button>}
                <AnswerMenu messageId={message.id} enabled={enabled} onCopy={onCopy} onMessageMenu={onMessageMenu}
                  openRequest={menuRequest} onClosed={hideActions} />
              </>
            : <button type="button" className="icon-button icon-button--compact" disabled={!enabled}
              aria-label="메시지 메뉴" onClick={() => onMessageMenu(message.id)}><Icon name="more" /></button>}
        </div>
      )}
    </article>
  )
}

function ResultFigure({ preview }: { preview: ResultPreview }) {
  const [failed, setFailed] = useState(false)
  const label = preview.kind === 'chart' ? '데이터 분석 차트' : '기기에서 생성한 이미지'
  return <figure className="answer-result">
    <figcaption>{label}</figcaption>
    {preview.src && !failed
      ? <img src={preview.src} alt={label} onError={() => setFailed(true)} />
      : <p role="status">미리보기를 표시할 수 없습니다</p>}
  </figure>
}

const endedPhases = new Set(['completed', 'failed', 'incomplete', 'cancelled', 'interrupted'])

export function Conversation({ snapshot, connected, enabled, onCopy, onFiles, onReadFullMessage, onMessageMenu, onStopGoalWait, onResumeGoalWait, onReopenLogin, onNavigate, onDismissOfficeGuide, onOfficeCalendar, hasDraft, onDraftExample, historyOpen, onHistoryChange, onStayPhoto, onChooseReply, onWriteOwnReply, onSendExample, onGoalAnswer, onBookingPayment, onPdfEmail, onSpeak, statusActions, onChangeCharacter, onPage, onEarlierWork }: {
  snapshot: Snapshot | null
  connected: boolean
  enabled: boolean
  onCopy(messageId: string): void
  onFiles(messageId: string): void
  onReadFullMessage?(messageId: string): void
  onMessageMenu(messageId: string): void
  onStopGoalWait(runId: string): void
  onResumeGoalWait?(runId: string): void
  onNavigate(panel: Panel): void
  onDismissOfficeGuide(): void
  onOfficeCalendar(): void
  hasDraft: boolean
  onDraftExample(text: string, needsFile?: boolean): void
  onStayPhoto?: (messageId: string, index: number, kind?: 'map') => boolean
  onSpeak?(messageId: string): void
  onChooseReply?(runId: string, index: number): boolean
  onReopenLogin?(runId: string): void
  onGoalAnswer?(runId: string, text: string): boolean
  onPdfEmail?(messageId: string): void
  /** Existing UI actions for the status card button, by runStatus action id. */
  statusActions?: RunStatusActions
  onChangeCharacter?(): void
  /** "직접 입력" next to reply choices: only moves focus to the composer; nothing is sent. */
  onWriteOwnReply?(): void
  /** Empty-state suggestion: sends that fixed sentence as an ordinary request (the model interprets it as usual). */
  onSendExample?(text: string): void
  onBookingPayment?(action: BookingPaymentAction, id: string): boolean
  historyOpen?: boolean
  onHistoryChange?(open: boolean): void
  onPage?(direction: 'earlier' | 'newer' | 'latest'): boolean
  onEarlierWork?(id: string): void
}) {
  const view = useRef<HTMLElement>(null)
  // The question a choice was sent for, and which choice: every chip locks so one tap sends one answer.
  const [sentChoice, setSentChoice] = useState<string | null>(null)
  const [goalReply, setGoalReply] = useState<{ runId: string; text: string } | null>(null)
  const dispatchedChoice = useRef<string | null>(null)
  const [chosenIndex, setChosenIndex] = useState<number | null>(null)
  const pinnedToEnd = useRef(true)
  const pageAnchor = useRef<{ direction: 'earlier' | 'newer' | 'latest'; boundary: string; messageId?: string; offset: number } | null>(null)
  const [scrolledUp, setScrolledUp] = useState(false)
  const [openWorkId, setOpenWorkId] = useState<string | null>(null)
  const [localHistoryOpen, setLocalHistoryOpen] = useState(false)
  const panelOpen = historyOpen ?? localHistoryOpen
  const setHistoryOpen = onHistoryChange ?? setLocalHistoryOpen
  const mood = useCharacterMood(snapshot)
  const messages = snapshot?.ready ? snapshot.messages.filter(item => item.text.trim() || item.executionReport?.length || (item.role === 'assistant' && (item.receipt || item.resultCards?.length)) || statusCardFor(item)) : []
  const answerById = new Map(messages.filter(item => item.role === 'assistant').map(item => [item.id, item]))
  const requestById = new Map(messages.filter(item => item.role === 'user').map(item => [item.id, item.text]))
  const requestFor = (task: Task) => task.messageId ? requestById.get(task.messageId) : undefined
  const answerFor = (task: Task) => task.assistantMessageId ? answerById.get(task.assistantMessageId) : undefined
  let latestAnswerId: string | undefined
  for (const item of messages) if (item.role === 'assistant' && item.text.trim()) latestAnswerId = item.id
  const website = snapshot?.websiteCard
  const approval = snapshot?.ready ? snapshot.approvalCard : undefined
  const payment = snapshot?.ready ? snapshot.bookingPayment : undefined
  const tasks = snapshot?.ready ? snapshot.tasks.filter(task => task.id !== website?.runId) : []
  const liveTasks = tasks.filter(task => isLiveTaskPhase(task.phase) || task.phase === 'queued')
  const waitingInput = snapshot?.ready ? snapshot.tasks.find(task => task.phase === 'waiting_input') : undefined
  const replyBlocked = attachmentsBlockReply(snapshot)
  useEffect(() => {
    if (!sentChoice) return
    const timer = window.setTimeout(() => {
      dispatchedChoice.current = null
      setSentChoice(null)
    }, 8_000)
    return () => window.clearTimeout(timer)
  }, [sentChoice])
  const archivedPage = snapshot?.hasNewerMessages === true
  const empty = !archivedPage && messages.length === 0 && tasks.length === 0 && !website && !approval && !payment
  const guide = enabled && snapshot?.showOfficeGuide === true
  const showGuideInTranscript = guide && !archivedPage && !snapshot?.inlineLogin && !website?.inputHeight && !approval && !payment
  const activeTask = liveTasks.find(task => task.id === snapshot?.activeRunId) ?? liveTasks[0]
  const websiteAnchor = website?.messageId && requestById.has(website.messageId) ? website.messageId : null
  const approvalAnchor = approval?.messageId && requestById.has(approval.messageId) ? approval.messageId : null
  const paymentAnchor = payment?.messageId && requestById.has(payment.messageId) ? payment.messageId : null
  const paymentCard = payment && <BookingPaymentCard payment={payment} enabled={enabled} onAction={onBookingPayment} />
  const approvalCard = approval && <article className="task-card approval-input-slot"
    data-native-approval-slot={approval.id} aria-label="작업 확인이 필요해요" />
  const websiteWork = websiteWorkFor(snapshot)
  const loginWork = website?.inputHeight ? snapshot?.tasks.find(task => task.id === website.runId && task.liveReport) : undefined
  const openRunDetails = (id: string) => { setOpenWorkId(id); setHistoryOpen(true) }
  function renderWork(task: Task) {
    if (task.phase === 'clarification_record') return <div key={task.id} className="conversation-date">추가 질문이 있었어요</div>
    return task.liveReport || task.goalVerified || task.evidence?.some(row => row.state && row.kind)
      ? <LiveWorkTranscript key={task.id} task={task} answer={answerFor(task)} request={requestFor(task)} onOpen={openRunDetails} />
      : <WorkCard key={task.id} task={task} request={requestFor(task)} onOpen={openRunDetails} />
  }
  const websiteCard = website && (website.inputHeight ?
    <>
      {loginWork && renderWork(loginWork)}
      <article className="task-card website-input-slot" data-native-website-slot={website.id}
        style={{height:website.inputHeight}} aria-label={website.title} />
    </> :
    websiteWork && <section id="website-work" className="website-work-card" aria-label={website.title}>
      {renderWork(websiteWork)}
    </section>)
  const cardsByMessage = new Map<string, Task[]>()
  const cardsBeforeAnswer = new Map<string, Task[]>()
  const workByAnswer = new Map<string, Task>()
  const showWebsiteInTranscript = !archivedPage || websiteAnchor !== null
  const reportSource = !showWebsiteInTranscript && snapshot?.ready ? snapshot.tasks : tasks
  const reportTasks = reportSource.filter(task => {
    if (task.phase === 'waiting_input' && !task.liveReport) return false
    const answer = answerFor(task)
    const report = runReport(task, answer)
    if (task.phase === 'running' && !report.hasWork && !report.additionalEvidence.length) return false
    return !(task.phase === 'completed' && answer?.text.trim() && !answer.executionReport?.length &&
      !report.hasWork && !task.evidence?.some(row => !row.kind && row.detail.trim()))
  })
  for (const task of reportTasks) {
    const answer = answerFor(task)
    if (answer && (task.liveReport || task.evidence?.some(row => row.state && row.kind))) workByAnswer.set(answer.id, task)
    const hasRequest = !!task.messageId && requestById.has(task.messageId)
    const id = hasRequest ? task.messageId : answer?.id
    if (!id) continue
    const group = hasRequest ? cardsByMessage : cardsBeforeAnswer
    const peers = group.get(id) ?? []
    peers.push(task)
    group.set(id, peers)
  }
  if (showWebsiteInTranscript) {
    for (const task of [websiteWork, loginWork]) if (task?.liveReport && task.assistantMessageId) workByAnswer.set(task.assistantMessageId, task)
  }
  const placed = new Set([...cardsByMessage.values(), ...cardsBeforeAnswer.values()].flatMap(cards => cards.map(card => card.id)))
  const unplacedTasks = reportTasks.filter(task => !placed.has(task.id) &&
    task.phase !== 'clarification_record')
  const history = panelOpen ? workHistory(snapshot) : undefined
  const sheetTask = history && openWorkId !== null
    ? [...history.active, ...history.recent].find(task => task.id === openWorkId) ?? null : null
  const announcement = websiteWork
    ? [websiteWork.label, websiteWork.detail].filter(Boolean).join(': ')
    : activeTask ? [workHeading(activeTask, requestFor(activeTask)), publicWorkDetail(activeTask.detail)].filter(Boolean).join(' · ') : ''
  const loading = connected && !snapshot?.ready
  const staff = snapshot?.singleConversation ? undefined : snapshot?.staffRooms?.find(room => room.id === snapshot.threadId)?.title

  useEffect(() => { if (openWorkId !== null && !sheetTask) setOpenWorkId(null) }, [openWorkId, sheetTask])

  // A task that was seen working and now ended is announced once, on top of the live announcement.
  const seenWorking = useRef(new Set<string>())
  const [ended, setEnded] = useState<{ text: string; over: string } | null>(null)
  useEffect(() => {
    const phrases: string[] = []
    if (snapshot?.ready) {
      const present = new Set(snapshot.tasks.map(task => task.id))
      for (const id of seenWorking.current) if (!present.has(id)) seenWorking.current.delete(id)
      for (const task of snapshot.tasks) {
        if (isLiveTaskPhase(task.phase)) seenWorking.current.add(task.id)
        else if (task.phase === 'handed_off') seenWorking.current.delete(task.id)
        else if (endedPhases.has(task.phase) && seenWorking.current.delete(task.id)) phrases.push(`${workHeading(task, requestFor(task))} ${workPresentation(task).title}`)
      }
    }
    const text = phrases.length > 1 ? `작업 ${phrases.length}개가 끝났어요: ${phrases.join(', ')}` : phrases[0] ?? ''
    if (text) setEnded({ text, over: announcement })
    else setEnded(current => current && current.over !== announcement ? null : current)
  }, [snapshot, announcement])
  const spoken = ended && ended.over === announcement ? ended.text : announcement

  const scrollToEnd = useCallback(() => {
    if (view.current) view.current.scrollTop = view.current.scrollHeight
    pinnedToEnd.current = true
    setScrolledUp(false)
  }, [])

  const pageBoundary = JSON.stringify([snapshot?.messages[0]?.id, snapshot?.messages.at(-1)?.id, snapshot?.hasEarlierMessages, snapshot?.hasNewerMessages])
  function page(direction: 'earlier' | 'newer' | 'latest') {
    const pane = view.current
    if (!pane || !onPage || !enabled) return
    const top = pane.getBoundingClientRect().top
    const visible = [...pane.querySelectorAll<HTMLElement>('[data-message-id]')].find(node => node.getBoundingClientRect().bottom >= top)
    const anchor = { direction, boundary: pageBoundary, messageId: visible?.dataset.messageId, offset: (visible?.getBoundingClientRect().top ?? top) - top }
    if (onPage(direction)) { pageAnchor.current = anchor; pinnedToEnd.current = false }
  }
  useLayoutEffect(() => {
    const pane = view.current
    const anchor = pageAnchor.current
    // Room emits an empty snapshot while it switches windows; wait for the actual page.
    if (pane && anchor && anchor.boundary !== pageBoundary && snapshot?.messages.length) {
      pageAnchor.current = null
      if (anchor.direction === 'latest') { scrollToEnd(); return }
      const same = [...pane.querySelectorAll<HTMLElement>('[data-message-id]')].find(node => node.dataset.messageId === anchor.messageId)
      if (same) pane.scrollTop += same.getBoundingClientRect().top - pane.getBoundingClientRect().top - anchor.offset
      else pane.scrollTop = anchor.direction === 'earlier' ? pane.scrollHeight : 0
    } else if (!empty && !snapshot?.hasNewerMessages && pinnedToEnd.current) scrollToEnd()
  }, [empty, pageBoundary, snapshot?.hasNewerMessages, scrollToEnd, showGuideInTranscript, snapshot?.messages, snapshot?.tasks, website?.id, website?.inputHeight, approval?.id])

  useLayoutEffect(() => {
    if (website?.inputHeight) view.current?.querySelector('[data-native-website-slot]')?.scrollIntoView?.({
      block: website.keyboardOpen ? 'start' : 'nearest',
    })
  }, [website?.id, website?.inputHeight, website?.keyboardOpen])

  useLayoutEffect(() => {
    if (approval?.id) view.current?.querySelector('[data-native-approval-slot]')?.scrollIntoView?.({ block: 'nearest' })
  }, [approval?.id])

  useLayoutEffect(() => {
    const pane = view.current
    if (!pane || typeof ResizeObserver === 'undefined') return
    const observer = new ResizeObserver(() => {
      if (!empty && pane.clientHeight > 0 && pinnedToEnd.current) scrollToEnd()
    })
    observer.observe(pane)
    return () => observer.disconnect()
  }, [empty, scrollToEnd])

  return (
    <div className="conversation-wrap">
      <div className="sr-only" role="status" aria-live="polite">{spoken}</div>
      <main className="conversation" ref={view} aria-label="대화" tabIndex={0} onScroll={event => {
        const pane = event.currentTarget
        if (empty || !pane.clientHeight) return
        const pinned = pane.scrollHeight - pane.clientHeight - pane.scrollTop < Math.min(96, pane.clientHeight / 3)
        pinnedToEnd.current = pinned
        setScrolledUp(!pinned)
      }}>
        {loading ? <div className="loading" role="status">
          <div className="skeleton" aria-hidden="true">
            <span className="skeleton-bubble skeleton-bubble--mine" />
            <span className="skeleton-line" /><span className="skeleton-line skeleton-line--wide" /><span className="skeleton-line skeleton-line--short" />
          </div>
          <span className="loading-label"><Icon name="clock" /> 대화를 불러오는 중</span>
        </div> : empty ?
          <Welcome staff={staff} guide={guide} situation={situationForMood(mood)} onSendExample={onSendExample} onChangeCharacter={onChangeCharacter}
            calendarGranted={snapshot?.officeCalendarReadGranted === true} hasDraft={hasDraft}
            onNavigate={onNavigate} onDismiss={onDismissOfficeGuide} onCalendar={onOfficeCalendar} /> : (
          <div className="transcript">
            {snapshot?.hasEarlierMessages && <button className="work-page-link" type="button" disabled={!enabled} onClick={() => page('earlier')}>이전 대화 보기</button>}
            <div className="messages" role="log" aria-label="메시지">
              {messages.map((item, index) => {
                const date = dateLabel(item)
                const newDay = date !== null && date !== dateLabel(messages[index - 1])
                const previous = messages[index - 1]
                return <Fragment key={item.id}>
                  {newDay && <div className="conversation-date">{date}</div>}
                  {cardsBeforeAnswer.get(item.id)?.map(renderWork)}
                  <Message message={item} previous={previous} reportedWork={workByAnswer.get(item.id)}
                    previousHasCards={newDay || cardsBeforeAnswer.has(item.id) || (index > 0 && (
                      !!cardsByMessage.get(messages[index - 1].id)?.length ||
                      websiteAnchor === messages[index - 1].id || approvalAnchor === messages[index - 1].id ||
                      paymentAnchor === messages[index - 1].id))}
                    previews={snapshot?.resultPreviews?.filter(preview => preview.messageId === item.id) ?? []}
                    speaking={snapshot?.spokenMessageId === item.id} latest={item.id === latestAnswerId}
                    onSpeak={enabled && !snapshot?.voiceTalk && !snapshot?.voicePrompt && !snapshot?.inlineLogin &&
                      !snapshot?.websiteCard?.inputHeight && !snapshot?.approvalCard && snapshot?.voiceDraftEpoch !== undefined &&
                      (!snapshot?.busy || snapshot?.spokenMessageId === item.id) ? onSpeak : undefined}
                    enabled={enabled} onCopy={onCopy} onFiles={onFiles} onReadFullMessage={onReadFullMessage} onMessageMenu={onMessageMenu}
                    onPrepareStay={enabled && !hasDraft ? onDraftExample : undefined} onStayPhoto={enabled ? onStayPhoto : undefined} statusActions={statusActions} />
                  {item.pdfEmail && <section className="booking-payment-card" aria-label="PDF 첨부 메일">
                    <strong>{item.pdfEmail.subject}</strong>
                    <p>받는 사람 {item.pdfEmail.to}</p>
                    <details><summary>본문과 첨부 PDF {item.pdfEmail.files.length}개 확인</summary>
                      <p style={{ whiteSpace: 'pre-wrap' }}>{item.pdfEmail.body}</p>
                      <ul>{item.pdfEmail.files.map(name => <li key={name}>{name}</li>)}</ul>
                    </details>
                    <button type="button" disabled={!enabled || !onPdfEmail} onClick={() => onPdfEmail?.(item.id)}>
                      PDF를 첨부해 Gmail에서 열기
                    </button>
                  </section>}
                  {cardsByMessage.get(item.id)?.map(renderWork)}
                  {snapshot?.tasks.filter(task => task.messageId === item.id && task.canReopenLogin).map(task =>
                    <section key={task.id} className="booking-payment-card site-login-retry" aria-label="사이트 로그인">
                      <button type="button" disabled={!enabled || !onReopenLogin}
                        onClick={() => onReopenLogin?.(task.id)}>사이트 로그인 다시 열기</button>
                    </section>)}
                  {websiteAnchor === item.id && websiteCard}
                  {approvalAnchor === item.id && approvalCard}
                  {paymentAnchor === item.id && paymentCard}
                </Fragment>
              })}
              {!archivedPage && !websiteAnchor && websiteCard}
              {!archivedPage && !approvalAnchor && approvalCard}
              {!archivedPage && !paymentAnchor && paymentCard}
            </div>
            {!archivedPage && unplacedTasks.length > 0 && <section className="work-cards" aria-label="작업">
              {unplacedTasks.map(renderWork)}
            </section>}
            {archivedPage && <nav className="work-page-nav" aria-label="대화 기록 이동">
              <button className="work-page-link" type="button" disabled={!enabled} onClick={() => page('newer')}>다음 대화 보기</button>
              <button className="work-page-link" type="button" disabled={!enabled} onClick={() => page('latest')}>최근 대화로 돌아가기</button>
            </nav>}
            {waitingInput && !archivedPage && !liveTasks.length && <div className="reply-needed">
              {!waitingInput.liveReport && <div role="status"><StickerText text={waitingInput.detail || waitingInput.label} /></div>}
              {replyBlocked && <div>답변을 보내려면 작성창의 첨부를 먼저 취소하거나 제거해 주세요.</div>}
              {waitingInput.goalOwnerReply && onGoalAnswer && <form className="reply-options" onSubmit={event => {
                event.preventDefault()
                if (!replyBlocked && goalReply?.runId === waitingInput.id && onGoalAnswer(waitingInput.id, goalReply.text.trim())) setSentChoice(waitingInput.id)
              }}>
                <input aria-label="이어갈 작업에 답변" placeholder="이 작업에 답변" maxLength={4000}
                  value={goalReply?.runId === waitingInput.id ? goalReply.text : ''}
                  disabled={!enabled || sentChoice === waitingInput.id}
                  onChange={event => setGoalReply({ runId: waitingInput.id, text: event.target.value })} />
                <button type="submit" disabled={!enabled || replyBlocked || sentChoice === waitingInput.id ||
                  goalReply?.runId !== waitingInput.id || !goalReply.text.trim()}>답변하고 계속</button>
              </form>}
              {waitingInput.choices && onChooseReply && <div className="reply-options reply-chips" role="group" aria-label="답변 선택지">
                {/* Labels come from the model for this exact question; the recommended one is the ink pill. */}
                {waitingInput.choices.map((choice, index) => {
                  const chosen = sentChoice === waitingInput.id && chosenIndex === index
                  return <button key={choice.label} type="button"
                    className={`reply-chip${choice.recommended ? ' reply-chip--recommended' : ''}${chosen ? ' is-chosen' : ''}`}
                    aria-label={choice.recommended ? `${choice.label}, 추천` : undefined} aria-pressed={chosen}
                    disabled={!enabled || hasDraft || replyBlocked || sentChoice === waitingInput.id}
                    onClick={() => {
                      if (dispatchedChoice.current === waitingInput.id || sentChoice === waitingInput.id) return
                      if (onChooseReply(waitingInput.id, index)) {
                        dispatchedChoice.current = waitingInput.id
                        setSentChoice(waitingInput.id)
                        setChosenIndex(index)
                      }
                    }}>
                    {withStickers(choice.label)}{choice.recommended && <span className="reply-recommended" aria-hidden="true">추천</span>}
                  </button>
                })}
                {onWriteOwnReply && <button type="button" className="reply-chip reply-chip--own"
                  disabled={!enabled || sentChoice === waitingInput.id} onClick={onWriteOwnReply}>
                  <Icon name="edit" />직접 입력
                </button>}
              </div>}
            </div>}
            {showGuideInTranscript && <Welcome compact guide
              onSendExample={onSendExample} calendarGranted={snapshot?.officeCalendarReadGranted === true} hasDraft={hasDraft}
              onNavigate={onNavigate} onDismiss={onDismissOfficeGuide} onCalendar={onOfficeCalendar} />}
          </div>
        )}
      </main>
      <WorkSheet task={sheetTask} history={history} enabled={enabled} requestFor={requestFor}
        answer={sheetTask ? answerFor(sheetTask) : undefined} onLoadEarlier={onEarlierWork} onReadFullMessage={onReadFullMessage}
        steps={sheetTask && sheetTask.id === websiteWork?.id ? website?.steps : undefined}
        onSelect={setOpenWorkId} onBack={() => setOpenWorkId(null)}
        onClose={() => { setOpenWorkId(null); setHistoryOpen(false) }} onStopGoalWait={onStopGoalWait} onResumeGoalWait={onResumeGoalWait} />
      {scrolledUp && !empty && (
        <button type="button" className="icon-button scroll-latest" aria-label="최근 메시지로 이동" title="최근 메시지로 이동"
          onClick={() => archivedPage ? page('latest') : scrollToEnd()}>
          <Icon name="arrowDown" />
        </button>
      )}
    </div>
  )
}
