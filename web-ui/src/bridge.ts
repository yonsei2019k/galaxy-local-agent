import { characterName, isCharacterChoice, normalizeCharacterName, type CharacterChoice } from './character/characterData'

type CharacterChange = {
  [Field in keyof CharacterChoice]-?: { field: Field; value: NonNullable<CharacterChoice[Field]> }
}[keyof CharacterChoice]

export function characterChange(current: CharacterChoice, next: CharacterChoice): CharacterChange | null {
  if (current.variant !== next.variant) return { field: 'variant', value: next.variant }
  if (current.color !== next.color) return { field: 'color', value: next.color }
  if (current.expr !== next.expr) return { field: 'expr', value: next.expr }
  if (next.name !== undefined && characterName(current) !== next.name && normalizeCharacterName(next.name) === next.name)
    return { field: 'name', value: next.name }
  return null
}

export interface ResultPreview {
  messageId: string
  kind: 'image' | 'chart'
  src: string | null
}

export interface ConversationMessage {
  id: string
  role: 'user' | 'assistant' | 'system' | 'tool'
  text: string
  textHasMore?: boolean
  pdfEmail?: { to:string; subject:string; body:string; files:string[] }
  fileFormats?: string[]
  executionReport?: string[]
  executionReportActive?: boolean
  /** Host status facts for the run of this answer; shown as a card when the message has no text. */
  runStatus?: RunStatus
  /** Host action receipts (exact values and proof state); shown as a card, never as chat text. */
  receipt?: Receipt
  resultCards?: ObservedResultCard[]
  authorLabel?: string
  sentAt?: number
}

export interface RunStatus {
  phase: string
  label: string
  reason?: string
  action?: string
  actionLabel?: string
  instruction?: string
}

export type ReceiptStatus = 'verified' | 'prepared' | 'unverified' | 'failed'

export interface ReceiptItem {
  title: string
  status: ReceiptStatus
  verified: boolean
  fields: { label: string; value: string }[]
  link?: string
}

export interface Receipt {
  /** False whenever the whole request is not proven done. */
  complete: boolean
  items: ReceiptItem[]
}

interface Thread {
  id: string
  title: string
  selected: boolean
  working?: boolean
}

const WORK_EVENT_KINDS = ['plan', 'action', 'result', 'file', 'approval'] as const
export interface Evidence {
  id: string
  label: string
  detail: string
  at?: number
  kind?: typeof WORK_EVENT_KINDS[number]
  state?: typeof WORK_REPORT_STATES[number]
}

export interface ReplyChoice {
  label: string
  recommended: boolean
}

export const RESULT_KINDS = ['calendar', 'free_time', 'contacts', 'clock', 'web', 'shopping',
  'youtube', 'reminders', 'note', 'storage'] as const
export type ResultKind = typeof RESULT_KINDS[number]
export interface ObservedResultCard {
  kind: ResultKind
  partial?: boolean
  rows: { title: string; detail?: string; excerpt?: string; group?: string; link?: string }[]
}
export interface RunProgress {
  done: number
  total: number
  unit: 'lecture' | 'criterion'
}

export const WORK_REPORT_STATES = ['running', 'verified', 'prepared', 'failed', 'unverified'] as const
export interface LiveWorkReport {
  goal?: string
  plan: string[]
  updates: {
    id: string
    label: string
    detail: string
    state: typeof WORK_REPORT_STATES[number]
    at?: number
  }[]
}

export interface Task {
  goalVerified?: true
  historyHasEarlier?: boolean
  historyLoading?: boolean
  progress?: RunProgress
  liveReport?: LiveWorkReport
  id: string
  phase: string
  label: string
  detail: string
  canCancel: boolean
  messageId?: string
  assistantMessageId?: string
  evidence?: Evidence[]
  choices?: ReplyChoice[]
  goalOwnerReply?: boolean
  canReopenLogin?: boolean
  canResumeGoal?: boolean
  startedAt?: number
  finishedAt?: number
}

interface Model {
  id: string
  label: string
}

interface Attachment {
  id: string
  name: string
}

