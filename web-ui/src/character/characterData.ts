// 집순이: an animal-ear hood mascot drawn like the approved 2026-11-27 concept critter() (3D clay shading).
// Choice ids, labels and palette names are unchanged so stored choices keep working.
export type CharacterVariant = 'bear' | 'cat' | 'bunny'
export type CharacterColor = 'butter' | 'peach' | 'strawberry' | 'sky' | 'matcha' | 'grey' | 'cocoa' | 'snow'
export type CharacterExpr = 'basic' | 'smile' | 'focus' | 'surprise' | 'sleepy' | 'wink'
export type CharacterState = 'none' | 'work' | 'wait' | 'done' | 'alert'
/** Faces the drawing can show. 'worried' is situation-only and never offered or stored as a user choice. */
export type CharacterFace = CharacterExpr | 'worried'
/** What the app is doing right now, chosen from real app state (useCharacterMood). */
export type CharacterSituation = 'idle' | 'greeting' | 'listening' | 'thinking' | 'working' | 'waiting' | 'confirm' | 'done' | 'blocked'

/** `name` is the owner's name for the character; older saved values have none and use DEFAULT_CHARACTER_NAME. */
export interface CharacterChoice { variant: CharacterVariant; color: CharacterColor; expr: CharacterExpr; name?: string }

/** The name used when the owner has not chosen another one. */
export const DEFAULT_CHARACTER_NAME = '집순이'
export const CHARACTER_NAME_MAX = 12
// Same rule as CharacterPreference.normalizeName in Kotlin: Hangul, Latin letters and digits, single spaces between words.
const NAME_WORD = '[A-Za-z0-9\u3131-\u318E\uAC00-\uD7A3]+'
const NAME_PATTERN = new RegExp(`^${NAME_WORD}(?: ${NAME_WORD})*$`)

/** Trims and NFC-normalizes a typed name; returns null when it is empty, longer than 12 or has other characters. */
export function normalizeCharacterName(raw: string): string | null {
  const name = raw.normalize('NFC').trim()
  if (!name || [...name].length > CHARACTER_NAME_MAX || !NAME_PATTERN.test(name)) return null
  return name
}

/** The name to show: the saved one when valid, otherwise 집순이. */
export function characterName(choice: CharacterChoice | null | undefined): string {
  const name = choice?.name
  return name !== undefined && normalizeCharacterName(name) === name ? name : DEFAULT_CHARACTER_NAME
}

export function isCharacterChoice(value: unknown): value is CharacterChoice {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return false
  const choice = value as Partial<CharacterChoice>
  return VARIANTS.some(item => item.id === choice.variant) &&
    COLORS.some(item => item.id === choice.color) && EXPR_OPTIONS.some(item => item.id === choice.expr) &&
    (choice.name === undefined || (typeof choice.name === 'string' && normalizeCharacterName(choice.name) === choice.name))
}

export const DEFAULT_CHARACTER: CharacterChoice = { variant: 'bear', color: 'butter', expr: 'basic' }

/** Facial features only (eyes, brows, mouth); shapes have no outline in the 3D clay drawing. */
export const INK = '#1D1B22'
export const CHEEK = '#FF7D93'

/** Linear blend of two #RRGGBB colors; t=0 keeps a, t=1 gives b. */
export function mixHex(a: string, b: string, t: number): string {
  const channel = (hex: string, index: number) => parseInt(hex.slice(1 + index * 2, 3 + index * 2), 16)
  return '#' + [0, 1, 2].map(index => Math.round(channel(a, index) + (channel(b, index) - channel(a, index)) * t)
    .toString(16).padStart(2, '0')).join('').toUpperCase()
}

export interface Palette { fill: string; dark: string; light: string }

export const PALETTES: Record<CharacterColor, Palette> = {
  butter: { fill: '#FFD970', dark: '#C9952A', light: '#FFF4CC' },
  peach: { fill: '#FFB797', dark: '#D9785A', light: '#FFE8DE' },
  strawberry: { fill: '#FFB5CC', dark: '#D9728F', light: '#FFE8F0' },
  sky: { fill: '#ACD5FF', dark: '#5B93CC', light: '#E6F3FF' },
  matcha: { fill: '#C4E39E', dark: '#6F9A45', light: '#EEF7E2' },
  grey: { fill: '#DCD8D2', dark: '#8C857A', light: '#F2F0EC' },
  cocoa: { fill: '#CFA484', dark: '#7E5C44', light: '#EEDFD3' },
  snow: { fill: '#FFFFFF', dark: '#8E98AB', light: '#F2F4F9' },
}

export interface ExprPaths {
  brow: string; eyeStroke: string; eyeFill: string; shine: string
  mouthStroke: string; mouthFill: string; mouthColor: string
}

/** Path for a filled ellipse centred on (cx, cy). */
function oval(cx: number, cy: number, rx: number, ry: number): string {
  return `M${cx - rx} ${cy} a${rx} ${ry} 0 1 0 ${rx * 2} 0 a${rx} ${ry} 0 1 0 ${-rx * 2} 0`
}
/** Big glossy eye from the concept: a dark oval with one white sparkle at the upper left. */
const eye = (cx: number, cy: number, rx = 8.5, ry = 11) => ({ fill: oval(cx, cy, rx, ry), shine: oval(cx - 2.6, cy - 4, 3.2, 3.2) })
const eyes = (left: { fill: string; shine: string }, right: { fill: string; shine: string }) =>
  ({ eyeFill: `${left.fill} ${right.fill}`, shine: `${left.shine} ${right.shine}` })
