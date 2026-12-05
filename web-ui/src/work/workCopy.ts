import type { LiveWorkReport, Task } from '../bridge'
import { friendlyStep } from './workPresentation'

const internal = /^(?:모델 추론|후속 조건 검증 기록|답변 구간 저장 확인|개인 기억 검색|집합 대화 기록 조회|필요한 자료 챙기기|준비 단계|생각하는 중|생각 끝|답 쓰는 중|답 저장함)$/
const browserStep = /^(?:사이트 조작|사이트 열기|사이트 화면 확인|사이트 화면을 읽었어요|웹페이지 열기|웹페이지 읽기|웹페이지를 읽었어요)$/
const routineStatus = /\s*·\s*(?:하는 중|확인 중|확인함|완료|결과 기록)\s*$/
const activeCopy: Record<string, string> = {
  '공개 웹 검색': '관련 자료를 찾아보고 있어요.',
  '사이트 열기': '사이트를 열고 있어요.',
  '사이트 화면 확인': '페이지 내용을 확인하고 있어요.',
  '웹페이지 읽기': '페이지 내용을 확인하고 있어요.',
}

function isInternalWork(value: string): boolean {
  return internal.test(value.trim().replace(/^확인 중\s+/, '').replace(routineStatus, ''))
}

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

export function publicWorkDetail(value: string): string {
  const text = workCopy(value)
  return isInternalWork(text) ? '' : text
}

function repeatsRequest(value: string, request: string): boolean {
  const key = (text: string) => text.replace(/[\s.…!?。"'“”‘’]/g, '')
  const label = key(value.replace(/^(?:목표|사용자 요청|요청)[:：]\s*/, ''))
  const original = key(request)
  return label !== '' && (label === original || label.length >= 12 && original.startsWith(label))
}

export function workHeading(task: Task, request = ''): string {
  const label = publicWorkDetail(task.label)
  const available = [task.liveReport?.goal?.trim() ?? '', label, task.liveReport?.plan[0]?.trim() ?? '']
  return available.find(title => title && Array.from(title).length <= 36 &&
    !/[\n.!?]|(?:요|니다)$/.test(title) && !repeatsRequest(title, request) && !isInternalWork(title)) ?? '집순이 작업'
}

export function workPlanCopy(goal: string, plan: string[], request: string, heading: string): string[] {
  return planLines([goal, ...plan])
    .filter(line => !repeatsRequest(line, request) && !sameWorkCopy(line, heading))
}

export function reportLines(lines: string[]): string[] {
  const visible: string[] = []
  for (const line of lines) {
    const text = workCopy(line)
      .replace(/^(?:(\S+ · )?)(?:사이트 열기|사이트 화면 확인|사이트 조작) · 확인함$/, '$1웹사이트 확인')
    const action = text.split(' · ', 1)[0]
    if (!text || isInternalWork(text) || internal.test(action) && (action === text || / · 확인함$/.test(text)) ||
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
  const text = publicWorkDetail(detail)
  if (!name) return text ? { label: text, detail: '' } : undefined
  if (isInternalWork(name)) {
    return (state === 'failed' || state === 'unverified') && text ? { label: '필요한 정보 확인', detail: text } : undefined
  }
  const action = name.replace(routineStatus, '')
  const browser = browserStep.test(action) && state === 'verified'
  const publicLabel = state === 'running' && Object.hasOwn(activeCopy, action) ? activeCopy[action]
    : browser ? '웹사이트 확인' : state && state !== 'verified' ? action : friendlyStep(action) || action
  return {
    label: publicLabel,
    detail: sameWorkCopy(action, text) || (browser && sameWorkCopy('웹사이트 확인', text)) ? '' : text,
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