export interface BookingPayment {
  id: string
  messageId?: string
  seller: string
  amount: number
  hasBookingHistory?: boolean
  state: 'ready' | 'checking' | 'unverified'
}

export type BookingPaymentAction = 'openBookingPayment' | 'checkBookingPayment' | 'checkBookingHistory'

export interface Snapshot {
  hasEarlierMessages?: boolean
  hasNewerMessages?: boolean
  threadId: string
  branchId: string
  ready: boolean
  draft: string
  busy: boolean
  status: string
  modelId: string
  modelLabel: string
  messages: ConversationMessage[]
  resultPreviews?: ResultPreview[]
  threads: Thread[]
  staffRooms?: Thread[]
  officeSelected?: boolean
  showOfficeGuide?: boolean
  officeCalendarReadGranted?: boolean
  tasks: Task[]
  models: Model[]
  activeModelLabel?: string
  activeRunId?: string | null
  actionEpoch?: number
  canSteer?: boolean
  attachments?: Attachment[]
  canCancelPreparation?: boolean
  preparingAttachments?: boolean
  otherApprovalPending?: boolean
  composerEpoch?: number
  singleConversation?: boolean
  inlineLogin?: boolean
  character?: CharacterChoice
  /** Native asks the chat to open its character picker (나의 집순이 > 집순이 모습 바꾸기); the web acknowledges it once. */
  openCharacterPicker?: number
  approvalCard?: { id: string; messageId?: string }
  bookingPayment?: BookingPayment
  websiteCard?: { id: string; messageId?: string; runId?: string; title: string; status: string; steps: string[]; working: boolean; inputHeight?: number; keyboardOpen?: boolean }
  browserLoginStatus?: string
  spokenMessageId?: string
  voiceTalk?: { stage: 'idle' | 'permission' | 'listening' | 'finishing' | 'review' | 'thinking' | 'preparing' | 'speaking'
    transcript: string; reply: string; blocked: boolean }
  voicePrompt?: 'permission' | 'listening' | 'finishing'
  voiceDraftEpoch?: number
  theme?: 'light' | 'dark' | 'system'
  collab?: CollaborationSnapshot
}

export type Recipient = 'user' | 'codex' | 'claude' | 'all'

export interface CollaborationMessage {
  sequence: number
  messageId: string
  clientMessageId?: string | null
  sender: Exclude<Recipient, 'all'>
  recipient: string
  text: string
  createdAt: string
  dataOnly: true
  executionAuthority: false
}

interface CollaborationReceipt {
  clientMessageId: string
  bindingEpoch: number
  accepted: boolean
  epoch?: number
}

export interface CollaborationSnapshot {
  bindingEpoch: number
  available: boolean
  loading: boolean
  status: string
  cursor: number
  messages: CollaborationMessage[]
  sendReceipt?: CollaborationReceipt
  openRequest?: number
}

export const MAX_COLLAB_TEXT = 8_000

export type Panel = 'chat' | 'contacts' | 'settings' | 'appSettings' | 'images' | 'tools' | 'projects' | 'history' | 'historySearch' | 'collab' | 'capabilities' | 'connections' | 'privacy' | 'services' | 'email' | 'maps'

