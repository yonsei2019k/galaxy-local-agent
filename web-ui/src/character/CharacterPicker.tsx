import { useId, useLayoutEffect, useRef, useState } from 'react'
import './character.css'
import '../sheet.css'
import { Character } from './Character'
import {
  CHARACTER_NAME_MAX, COLORS, DEFAULT_CHARACTER_NAME, EXPR_OPTIONS, PALETTES, VARIANTS, characterName, normalizeCharacterName,
  type CharacterChoice,
} from './characterData'

export function CharacterPicker({ open, value, onChange, onClose }: {
  open: boolean
  value: CharacterChoice
  onChange(next: CharacterChoice): void
  onClose(): void
}) {
  const dialog = useRef<HTMLDialogElement>(null)
  const [wiggle, setWiggle] = useState(0)
  const saved = characterName(value)
  // The typed name stays a draft until it is valid and saved (Enter, 저장 or closing the sheet).
  const [draft, setDraft] = useState<string | null>(null)
  const nameId = useId()
  const typed = draft ?? saved
  const valid = normalizeCharacterName(typed)
  const invalid = typed.trim() !== '' && valid === null
  const preview = valid ?? saved
  function saveName() {
    if (valid && valid !== saved) onChange({ ...value, name: valid })
    setDraft(null)
  }
  function close() {
    saveName()
    onClose()
  }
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

  return <dialog ref={dialog} className="sheet sheet--motion character-sheet" aria-label={`${saved} 모습·이름 바꾸기`}
    onClose={close} onClick={event => { if (event.target === event.currentTarget) close() }}>
    {open && <div className="sheet-body">
      <form className="character-name" aria-label="이름" onSubmit={event => { event.preventDefault(); saveName() }}>
        <label htmlFor={nameId}>이름</label>
        <div className="character-name-row">
          <input id={nameId} value={typed} placeholder={DEFAULT_CHARACTER_NAME} maxLength={CHARACTER_NAME_MAX + 4} autoComplete="off"
            aria-invalid={invalid || undefined} aria-describedby={`${nameId}-hint`}
            onChange={event => setDraft(event.currentTarget.value)} />
          <button type="submit" className="choice" disabled={!valid || valid === saved}>저장</button>
        </div>
        <p id={`${nameId}-hint`} className={invalid ? 'character-name-hint character-name-hint--error' : 'character-name-hint'}>
          {invalid ? '한글, 영문, 숫자로 12자까지 쓸 수 있어요.' : '한글, 영문, 숫자로 12자까지'}
        </p>
      </form>
      <button type="button" className="character-preview" aria-label={`${preview} 귀 흔들기`} onClick={() => setWiggle(value => value + 1)}>
        <Character choice={value} size={160} wiggle={wiggle} decorative />
        <span className="character-name-preview">{preview}</span>
      </button>
      <section aria-label="모양">
        <h2>모양</h2>
        <div className="choice-row">
          {VARIANTS.map(item => <button key={item.id} type="button" className="choice" aria-pressed={value.variant === item.id}
            onClick={() => onChange({ ...value, variant: item.id })}>{item.label}</button>)}
        </div>
      </section>
      <section aria-label="색">
        <h2>색</h2>
        <div className="choice-row choice-row--wrap">
          {COLORS.map(item => <button key={item.id} type="button" className="choice" aria-pressed={value.color === item.id}
            onClick={() => onChange({ ...value, color: item.id })}>
            <span className="swatch" aria-hidden="true" style={{ background: PALETTES[item.id].fill, borderColor: PALETTES[item.id].dark }} />
            {item.label}
          </button>)}
        </div>
      </section>
      <section aria-label="표정">
        <h2>표정</h2>
        <div className="choice-row choice-row--wrap">
          {EXPR_OPTIONS.map(item => <button key={item.id} type="button" className="choice" aria-pressed={value.expr === item.id}
            onClick={() => onChange({ ...value, expr: item.id })}>{item.label}</button>)}
        </div>
      </section>
      <button type="button" className="sheet-close" onClick={close}>닫기</button>
    </div>}
  </dialog>
}