const arc = (x: number, y: number) => `M${x - 9} ${y + 3} Q${x} ${y - 9} ${x + 9} ${y + 3}`

export const EXPRESSIONS: Record<CharacterFace, ExprPaths> = {
  basic: { brow: '', eyeStroke: '', ...eyes(eye(80, 112), eye(120, 112)), mouthStroke: 'M94 129 Q100 134 106 129', mouthFill: '', mouthColor: 'none' },
  smile: { brow: '', eyeStroke: `${arc(80, 116)} ${arc(120, 116)}`, eyeFill: '', shine: '', mouthStroke: '', mouthFill: 'M92 128 Q100 138 108 128 Z', mouthColor: INK },
  focus: { brow: '', eyeStroke: '', ...eyes(eye(83, 108, 8, 10.5), eye(123, 108, 8, 10.5)), mouthStroke: 'M94 132 L106 130', mouthFill: '', mouthColor: 'none' },
  surprise: { brow: '', eyeStroke: '', ...eyes(eye(80, 112, 10, 12.5), eye(120, 112, 10, 12.5)), mouthStroke: '', mouthFill: 'M95 134 a5 6 0 1 0 10 0 a5 6 0 1 0 -10 0', mouthColor: INK },
  sleepy: { brow: '', eyeStroke: 'M71 116 Q80 121 89 116 M111 116 Q120 121 129 116', eyeFill: '', shine: '', mouthStroke: '', mouthFill: 'M96 132 a4 3 0 1 0 8 0 a4 3 0 1 0 -8 0', mouthColor: INK },
  wink: { brow: '', eyeStroke: arc(120, 116), ...eyes(eye(80, 112), { fill: '', shine: '' }), mouthStroke: 'M93 130 Q100 136 107 130', mouthFill: '', mouthColor: 'none' },
  worried: { brow: 'M70 98 L87 93 M130 98 L113 93', eyeStroke: '', ...eyes(eye(80, 114, 7, 9), eye(120, 114, 7, 9)), mouthStroke: 'M95 134 Q100 131 105 134', mouthFill: '', mouthColor: 'none' },
}

/** A working state shows its own face; the chosen expression applies when there is no state. */
export const STATE_EXPR: Record<Exclude<CharacterState, 'none'>, CharacterExpr> = {
  work: 'focus', wait: 'sleepy', done: 'smile', alert: 'surprise',
}

/**
 * Look for each situation: the prop layer (state), the face, and whether its motion plays once.
 * One-shot motions are CSS animations without repetition, so they do not replay while the situation lasts.
 */
export const SITUATION_LOOK: Record<CharacterSituation, { state: CharacterState; face?: CharacterFace; once: boolean }> = {
  idle: { state: 'none', once: false },
  greeting: { state: 'none', face: 'wink', once: true },
  listening: { state: 'none', face: 'basic', once: false },
  thinking: { state: 'none', face: 'focus', once: false },
  working: { state: 'work', face: 'focus', once: false },
  waiting: { state: 'wait', face: 'sleepy', once: false },
  confirm: { state: 'alert', face: 'surprise', once: true },
  done: { state: 'done', face: 'smile', once: true },
  blocked: { state: 'none', face: 'worried', once: true },
}

export const VARIANTS: { id: CharacterVariant; label: string }[] = [
  { id: 'bear', label: '곰돌이' }, { id: 'cat', label: '고양이' }, { id: 'bunny', label: '토끼' },
]
export const COLORS: { id: CharacterColor; label: string }[] = [
  { id: 'butter', label: '버터' }, { id: 'peach', label: '복숭아' }, { id: 'strawberry', label: '딸기우유' },
  { id: 'sky', label: '하늘' }, { id: 'matcha', label: '말차' }, { id: 'grey', label: '회색곰' },
  { id: 'cocoa', label: '코코아' }, { id: 'snow', label: '눈송이' },
]
export const EXPR_OPTIONS: { id: CharacterExpr; label: string }[] = [
  { id: 'basic', label: '기본' }, { id: 'smile', label: '웃음' }, { id: 'focus', label: '집중' },
  { id: 'surprise', label: '놀람' }, { id: 'sleepy', label: '졸림' }, { id: 'wink', label: '윙크' },
]

/** True when the last letter is a Hangul syllable with a final consonant (picks 이에요/예요, 과/와). */
export function endsWithConsonant(word: string): boolean {
  const code = word.trim().codePointAt(word.trim().length - 1) ?? 0
  return code >= 0xAC00 && code <= 0xD7A3 && (code - 0xAC00) % 28 !== 0
}

/** "<name>예요" or "<name>이에요" for the assistant's name. */
export function withCopula(name: string): string {
  return `${name}${endsWithConsonant(name) ? '이에요' : '예요'}`
}