type Intent =
  | { action: 'pageEarlier' | 'pageNewer' | 'pageLatest'; payload?: Record<string, never> }
  | { action: 'loadEarlierWork'; payload: { runId: string } }
  | { action: 'chooseReply'; payload: { runId: string; index: number } }
  | { action: 'answerGoalQuestion'; payload: { runId: string; text: string } }
  | { action: BookingPaymentAction; payload: { id: string } }
  | { action: 'setCharacter'; payload: CharacterChange }
  | { action: 'characterPickerShown'; payload: { epoch: number } }
  | { action: 'draft'; payload: { text: string } }
  | { action: 'reopenOwnerLogin'; payload: { runId: string } }
  | { action: 'stopGoalWait' | 'resumeGoalWait'; payload: { runId: string } }
  | { action: 'copy' | 'readFullMessage' | 'messageFiles' | 'openPdfEmail' | 'messageMenu' | 'toggleAnswerSpeech'; payload: { messageId: string } }
  | { action: 'stayPhoto'; payload: { messageId: string; index: number; kind?: 'map' } }
  | { action: 'send'; payload: { text: string; submitToken: string } }
  | { action: 'stop'; payload: RunTarget }
  | { action: 'steer'; payload: RunTarget & { text: string } }
  | { action: 'collabSend'; payload: { bindingEpoch: number; clientMessageId: string; text: string; recipient: Recipient } }
  | { action: 'collabRefresh'; payload: { bindingEpoch: number } }
  | { action: 'selectThread' | 'selectModel' | 'removeAttachment'; payload: { id: string } }
  | { action: 'renameThread'; payload: { title: string } }
  | { action: 'navigate'; payload: { panel: Panel } }
  | { action: 'openVoiceTalk' | 'closeVoiceTalk' | 'listenVoiceTalk' | 'sendVoiceTalk' }
  | { action: 'startVoicePrompt' | 'finishVoicePrompt' | 'cancelVoicePrompt' }
  | { action: 'openOffice' | 'dismissOfficeGuide' | 'requestOfficeCalendar' | 'attach' | 'manageThreads' | 'cancelPreparation' | 'openWaitingApproval' | 'ready' }

interface RunTarget {
  runId: string
  actionEpoch: number
}

declare global {
  interface Window {
    ziphapNative?: { postMessage(message: string): void }
  }
}

export const SNAPSHOT_EVENT = 'ziphap:snapshot'

function record(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function strings(value: Record<string, unknown>, ...keys: string[]) {
  return keys.every(key => typeof value[key] === 'string')
}

function list<T>(value: unknown, guard: (item: unknown) => item is T): value is T[] {
  return Array.isArray(value) && value.every(guard)
}

function resultPreview(value: unknown): value is ResultPreview {
  return record(value) && typeof value.messageId === 'string' &&
    (value.kind === 'image' || value.kind === 'chart') &&
    (value.src === null || (typeof value.src === 'string' && value.src.length <= 240024 &&
      /^data:image\/jpeg;base64,[A-Za-z0-9+/]+={0,2}$/.test(value.src)))
}

function message(value: unknown): value is ConversationMessage {
  return record(value) && strings(value, 'id', 'text') &&
    (value.textHasMore === undefined || typeof value.textHasMore === 'boolean') &&
    (value.role === 'user' || value.role === 'assistant' || value.role === 'system' || value.role === 'tool') &&
    (value.sentAt === undefined || (epoch(value.sentAt) && value.sentAt <= 8.64e15)) &&
    (value.executionReportActive === undefined || (value.role === 'assistant' &&
      value.executionReport !== undefined && typeof value.executionReportActive === 'boolean')) &&
    (value.executionReport === undefined || (value.role === 'assistant' && Array.isArray(value.executionReport) &&
      value.executionReport.length > 0 && value.executionReport.length <= 40 &&
      value.executionReport.every(line => typeof line === 'string' && line.trim().length > 0 && line.length <= 240 &&
        !/[\u0000-\u001f\u007f]/.test(line)))) &&
    (value.pdfEmail === undefined || (value.role === 'assistant' && record(value.pdfEmail) &&
      strings(value.pdfEmail, 'to', 'subject', 'body') && Array.isArray(value.pdfEmail.files) &&
      value.pdfEmail.files.length > 0 && value.pdfEmail.files.length <= 16 &&
      value.pdfEmail.files.every(name => typeof name === 'string' &&
        /^artifact-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}\.pdf$/.test(name)))) &&
    (value.fileFormats === undefined || (value.role === 'assistant' && Array.isArray(value.fileFormats) &&
      value.fileFormats.length <= 16 && value.fileFormats.every(format =>
        typeof format === 'string' && ['pdf', 'docx', 'xlsx', 'txt', 'csv'].includes(format)))) &&
    (value.authorLabel === undefined || (value.role === 'assistant' && typeof value.authorLabel === 'string' &&
      value.authorLabel.trim().length > 0 && value.authorLabel.length <= 80 &&
      !/[\u0000-\u001f\u007f]/.test(value.authorLabel))) &&
    (value.runStatus === undefined || (value.role === 'assistant' && runStatus(value.runStatus))) &&
    (value.receipt === undefined || (value.role === 'assistant' && receipt(value.receipt))) &&
    (value.resultCards === undefined || (value.role === 'assistant' && Array.isArray(value.resultCards) &&
      value.resultCards.length > 0 && value.resultCards.length <= 6 && value.resultCards.every(resultCard)))
}

