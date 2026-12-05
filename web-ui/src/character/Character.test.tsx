import { act } from 'react'
import { createRoot } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { Character, DEFAULT_CHARACTER_NAME } from './Character'
import { CharacterPicker } from './CharacterPicker'
import { CHARACTER_SIZE, COMPACT_HEIGHT_MAX, useEmptyStateCharacterSize } from './characterSizes'
import {
  COLORS, DEFAULT_CHARACTER, EXPR_OPTIONS, INK, SITUATION_LOOK, characterName, isCharacterChoice, mixHex, normalizeCharacterName, withCopula,
  type CharacterChoice, type CharacterSituation,
} from './characterData'
import { STORAGE_KEY, useCharacter, resetCharacterStoreForTest } from './useCharacter'

;(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true

let host: HTMLDivElement
let root: ReturnType<typeof createRoot>
beforeEach(() => {
  localStorage.clear()
  resetCharacterStoreForTest()
  host = document.createElement('div')
  document.body.append(host)
  root = createRoot(host)
})
afterEach(() => {
  act(() => root.unmount())
  host.remove()
  vi.restoreAllMocks()
})

function Probe({ log }: { log: { value?: CharacterChoice; set?: (c: CharacterChoice) => void } }) {
  const [choice, setChoice] = useCharacter()
  log.value = choice
  log.set = setChoice
  return null
}

describe('Character', () => {
  it('rendersEachVariantEarsAndDefaults', () => {
    const layers = ['ears-bear', 'ears-cat', 'ears-bunny']
    for (const variant of ['bear', 'cat', 'bunny'] as const) {
      act(() => root.render(<Character choice={{ ...DEFAULT_CHARACTER, variant }} size={80} />))
      for (const layer of layers) {
        const count = host.querySelectorAll(`[data-layer="${layer}"]`).length
        expect(count).toBe(layer === `ears-${variant}` ? 1 : 0)
      }
    }
    expect(DEFAULT_CHARACTER).toEqual({ variant: 'bear', color: 'butter', expr: 'basic' })
    act(() => root.render(<Character choice={DEFAULT_CHARACTER} size={80} />))
    expect(host.querySelector('[data-layer="ears-bear"]')).not.toBeNull()
    expect(host.querySelector('[role="img"]')?.getAttribute('aria-label')).toBe('집순이')
    act(() => root.render(<Character choice={DEFAULT_CHARACTER} size={24} decorative />))
    expect(host.querySelector('[role="img"]')).toBeNull()
    expect(host.querySelector('.character')?.getAttribute('aria-hidden')).toBe('true')
  })

  it('stateOverridesExpression', () => {
    act(() => root.render(<Character choice={DEFAULT_CHARACTER} state="wait" size={80} />))
    expect(host.querySelector('[data-expr="sleepy"]')).not.toBeNull()
    expect(host.querySelector('[data-layer="prop-wait"]')).not.toBeNull()
    expect(host.querySelector('[data-layer="zz"]')).not.toBeNull()
    expect(host.querySelector('.character--state-wait')).not.toBeNull()
  })

  it('drawsShapesWithoutDarkOutlines', () => {
    for (const state of ['none', 'work', 'wait', 'done', 'alert'] as const) {
      for (const variant of ['bear', 'cat', 'bunny'] as const) {
        act(() => root.render(<Character choice={{ ...DEFAULT_CHARACTER, variant }} state={state} size={80} />))
        // Only facial features (inside the expression layer) may use the ink color as a stroke.
        const outlined = [...host.querySelectorAll('[stroke]')]
          .filter(element => element.getAttribute('stroke')?.toUpperCase() === INK.toUpperCase())
          .filter(element => !element.closest('[data-layer="expr"]'))
        expect(outlined, `${variant}/${state}`).toHaveLength(0)
      }
    }
    expect(host.querySelector('[data-layer="ground-shadow"]')).not.toBeNull()
    expect(host.querySelector('[data-layer="gloss"]')).not.toBeNull()
    expect(host.querySelector('[data-layer="drawstrings"]')).not.toBeNull()
    expect(host.querySelector('[data-layer="face"]')).not.toBeNull()
    // The mascot is not drawn as a person: no hair or skin layers.
    expect(host.querySelector('[data-layer="hair"]')).toBeNull()
    expect(mixHex('#000000', '#FFFFFF', 0.5)).toBe('#808080')
  })

  it('givesEachInstanceItsOwnGradientIds', () => {
    act(() => root.render(<><Character choice={DEFAULT_CHARACTER} size={80} /><Character choice={DEFAULT_CHARACTER} size={80} /></>))
    const ids = [...host.querySelectorAll('defs [id]')].map(element => element.id)
    expect(new Set(ids).size).toBe(ids.length)
    const [first, second] = host.querySelectorAll('svg.character')
    const firstIds = new Set([...first.querySelectorAll('defs [id]')].map(element => element.id))
    for (const element of second.querySelectorAll('[fill^="url(#"], [filter^="url(#"]')) {
      const ref = (element.getAttribute('fill') ?? element.getAttribute('filter'))!.slice(5, -1)
      expect(firstIds.has(ref)).toBe(false)
      expect(second.querySelector(`[id="${ref}"]`)).not.toBeNull()
    }
  })

  it('skipsBlurFiltersAtSmallSizes', () => {
    act(() => root.render(<Character choice={DEFAULT_CHARACTER} size={CHARACTER_SIZE.header} decorative situation="idle" />))
    expect(host.querySelector('filter')).toBeNull()
    expect(host.querySelector('[filter]')).toBeNull()
    expect(host.querySelector('.character')?.getAttribute('data-filtered')).toBe('false')
    expect(host.querySelector('.character--full-motion')).toBeNull()
    act(() => root.render(<Character choice={DEFAULT_CHARACTER} size={64} />))
    expect(host.querySelector('filter')).not.toBeNull()
    expect(host.querySelectorAll('[filter]').length).toBeGreaterThan(0)
  })

  it('glazesEveryVariantAndColorInsideTheHood', () => {
    vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener() {}, removeEventListener() {} }))
    for (const variant of ['bear', 'cat', 'bunny'] as const) {
      for (const color of COLORS.map(item => item.id)) {
        act(() => root.render(<Character choice={{ variant, color, expr: 'basic' }} size={120} />))
        const coat = host.querySelector('[data-layer="coat"]')!
        const clipId = coat.getAttribute('clip-path')!.slice(5, -1)
        expect(host.querySelector(`clipPath[id="${clipId}"] path`), `${variant}/${color}`).not.toBeNull()
        const coatFill = coat.querySelector(':scope > path')!.getAttribute('fill')!.slice(5, -1)
        const stops = [...host.querySelectorAll(`[id="${coatFill}"] stop`)]
        expect(stops[0].getAttribute('stop-color')).toBe('#FFFFFF')
        expect(stops.at(-1)!.getAttribute('stop-opacity')).toBe('0')
        expect(Number(stops.at(-1)!.getAttribute('offset'))).toBeLessThanOrEqual(.36)
        expect(coat.querySelector('[data-layer="rim-light"]')).not.toBeNull()
        expect(coat.querySelector('[data-layer="sweep"]')).not.toBeNull()
        for (const layer of ['specular', 'specular-soft', 'glint']) {
          expect(host.querySelector(`[data-layer="gloss"] [data-layer="${layer}"]`), `${variant}/${color}/${layer}`).not.toBeNull()
        }
      }
    }
    vi.unstubAllGlobals()
  })

  it('dropsTheSweepAndBlurOnSmallOrReducedFigures', () => {
    vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener() {}, removeEventListener() {} }))
    act(() => root.render(<Character choice={DEFAULT_CHARACTER} size={32} decorative />))
    expect(host.querySelector('[data-layer="sweep"]')).toBeNull()
    expect(host.querySelector('[data-layer="specular-soft"]')).toBeNull()
    expect(host.querySelector('[data-layer="specular"]')).not.toBeNull()
    expect(host.querySelector('[data-layer="rim-light"]')).not.toBeNull()
    expect(host.querySelector('[filter]')).toBeNull()
    vi.stubGlobal('matchMedia', () => ({ matches: true, addEventListener() {}, removeEventListener() {} }))
    act(() => root.render(<Character choice={DEFAULT_CHARACTER} size={200} />))
    // Reduced motion keeps the still glaze; character.css only shows the sweep on animated figures.
    expect(host.querySelector('.character')?.getAttribute('data-animated')).toBe('false')
    expect(host.querySelector('[data-layer="sweep"]')?.getAttribute('class')).toBe('character-sweep')
    expect(host.querySelector('[data-layer="coat"]')).not.toBeNull()
    vi.unstubAllGlobals()
  })

  it('labelsTheFigureWithTheDisplayName', () => {
    act(() => root.render(<Character choice={DEFAULT_CHARACTER} size={80} name="콩이" />))
    expect(host.querySelector('[role="img"]')?.getAttribute('aria-label')).toBe('콩이')
    act(() => root.render(<Character choice={DEFAULT_CHARACTER} size={80} name="  " />))
    expect(host.querySelector('[role="img"]')?.getAttribute('aria-label')).toBe(DEFAULT_CHARACTER_NAME)
    expect(DEFAULT_CHARACTER_NAME).toBe('집순이')
  })

  it('usesTheSharedSizesAndTheShortScreenEmptyState', () => {
    expect(CHARACTER_SIZE).toEqual({ header: 44, emptyState: 168, emptyStateCompact: 132, workCard: 44, drawerCard: 40, characterMenu: 88, myCharacter: 200 })
    const queries: string[] = []
    let compact = false
    vi.stubGlobal('matchMedia', (query: string) => {
      queries.push(query)
      return { matches: query.includes('max-height') && compact, addEventListener() {}, removeEventListener() {} }
    })
    const log: { size?: number } = {}
    function Hero() { log.size = useEmptyStateCharacterSize(); return null }
    act(() => root.render(<Hero />))
    expect(log.size).toBe(168)
    expect(queries).toContain(`(max-height: ${COMPACT_HEIGHT_MAX}px)`)
    act(() => root.unmount())
    root = createRoot(host)
    compact = true
    act(() => root.render(<Hero />))
    expect(log.size).toBe(132)
    vi.unstubAllGlobals()
  })

  it('storageFailureFallsBackToDefault', () => {
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => { throw new Error('denied') })
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new Error('quota') })
    const log: { value?: CharacterChoice; set?: (c: CharacterChoice) => void } = {}
    act(() => root.render(<Probe log={log} />))
    expect(log.value).toEqual(DEFAULT_CHARACTER)
    act(() => log.set!({ variant: 'cat', color: 'sky', expr: 'smile' }))
    expect(log.value?.variant).toBe('cat')
  })

  it('rejectsUnknownStoredValues', () => {
    localStorage.setItem(STORAGE_KEY, '{"variant":"dog","color":"butter","expr":"basic"}')
    const log: { value?: CharacterChoice } = {}
    act(() => root.render(<Probe log={log} />))
    expect(log.value).toEqual(DEFAULT_CHARACTER)
  })

  it('pickerChangesAndPersists', () => {
    const seen: CharacterChoice[] = []
    function Harness() {
      const [choice, setChoice] = useCharacter()
      return <CharacterPicker open value={choice} onChange={next => { seen.push(next); setChoice(next) }} onClose={() => {}} />
    }
    act(() => root.render(<Harness />))
    const press = (name: string) => {
      const button = [...host.querySelectorAll('button')].find(b => b.textContent?.includes(name))
      expect(button, name).toBeTruthy()
      act(() => button!.click())
    }
    press('고양이')
    press('하늘')
    expect(seen[0]).toMatchObject({ variant: 'cat' })
    expect(seen[1]).toEqual({ variant: 'cat', color: 'sky', expr: 'basic' })
    expect(JSON.parse(localStorage.getItem(STORAGE_KEY)!)).toEqual({ variant: 'cat', color: 'sky', expr: 'basic' })
    const pressed = [...host.querySelectorAll('button[aria-pressed="true"]')].map(b => b.textContent)
    expect(pressed.join('|')).toContain('고양이')
    expect(pressed.join('|')).toContain('하늘')
  })

  it('shares one choice across hooks', () => {
    const a: { value?: CharacterChoice; set?: (c: CharacterChoice) => void } = {}
    const b: { value?: CharacterChoice } = {}
    act(() => root.render(<><Probe log={a} /><Probe log={b} /></>))
    act(() => a.set!({ variant: 'bunny', color: 'cocoa', expr: 'wink' }))
    expect(b.value).toEqual({ variant: 'bunny', color: 'cocoa', expr: 'wink' })
  })
})

