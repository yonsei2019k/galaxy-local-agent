import type { LiveWorkReport } from '../bridge'
import { friendlyStep } from './workPresentation'

const internal = /^(?:모델 추론|후속 조건 검증 기록|답변 구간 저장 확인|개인 기억 검색|집합 대화 기록 조회|필요한 자료 챙기기|준비 단계|생각하는 중|생각 끝|답 쓰는 중|답 저장함)$/
const browserStep = /^(?:사이트 조작|사이트 열기|사이트 화면 확인|사이트 화면을 읽었어요|웹페이지 열기|웹페이지 읽기|웹페이지를 읽었어요)$/

export function sameWorkCopy(a: string, b: string): boolean {
  const key = (value: string) => value.trim().replace(/[.!?。]+$/, '').replace(/\s+/g, ' ')
  return key(a) === key(b)
}

export function workCopy(value: string): string {
  return value.trim()
    .replace(/ · 실행 결과 기록$/, '')
    .replace(/^페이지 없음(?: \(404\))?$/, '페이지를 찾지 못했어요')
    .replace(/^페이지에서 접근을 거절함(?: \(403\))?$/, '사이트에서 접근을 허용하지 않았어요')
    .replace(/^이전 작업 상태를 확인할 수 없어 답을 받아 이어가기 어려움$/, '어디까지 진행했는지 확인하지 못했어요')
    .replace(/^마지막 작업 결과부터 확인$/, '마지막으로 확인한 내용을 먼저 봐 주세요')
    .replace(/^답 기다리는 중$/, '답변 대기')
}

export function reportLines(lines: string[]): string[] {
  const visible: string[] = []
  for (const line of lines) {
    const text = workCopy(line)
      .replace(/^(?:(\S+ · )?)(?:사이트 열기|사이트 화면 확인|사이트 조작) · 확인함$/, '$1웹사이트 확인')
    const action = text.split(' · ', 1)[0]
    if (!text || internal.test(action) && (action === text || / · 확인함$/.test(text)) ||
      visible.some(previous => sameWorkCopy(previous, text))) continue
    visible.push(text)
  }
  return visible
}

export function planLines(lines: string[]): string[] {
  return reportLines(lines.flatMap(line => line.split(/\r?\n/).map(part =>
    part.trim().replace(/^(?:[-•*]|\d+[.)])\s+/, '').replace(/^지킬 조건[:：]\s*/, ''),
  ))).filter(line => !/^(?:작업 계획|이렇게 할게요|답변 검증|계획)[:：]?$/.test(line)
    && !/^(?:답변 검증[:：]|현재 재조회 관측값을 보존하고 모델에 )/.test(line))
}

export function workUpdate(label: string, detail: string, state?: LiveWorkReport['updates'][number]['state']) {
  const name = workCopy(label)
  const text = workCopy(detail)
  if (!name) return text ? { label: text, detail: '' } : undefined
  if (internal.test(name) && (!state || state === 'verified' || state === 'running')) return undefined
  const browser = browserStep.test(name) && (!state || state === 'verified')
  return {
    label: browser ? '웹사이트 확인' : friendlyStep(name) || name,
    detail: sameWorkCopy(name, text) || (browser && sameWorkCopy('웹사이트 확인', text)) ? '' : text,
  }
}

export function workUpdates(updates: LiveWorkReport['updates']): LiveWorkReport['updates'] {
  const rows = new Map<string, LiveWorkReport['updates'][number]>()
  for (const update of updates) {
    const copy = workUpdate(update.label, update.detail, update.state)
    if (!copy) continue
    const key = JSON.stringify([copy.label, copy.detail, update.state])
    rows.delete(key)
    rows.set(key, { ...update, ...copy })
  }
  return [...rows.values()]
}