function shortLine(value: unknown, max: number) {
  return typeof value === 'string' && value.trim().length > 0 && value.length <= max && !/[\u0000-\u001f\u007f]/.test(value)
}

function runStatus(value: unknown): value is RunStatus {
  return record(value) && shortLine(value.phase, 40) && shortLine(value.label, 60) &&
    (value.reason === undefined || shortLine(value.reason, 120)) &&
    (value.action === undefined || (typeof value.action === 'string' && /^[a-z_]{1,40}$/.test(value.action))) &&
    (value.actionLabel === undefined || shortLine(value.actionLabel, 30)) &&
    (value.instruction === undefined || shortLine(value.instruction, 400))
}

const RECEIPT_STATUSES = ['verified', 'prepared', 'unverified', 'failed']

function receipt(value: unknown): value is Receipt {
  return record(value) && typeof value.complete === 'boolean' && Array.isArray(value.items) && value.items.length <= 24 &&
    value.items.every(item => record(item) && shortLine(item.title, 60) && RECEIPT_STATUSES.includes(item.status as string) &&
      item.verified === (item.status === 'verified') && Array.isArray(item.fields) && item.fields.length <= 12 &&
      item.fields.every(field => record(field) && shortLine(field.label, 40) &&
        typeof field.value === 'string' && field.value.length <= 4000 && !field.value.includes('\u0000')) &&
      (item.link === undefined || (typeof item.link === 'string' && /^https:\/\/\S{1,2040}$/.test(item.link))))
}

function resultCard(value: unknown): value is ObservedResultCard {
  return record(value) && RESULT_KINDS.includes(value.kind as ResultKind) &&
    (value.partial === undefined || typeof value.partial === 'boolean') &&
    Array.isArray(value.rows) && value.rows.length > 0 && value.rows.length <= 12 &&
    value.rows.every(row => record(row) && shortLine(row.title, 240) &&
      (row.detail === undefined || shortLine(row.detail, 240)) &&
      (row.group === undefined || shortLine(row.group, 40)) &&
      (row.excerpt === undefined || (typeof row.excerpt === 'string' && row.excerpt.length <= 1200 &&
        !/[\u0000-\u0008\u000b-\u001f\u007f]/.test(row.excerpt))) &&
      (row.link === undefined || (typeof row.link === 'string' && row.link.length <= 2048 &&
        /^https:\/\/[^@\s]+$/u.test(row.link))))
}

function runProgress(value: unknown): value is RunProgress {
  return record(value) && typeof value.done === 'number' && typeof value.total === 'number' &&
    Number.isSafeInteger(value.done) && Number.isSafeInteger(value.total) &&
    value.total > 0 && value.total <= 300 && value.done >= 0 && value.done <= value.total &&
    (value.unit === 'lecture' || value.unit === 'criterion')
}

function thread(value: unknown): value is Thread {
  return record(value) && strings(value, 'id', 'title') && typeof value.selected === 'boolean' &&
    (value.working === undefined || typeof value.working === 'boolean')
}

function taskTime(value: unknown): value is number {
  return epoch(value) && value <= 8_640_000_000_000_000
}

function evidence(value: unknown): value is Evidence {
  return record(value) && strings(value, 'id', 'label', 'detail') &&
    (value.kind === undefined || WORK_EVENT_KINDS.some(kind => kind === value.kind)) &&
    (value.state === undefined || WORK_REPORT_STATES.some(state => state === value.state)) &&
    (value.at === undefined || taskTime(value.at))
}