describe('Character situations', () => {
  const situations = Object.keys(SITUATION_LOOK) as CharacterSituation[]

  it('marksEachSituationWithItsFacePropsAndLayers', () => {
    const expected: Record<CharacterSituation, [string, string | null]> = {
      idle: ['wink', null], greeting: ['wink', null], listening: ['basic', null], thinking: ['focus', 'think-dots'],
      working: ['focus', 'prop-work'], waiting: ['sleepy', 'prop-wait'], confirm: ['surprise', 'prop-alert'],
      done: ['smile', 'sparkles'], blocked: ['worried', null],
    }
    for (const situation of situations) {
      act(() => root.render(<Character choice={{ ...DEFAULT_CHARACTER, expr: 'wink' }} situation={situation} size={120} />))
      const svg = host.querySelector('svg.character')!
      expect(svg.getAttribute('data-situation')).toBe(situation)
      expect(svg.classList.contains(`character--sit-${situation}`)).toBe(true)
      expect(svg.getAttribute('data-once')).toBe(String(SITUATION_LOOK[situation].once))
      const [face, layer] = expected[situation]
      expect(host.querySelector('[data-expr]')?.getAttribute('data-expr'), situation).toBe(face)
      if (layer) expect(host.querySelector(`[data-layer="${layer}"]`), situation).not.toBeNull()
      for (const name of ['pose', 'ears', 'gaze']) expect(host.querySelector(`[data-layer="${name}"]`)).not.toBeNull()
    }
    expect(situations.filter(situation => SITUATION_LOOK[situation].once).sort()).toEqual(['blocked', 'confirm', 'done', 'greeting'])
  })

  it('keepsTheWorriedFaceOutOfTheUserChoices', () => {
    expect(EXPR_OPTIONS.map(option => option.id)).not.toContain('worried')
    expect(isCharacterChoice({ variant: 'bear', color: 'butter', expr: 'worried' })).toBe(false)
  })

  it('validatesTheOwnerNameLikeTheHost', () => {
    expect(normalizeCharacterName('  콩이 2호 ')).toBe('콩이 2호')
    expect(normalizeCharacterName('Momo')).toBe('Momo')
    expect(normalizeCharacterName('가'.repeat(12))).toBe('가'.repeat(12))
    // NFC: decomposed jamo become the composed syllable.
    expect(normalizeCharacterName('가')).toBe('가')
    for (const bad of ['', '   ', '가'.repeat(13), '콩\n이', '콩\u0007이', '"콩이"', "콩'이", '콩이🐻', '콩  이', '콩_이', 'ＡＢ'])
      expect(normalizeCharacterName(bad), JSON.stringify(bad)).toBeNull()
    expect(characterName(DEFAULT_CHARACTER)).toBe('집순이')
    expect(characterName({ ...DEFAULT_CHARACTER, name: '모모' })).toBe('모모')
    expect(characterName({ ...DEFAULT_CHARACTER, name: '콩이🐻' })).toBe('집순이')
    expect(isCharacterChoice({ ...DEFAULT_CHARACTER, name: '모모' })).toBe(true)
    expect(isCharacterChoice({ ...DEFAULT_CHARACTER, name: ' 모모' })).toBe(false)
    expect(withCopula('집순이')).toBe('집순이예요')
    expect(withCopula('콩군')).toBe('콩군이에요')
  })

  it('showsAStaticPoseUnderReducedMotion', () => {
    vi.stubGlobal('matchMedia', () => ({ matches: true }))
    act(() => root.render(<Character choice={DEFAULT_CHARACTER} situation="done" size={120} />))
    const svg = host.querySelector('svg.character')!
    expect(svg.getAttribute('data-animated')).toBe('false')
    expect(svg.getAttribute('data-situation')).toBe('done')
    vi.unstubAllGlobals()
  })
})
