import { useCallback, useEffect, useReducer, useRef, useState } from 'react'
import { SNAPSHOT_EVENT, characterChange, hasNativeBridge, postIntent, readSnapshot, type Snapshot } from './bridge'
import { initialChat, runControls, updateChat } from './composer'
import { Conversation } from './Conversation'
import { Collaboration } from './Collaboration'
import { Composer, Header, MobileSidebar, Sidebar } from './Workspace'

import { VoiceTalk } from './VoiceTalk'
import { NativeCharacterSetting } from './character/useCharacter'

type Intent = Parameters<typeof postIntent>[1]

export default function App() {
  const [{ snapshot, draft, draftRevision, pending }, dispatch] = useReducer(updateChat, initialChat)
  const [connected, setConnected] = useState(hasNativeBridge)
  const [mobileOpen, setMobileOpen] = useState(false)
  const [connectionError, setConnectionError] = useState(false)
  const [workHistoryScope, setWorkHistoryScope] = useState<string | null>(null)
  const [composerToolsScope, setComposerToolsScope] = useState<string | null>(null)
  const [collaborationScope, setCollaborationScope] = useState<string | null>(null)
  const observedOpenRequest = useRef(0)
  const exampleQueued = useRef(false)
  // One character picker for the header badge, the empty-chat button and the native 나의 집순이 row.
  const [pickerOpen, setPickerOpen] = useState(false)
  const openPicker = useCallback(() => setPickerOpen(true), [])
  const closePicker = useCallback(() => setPickerOpen(false), [])
  const sendAttempt = useRef<{ conversation: string; attachments: string; text: string; draftRevision: number; token: string } | null>(null)

  useEffect(() => {
    function receive(event: Event) {
      if (!(event instanceof CustomEvent) || !hasNativeBridge()) return
      const snapshot = readSnapshot(event.detail)
      if (snapshot) {
        dispatch({ type: 'snapshot', value: snapshot })
        setConnected(true)
        setConnectionError(false)
      }
    }

    function requestState() {
      const available = hasNativeBridge()
      setConnected(available)
      setConnectionError(available && !postIntent(null, { action: 'ready' }))
    }

    function resume() {
      if (document.visibilityState === 'visible') requestState()
    }

    window.addEventListener(SNAPSHOT_EVENT, receive)
    document.addEventListener('visibilitychange', resume)
    requestState()
    return () => {
      window.removeEventListener(SNAPSHOT_EVENT, receive)
      document.removeEventListener('visibilitychange', resume)
    }
  }, [])

  useEffect(() => {
    if (!pending) return
    const timeout = window.setTimeout(() => dispatch({ type: 'release', pending }), 10_000)
    return () => window.clearTimeout(timeout)
  }, [pending])

  useEffect(() => {
    const desktop = window.matchMedia('(min-width: 940px)')
    function closeOnDesktop(event: MediaQueryListEvent) { if (event.matches) setMobileOpen(false) }
    desktop.addEventListener('change', closeOnDesktop)
    return () => {
      desktop.removeEventListener('change', closeOnDesktop)
    }
  }, [])

  function request(intent: Intent) {
    const delivered = postIntent(snapshot, intent)
    if (!delivered) {
      setConnectionError(true)
      setConnected(hasNativeBridge())
    }
    return delivered
  }
  const latestRequest = useRef(request)
  latestRequest.current = request
  const pickerShown = useCallback((epoch: number) => { latestRequest.current({ action: 'characterPickerShown', payload: { epoch } }) }, [])
  const requestStayPhoto = useCallback((messageId: string, index: number, kind?: 'map') =>
    latestRequest.current({ action: 'stayPhoto', payload: { messageId, index, ...(kind ? {kind} : {}) } }), [])

  function editDraft(text: string) {
    if (!snapshot?.ready) return
    dispatch({ type: 'edit', scope: snapshot, text })
    request({ action: 'draft', payload: { text } })
  }

  function closeMobile() { setMobileOpen(false) }

  const enabled = connected && snapshot?.ready === true
  const toolsBlocked = !!(snapshot?.inlineLogin || snapshot?.websiteCard?.inputHeight || snapshot?.approvalCard ||
    snapshot?.voicePrompt || snapshot?.voiceTalk)
  const conversationKey = JSON.stringify([snapshot?.threadId, snapshot?.branchId])
  const collaborationOpen = snapshot?.singleConversation !== true && collaborationScope === conversationKey
  const attachmentKey = JSON.stringify(snapshot?.attachments?.map(attachment => attachment.id) ?? [])
  useEffect(() => {
    if (!pending) exampleQueued.current = false
  }, [pending, conversationKey])

  useEffect(() => {
    if (toolsBlocked) setComposerToolsScope(null)
  }, [toolsBlocked])

  useEffect(() => {
    const attempt = sendAttempt.current
    if (attempt && (attempt.conversation !== conversationKey || attempt.text !== draft || attempt.draftRevision !== draftRevision ||
      attempt.attachments !== attachmentKey)) sendAttempt.current = null
  }, [conversationKey, draft, draftRevision, attachmentKey])

  useEffect(() => {
    setCollaborationScope(current => current === conversationKey ? current : null)
    setWorkHistoryScope(current => current === conversationKey ? current : null)
    setComposerToolsScope(current => current === conversationKey ? current : null)
  }, [conversationKey])

  const openRequest = snapshot?.collab?.openRequest
  useEffect(() => {
    if (snapshot?.singleConversation !== true && enabled && openRequest !== undefined && openRequest > observedOpenRequest.current) {
      observedOpenRequest.current = openRequest
      setCollaborationScope(conversationKey)
      setMobileOpen(false)
    }
  }, [conversationKey, enabled, openRequest, snapshot?.singleConversation])

  function sidebarRequest(intent: Intent) {
    if (request(intent)) {
      setCollaborationScope(intent.action === 'navigate' && intent.payload.panel === 'collab' ? conversationKey : null)
      closeMobile()
    }
  }

  const focusComposer = () => document.querySelector<HTMLTextAreaElement>('textarea[aria-label="메시지"]')?.focus()

  const connectionNote = !connected ? 'Android 앱에서 대화를 열어 주세요.' : connectionError
    ? '앱에 연결하지 못했습니다. 입력을 보존하고 있습니다.' : ''
  const exampleBlocked = !snapshot?.ready || !enabled || !!pending || !!draft.trim() ||
    !!snapshot.inlineLogin || !!snapshot.voiceTalk || !!snapshot.voicePrompt || !!snapshot.attachments?.length
  const latestDraftExample = useRef<(text: string, needsFile?: boolean) => void>(() => {})
  latestDraftExample.current = (text, needsFile) => {
    if (!enabled || pending || draft.trim() || snapshot?.inlineLogin || snapshot?.voiceTalk) return
    editDraft(text)
    if (needsFile && !snapshot?.attachments?.length) request({ action: 'attach' })
  }
  const draftExample = useCallback((text: string, needsFile?: boolean) => latestDraftExample.current(text, needsFile), [])
  function sendExample(text: string) {
    if (!snapshot || exampleBlocked || exampleQueued.current) return
    exampleQueued.current = true
    if (!request({ action: 'send', payload: { text, submitToken: crypto.randomUUID() } })) {
      exampleQueued.current = false
      return
    }
    dispatch({ type: 'submit', scope: snapshot, text, kind: 'send' })
    closeMobile()
  }
  // 이 대화 from a recent row's ⋯: the same native conversation actions as before, for that row's conversation.
  function manageThread(id: string) {
    if (!snapshot?.threads.some(thread => thread.id === id)) return
    if (!snapshot.threads.some(thread => thread.id === id && thread.selected) && !request({ action: 'selectThread', payload: { id } })) return
    sidebarRequest({ action: 'manageThreads' })
  }
  // 새 대화 (drawer and character menu): back to the one conversation with the composer ready, like 기본 채팅 did.
  function startNewChat() {
    sidebarRequest({ action: 'navigate', payload: { panel: 'chat' } })
    focusComposer()
  }
  const sidebarProps: Parameters<typeof Sidebar>[0] = {
    snapshot,
    enabled,
    collaborationOpen,
    onSelect: id => sidebarRequest({ action: 'selectThread', payload: { id } }),
    onOpenOffice: () => sidebarRequest({ action: 'openOffice' }),
    onNavigate: panel => sidebarRequest({ action: 'navigate', payload: { panel } }),
    onManage: manageThread,
    onNewChat: startNewChat,
  }
  const openMenu = () => setMobileOpen(true)

  const appearance = snapshot?.character
  function setAppearance(choice: NonNullable<Snapshot['character']>) {
    const patch = appearance && characterChange(appearance, choice)
    if (patch) request({ action: 'setCharacter', payload: patch })
  }

  return (
    <NativeCharacterSetting.Provider value={appearance ? [appearance, setAppearance] : null}>
    <div className={snapshot?.singleConversation ? "workspace workspace--single" : "workspace"}>
      <aside className="desktop-sidebar"><Sidebar {...sidebarProps} /></aside>
      <MobileSidebar open={mobileOpen} onClose={closeMobile}><Sidebar {...sidebarProps} onClose={closeMobile} /></MobileSidebar>
      <div className={snapshot?.singleConversation ? 'main-column main-column--chat-design' : 'main-column'} hidden={collaborationOpen}>
        <Header key={conversationKey} snapshot={snapshot} enabled={enabled} onMenu={openMenu}
          pickerOpen={pickerOpen} onPickerOpen={openPicker} onPickerClose={closePicker} onCharacterPickerShown={pickerShown} onManage={() => request({ action: 'manageThreads' })}
          onRename={title => request({ action: 'renameThread', payload: { title } })}
          onOpenWork={() => setWorkHistoryScope(conversationKey)}
          onOpenTools={() => setComposerToolsScope(conversationKey)}
          onNewChat={startNewChat} onNavigate={panel => sidebarRequest({ action: 'navigate', payload: { panel } })} />
        <Conversation key={`conversation:${conversationKey}`} snapshot={snapshot} connected={connected} enabled={enabled}
          historyOpen={workHistoryScope === conversationKey}
          onHistoryChange={open => setWorkHistoryScope(open ? conversationKey : null)}
          onCopy={messageId => request({ action: 'copy', payload: { messageId } })}
          onPdfEmail={messageId => request({ action: 'openPdfEmail', payload: { messageId } })}
          onPage={direction => request({ action: ({ earlier: 'pageEarlier', newer: 'pageNewer', latest: 'pageLatest' } as const)[direction] })}
          onEarlierWork={runId => request({ action: 'loadEarlierWork', payload: { runId } })}
          onFiles={messageId => request({ action: 'messageFiles', payload: { messageId } })}
          onReadFullMessage={messageId => request({ action: 'readFullMessage', payload: { messageId } })}
          onStayPhoto={requestStayPhoto}
          onStopGoalWait={runId => request({ action: 'stopGoalWait', payload: { runId } })}
          onResumeGoalWait={runId => request({ action: 'resumeGoalWait', payload: { runId } })}
          onSpeak={messageId => request({ action: 'toggleAnswerSpeech', payload: { messageId } })}
          onMessageMenu={messageId => request({ action: 'messageMenu', payload: { messageId } })}
          onNavigate={panel => sidebarRequest({action:'navigate',payload:{panel}})}
          onDismissOfficeGuide={() => request({action:'dismissOfficeGuide'})}
          onOfficeCalendar={() => request({action:'requestOfficeCalendar'})}
          onReopenLogin={runId => request({ action: 'reopenOwnerLogin', payload: { runId } })}
          onGoalAnswer={(runId, text) => !pending && request({ action: 'answerGoalQuestion', payload: { runId, text } })}
          onChooseReply={(runId, index) => !pending && !draft.trim() &&
            request({ action: 'chooseReply', payload: { runId, index } })}
          onWriteOwnReply={focusComposer}
          onChangeCharacter={openPicker}
          statusActions={{
            // Each id reuses a control the app already has; open_login stays with the native login pill.
            reply: focusComposer,
            new_request: focusComposer,
            open_pc_connection: () => sidebarRequest({ action: 'navigate', payload: { panel: 'connections' } }),
            open_calendar_permission: () => sidebarRequest({ action: 'navigate', payload: { panel: 'capabilities' } }),
            open_screen_setup: () => sidebarRequest({ action: 'navigate', payload: { panel: 'privacy' } }),
            choose_model: () => document.querySelector<HTMLButtonElement>('button[aria-label="더하기 메뉴"]:not(:disabled)')?.click(),
          }}
          onSendExample={sendExample}
          onBookingPayment={(action, id) => request({ action, payload: { id } })}
          hasDraft={exampleBlocked} onDraftExample={draftExample} />
        {snapshot?.browserLoginStatus && <div className="browser-login-status" role="status">{snapshot.browserLoginStatus}</div>}
        {snapshot?.voiceTalk && snapshot.inlineLogin !== true && <VoiceTalk talk={snapshot.voiceTalk}
          onListen={() => request({ action: 'listenVoiceTalk' })} onSend={() => request({ action: 'sendVoiceTalk' })}
          onClose={() => request({ action: 'closeVoiceTalk' })} />}
        {snapshot?.inlineLogin !== true && !snapshot?.voiceTalk && <Composer key={`composer:${conversationKey}`} snapshot={snapshot} enabled={enabled} draft={draft} pending={pending !== null} connectionNote={connectionNote}
          sheetOpen={!toolsBlocked && composerToolsScope === conversationKey} onSheetChange={open => setComposerToolsScope(open ? conversationKey : null)}
          onDraft={editDraft} onSubmit={action => {
            if (!snapshot?.ready || pending) return
            if (action === 'send' && draft.trim() === '/진행' && !snapshot.attachments?.length &&
              showRunProgress(snapshot.activeRunId)) {
              editDraft('')
              return
            }
            if (action === 'steer') {
              const target = runControls(snapshot).steer
              if (!target || snapshot.attachments?.length || !request({ action, payload: { ...target, text: draft } })) return
            } else {
              const attempt = sendAttempt.current
              const sameAttempt = attempt?.text === draft && attempt.draftRevision === draftRevision &&
                attempt.conversation === conversationKey && attempt.attachments === attachmentKey
              const submitToken = sameAttempt ? attempt.token : crypto.randomUUID()
              sendAttempt.current = { text: draft, conversation: conversationKey, attachments: attachmentKey, draftRevision, token: submitToken }
              if (!request({ action, payload: { text: draft, submitToken } })) return
            }
            dispatch({ type: 'submit', scope: snapshot, text: draft, kind: action })
          }} onAttach={() => request({ action: 'attach' })}
          onSelectModel={id => request({ action: 'selectModel', payload: { id } })} onStop={() => {
            const target = runControls(snapshot).stop
            if (target) request({ action: 'stop', payload: target })
          }} onRemoveAttachment={id => request({ action: 'removeAttachment', payload: { id } })}
          onCancelPreparation={() => request({ action: 'cancelPreparation' })}
          onOpenWaitingApproval={() => request({ action: 'openWaitingApproval' })}
          onVoice={() => request({ action: snapshot?.voicePrompt === 'listening' ? 'finishVoicePrompt' : 'startVoicePrompt' })}
          onCancelVoice={() => request({ action: 'cancelVoicePrompt' })}
          onOpenTalk={snapshot?.voiceDraftEpoch !== undefined && !snapshot?.websiteCard?.inputHeight && !snapshot?.approvalCard
            ? () => request({ action: 'openVoiceTalk' }) : undefined} />}
      </div>
      {snapshot?.singleConversation !== true && <Collaboration key={`collab:${conversationKey}`} open={collaborationOpen} enabled={enabled} room={snapshot?.collab}
        onBack={() => { setCollaborationScope(null); request({action:'navigate',payload:{panel:'chat'}}) }} onMenu={openMenu}
        onRefresh={bindingEpoch => request({ action: 'collabRefresh', payload: { bindingEpoch } })}
        onSend={payload => request({ action: 'collabSend', payload })} />}
    </div>
    </NativeCharacterSetting.Provider>
  )
}
function showRunProgress(runId: string | null | undefined): boolean {
  const report = runId && document.getElementById(`work-${runId}`)
  if (!report) return false
  report.focus({ preventScroll: true })
  report.scrollIntoView?.({ block: 'nearest' })
  return true
}