function replyChoice(value: unknown): value is ReplyChoice {
  return record(value) && typeof value.label === 'string' && value.label.trim().length > 0 &&
    value.label.length <= 40 && typeof value.recommended === 'boolean'
}

function liveReport(value: unknown): value is LiveWorkReport {
  const text = (item: unknown): item is string => typeof item === 'string' && item.length <= 240
  return record(value) && (value.goal === undefined || text(value.goal)) && list(value.plan, text) && value.plan.length <= 8 &&
    list(value.updates, (item: unknown): item is LiveWorkReport['updates'][number] => record(item) &&
      typeof item.id === 'string' && item.id.length <= 260 &&
      text(item.label) && text(item.detail) && WORK_REPORT_STATES.some(state => state === item.state) &&
      (item.at === undefined || taskTime(item.at))) &&
    value.updates.length <= 6
}

function task(value: unknown): value is Task {
  return record(value) && strings(value, 'id', 'phase', 'label', 'detail') &&
    // The DB completion proof can arrive one frame before the run leaves the live queue.
    (value.goalVerified === undefined || value.goalVerified === true) &&
    (value.historyHasEarlier === undefined || typeof value.historyHasEarlier === 'boolean') &&
    (value.historyLoading === undefined || typeof value.historyLoading === 'boolean') &&
    typeof value.canCancel === 'boolean' && (value.messageId === undefined || typeof value.messageId === 'string') &&
    (value.assistantMessageId === undefined || typeof value.assistantMessageId === 'string') &&
    (value.canReopenLogin === undefined || typeof value.canReopenLogin === 'boolean') &&
    (value.progress === undefined || runProgress(value.progress)) &&
    (value.liveReport === undefined || liveReport(value.liveReport)) &&
    (value.canResumeGoal === undefined || (value.canResumeGoal === true && value.phase === 'waiting_goal')) &&
    (value.startedAt === undefined || taskTime(value.startedAt)) &&
    (value.finishedAt === undefined || taskTime(value.finishedAt)) &&
    (value.evidence === undefined || list(value.evidence, evidence)) &&
    (value.choices === undefined || (value.phase === 'waiting_input' && list(value.choices, replyChoice) &&
      value.choices.length >= 2 && value.choices.length <= 4 &&
      value.choices.filter(choice => choice.recommended).length === 1 &&
      new Set(value.choices.map(choice => choice.label)).size === value.choices.length))
}

function model(value: unknown): value is Model {
  return record(value) && strings(value, 'id', 'label')
}

function attachment(value: unknown): value is Attachment {
  return record(value) && strings(value, 'id', 'name')
}

export function isRecipient(value: unknown): value is Recipient {
  return value === 'user' || value === 'codex' || value === 'claude' || value === 'all'
}

function collaborationMessage(value: unknown): value is CollaborationMessage {
  return record(value) && epoch(value.sequence) && strings(value, 'messageId', 'recipient', 'text', 'createdAt') &&
    value.messageId !== '' && isRecipient(value.sender) && value.sender !== 'all' &&
    value.dataOnly === true && value.executionAuthority === false &&
    (value.clientMessageId === undefined || value.clientMessageId === null || typeof value.clientMessageId === 'string')
}

function collaboration(value: unknown): CollaborationSnapshot | undefined {
  if (!record(value) || !epoch(value.bindingEpoch) || typeof value.available !== 'boolean' || typeof value.loading !== 'boolean' ||
    typeof value.status !== 'string' || !epoch(value.cursor) || !Array.isArray(value.messages)) return undefined
  const rawReceipt = value.sendReceipt
  const sendReceipt = record(rawReceipt) && rawReceipt.bindingEpoch === value.bindingEpoch &&
    typeof rawReceipt.clientMessageId === 'string' && typeof rawReceipt.accepted === 'boolean'
    ? { clientMessageId: rawReceipt.clientMessageId, bindingEpoch: value.bindingEpoch, accepted: rawReceipt.accepted,
        epoch: epoch(rawReceipt.epoch) ? rawReceipt.epoch : undefined }
    : undefined
  return {
    bindingEpoch: value.bindingEpoch, available: value.available, loading: value.loading, status: value.status, cursor: value.cursor,
    messages: value.messages.filter(collaborationMessage), sendReceipt,
    openRequest: epoch(value.openRequest) ? value.openRequest : undefined,
  }
}

export function readSnapshot(value: unknown): Snapshot | null {
  if (!record(value) || !strings(value, 'threadId', 'branchId', 'draft', 'status', 'modelId', 'modelLabel')) return null
  if (typeof value.ready !== 'boolean' || typeof value.busy !== 'boolean') return null
  if (value.ready && (!value.threadId || !value.branchId)) return null
  if (value.hasEarlierMessages !== undefined && typeof value.hasEarlierMessages !== 'boolean') return null
  if (value.hasNewerMessages !== undefined && typeof value.hasNewerMessages !== 'boolean') return null
  if (!list(value.messages, message) || !list(value.threads, thread) || !list(value.tasks, task) || !list(value.models, model)) return null
  const threads = value.threads
  if (threads.some(item => item.selected && item.id !== value.threadId)) return null
  const messages = value.messages
  if (value.resultPreviews !== undefined && (!list(value.resultPreviews, resultPreview) ||
    value.resultPreviews.length > 2 ||
    value.resultPreviews.some(preview => !messages.some(message => message.id === preview.messageId && message.role === 'assistant')))) return null
  if (value.officeSelected !== undefined && typeof value.officeSelected !== 'boolean') return null
  if (value.showOfficeGuide !== undefined && (typeof value.showOfficeGuide !== 'boolean' ||
    (value.showOfficeGuide && value.officeSelected !== true))) return null
  if (value.officeCalendarReadGranted !== undefined && (typeof value.officeCalendarReadGranted !== 'boolean' ||
    value.officeSelected !== true)) return null
  if ('officeProfile' in value) return null
  if (value.staffRooms !== undefined && (!list(value.staffRooms, thread) || value.staffRooms.length > 4 ||
    value.staffRooms.some(room => !threads.some(item => item.id === room.id && item.selected === room.selected)))) return null
  if (value.activeModelLabel !== undefined && typeof value.activeModelLabel !== 'string') return null
  if (value.activeRunId !== undefined && value.activeRunId !== null && typeof value.activeRunId !== 'string') return null
  if (value.actionEpoch !== undefined && !epoch(value.actionEpoch)) return null
  if (value.canSteer !== undefined && typeof value.canSteer !== 'boolean') return null
  if (value.preparingAttachments !== undefined && typeof value.preparingAttachments !== 'boolean') return null
  if (value.canCancelPreparation !== undefined && typeof value.canCancelPreparation !== 'boolean') return null
  if (value.otherApprovalPending !== undefined && typeof value.otherApprovalPending !== 'boolean') return null
  if (value.attachments !== undefined && !list(value.attachments, attachment)) return null
  if (value.singleConversation !== undefined && typeof value.singleConversation !== 'boolean') return null
  if (value.inlineLogin !== undefined && typeof value.inlineLogin !== 'boolean') return null
  if (value.character !== undefined && !isCharacterChoice(value.character)) return null
  if (value.openCharacterPicker !== undefined && !epoch(value.openCharacterPicker)) return null
  const approval = value.approvalCard
  if (approval !== undefined && (!record(approval) || typeof approval.id !== 'string' || approval.id.length !== 36 ||
    (approval.messageId !== undefined && typeof approval.messageId !== 'string'))) return null
  const card = value.websiteCard
  if (card !== undefined && (!record(card) || typeof card.id !== 'string' || card.id.length > 128 ||
    (card.messageId !== undefined && typeof card.messageId !== 'string') ||
    (card.runId !== undefined && (typeof card.runId !== 'string' || card.runId.length > 128)) ||
    typeof card.title !== 'string' || typeof card.status !== 'string' || typeof card.working !== 'boolean' ||
    !Array.isArray(card.steps) || card.steps.length > 4 || card.steps.some(item => typeof item !== 'string') ||
    (card.keyboardOpen !== undefined && typeof card.keyboardOpen !== 'boolean') ||
    (card.inputHeight !== undefined && card.inputHeight !== 108 && card.inputHeight !== 308 && card.inputHeight !== 400 && card.inputHeight !== 430))) return null
  if (value.browserLoginStatus !== undefined && (typeof value.browserLoginStatus !== 'string' || value.browserLoginStatus.length > 240)) return null
  if (value.composerEpoch !== undefined && !epoch(value.composerEpoch)) return null
  if (value.voiceDraftEpoch !== undefined && !epoch(value.voiceDraftEpoch)) return null
  if (value.spokenMessageId !== undefined && (typeof value.spokenMessageId !== 'string' || value.spokenMessageId.length > 128)) return null
  const talk = value.voiceTalk
  if (talk !== undefined && (!record(talk) || typeof talk.stage !== 'string' ||
    !['idle', 'permission', 'listening', 'finishing', 'review', 'thinking', 'preparing', 'speaking'].includes(talk.stage) ||
    typeof talk.transcript !== 'string' || talk.transcript.length > 10000 ||
    typeof talk.reply !== 'string' || talk.reply.length > 900 || typeof talk.blocked !== 'boolean')) return null
  if (value.voicePrompt !== undefined && value.voicePrompt !== 'permission' && value.voicePrompt !== 'listening' && value.voicePrompt !== 'finishing') return null
  if (value.theme !== undefined && value.theme !== 'light' && value.theme !== 'dark' && value.theme !== 'system') return null
  return { ...(value as unknown as Snapshot),
    bookingPayment: validBookingPayment(value.bookingPayment) ? value.bookingPayment : undefined,
    collab: collaboration(value.collab) }
}

function epoch(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0
}

function validBookingPayment(value: unknown): value is BookingPayment {
  const field = (item: unknown, limit: number) => typeof item === 'string' &&
    item.trim().length > 0 && item.length <= limit && !/[\u0000-\u001f\u007f]/.test(item)
  return record(value) && Object.keys(value).every(key =>
    ['id', 'messageId', 'seller', 'amount', 'state', 'hasBookingHistory'].includes(key)) &&
    field(value.id, 128) && (value.messageId === undefined || field(value.messageId, 128)) &&
    field(value.seller, 160) && epoch(value.amount) && (value.hasBookingHistory === undefined || typeof value.hasBookingHistory === 'boolean') &&
    (value.state === 'ready' || value.state === 'checking' || value.state === 'unverified')
}

export function runTarget(scope: Snapshot | null): RunTarget | null {
  if (!scope?.ready || !scope.activeRunId || scope.actionEpoch === undefined) return null
  return { runId: scope.activeRunId, actionEpoch: scope.actionEpoch }
}

export function sameConversation(a: Snapshot | null, b: Snapshot | null) {
  return a !== null && b !== null && a.threadId === b.threadId && a.branchId === b.branchId
}

export function attachmentsBlockReply(snapshot: Snapshot | null) {
  return snapshot?.preparingAttachments === true || !!snapshot?.attachments?.length
}

export function hasNativeBridge() {
  return typeof window.ziphapNative?.postMessage === 'function'
}

/** A message hands control to Android. Android owns scope, authorization and the actual result. */
export function postIntent(scope: Snapshot | null, intent: Intent): boolean {
  if (intent.action !== 'ready' && !scope?.ready) return false
  if (intent.action === 'pageEarlier' && !scope?.hasEarlierMessages) return false
  if ((intent.action === 'pageNewer' || intent.action === 'pageLatest') && !scope?.hasNewerMessages) return false
  if (intent.action === 'loadEarlierWork' && !scope?.tasks.some(task => task.id === intent.payload.runId &&
    task.historyHasEarlier && !task.historyLoading)) return false
  if (intent.action === 'openBookingPayment' || intent.action === 'checkBookingPayment' || intent.action === 'checkBookingHistory') {
    const card = scope?.bookingPayment
    if (!validBookingPayment(card) || card.id !== intent.payload.id ||
      Object.keys(intent.payload).length !== 1 ||
      (intent.action === 'checkBookingHistory' && !card.hasBookingHistory) ||
      (intent.action === 'openBookingPayment' ? card.state !== 'ready' : card.state === 'checking')) return false
  }
  if (intent.action === 'resumeGoalWait' && (scope?.busy ||
    !scope?.tasks.some(task => task.id === intent.payload.runId && task.phase === 'waiting_goal' && task.canResumeGoal))) return false
  if (intent.action === 'reopenOwnerLogin' && (scope?.busy || scope?.websiteCard?.inputHeight ||
    !scope?.tasks.some(task => task.id === intent.payload.runId && task.canReopenLogin &&
      scope.messages.some(message => message.id === task.messageId && message.role === 'user')))) return false
  if ((intent.action === 'chooseReply' || intent.action === 'answerGoalQuestion') && attachmentsBlockReply(scope)) return false
  if (intent.action === 'chooseReply' && !scope?.tasks.some(task => task.id === intent.payload.runId &&
    task.phase === 'waiting_input' && task.choices?.[intent.payload.index])) return false
  if (intent.action === 'answerGoalQuestion' && (!intent.payload.text.trim() || intent.payload.text.length > 4000 ||
    !scope?.tasks.some(task => task.id === intent.payload.runId && task.phase === 'waiting_input' && task.goalOwnerReply))) return false
  if (intent.action === 'setCharacter' && (!scope?.character ||
    !isCharacterChoice({ ...scope.character, [intent.payload.field]: intent.payload.value }))) return false
  if (intent.action === 'characterPickerShown' && scope?.openCharacterPicker !== intent.payload.epoch) return false
  if (intent.action === 'selectThread' && !scope?.threads.some(thread => thread.id === intent.payload.id)) return false
  if (intent.action === 'selectModel' && !scope?.models.some(model => model.id === intent.payload.id)) return false
  if ((intent.action === 'dismissOfficeGuide' || intent.action === 'requestOfficeCalendar') && !scope?.officeSelected) return false
  if (intent.action === 'copy' && !scope?.messages.some(message => message.id === intent.payload.messageId &&
    (message.role === 'user' || message.role === 'assistant') && message.text.trim())) return false
  if (intent.action === 'readFullMessage' && !scope?.messages.some(message => message.id === intent.payload.messageId &&
    (message.role === 'user' || message.role === 'assistant') && message.textHasMore)) return false
  if ((intent.action === 'stayPhoto' || intent.action === 'toggleAnswerSpeech') && !scope?.messages.some(message => message.role === 'assistant' && message.id === intent.payload.messageId)) return false
  if (intent.action === 'stop' || intent.action === 'steer') {
    const target = runTarget(scope)
    if (!target || target.runId !== intent.payload.runId || target.actionEpoch !== intent.payload.actionEpoch) return false
  }
  if (intent.action === 'collabSend' || intent.action === 'collabRefresh') {
    if (!scope?.collab || scope.collab.bindingEpoch !== intent.payload.bindingEpoch) return false
  }
  if (intent.action === 'collabSend') {
    const { clientMessageId, text, recipient } = intent.payload
    if (!scope?.collab?.available || !isRecipient(recipient) || !text.trim() || text.length > MAX_COLLAB_TEXT || text.includes('\0') ||
      !/^[\da-f]{8}-[\da-f]{4}-4[\da-f]{3}-[89ab][\da-f]{3}-[\da-f]{12}$/i.test(clientMessageId)) return false
  }
  const native = window.ziphapNative
  if (!native || typeof native.postMessage !== 'function') return false

  try {
    native.postMessage(JSON.stringify({
      version: 1,
      threadId: scope?.threadId ?? '',
      branchId: scope?.branchId ?? '',
      action: intent.action,
      payload: 'payload' in intent ? intent.payload : {},
    }))
    return true
  } catch {
    return false
  }
}
