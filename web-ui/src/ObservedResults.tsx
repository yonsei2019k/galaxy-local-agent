import { Icon, type IconName } from './Icon'
import { Clay } from './icons/Clay'
import type { ObservedResultCard, ResultKind } from './bridge'

const presentations = {
  calendar: { title: '일정', icon: 'calendar' },
  free_time: { title: '계산한 빈 시간', icon: 'calendar' },
  contacts: { title: '연락처', icon: 'group' },
  clock: { title: '지금 시각', icon: 'clock' },
  web: { title: '웹에서 찾은 자료', icon: 'search' },
  shopping: { title: '상품 검색 결과', icon: 'search' },
  youtube: { title: '유튜브 검색 결과', icon: 'search' },
  reminders: { title: '알림 목록', icon: 'clock' },
  note: { title: '메모 읽기', icon: 'file' },
  storage: { title: '저장 공간', icon: 'folder' },
} satisfies Record<ResultKind, { title: string; icon: IconName }>

export function ObservedResults({ card }: { card: ObservedResultCard }) {
  const { title, icon } = presentations[card.kind]
  return <section className={`execution-report observed-results observed-results--${card.kind}`} aria-label={title}>
    <span className="execution-report-face" aria-hidden="true">
      {icon === 'calendar' ? <Clay name="calendar" className="observed-result-icon" />
        : <Icon name={icon} className="observed-result-icon" />}
    </span>
    <strong>{title}</strong>
    <ul>{card.rows.map((row, index) => <li key={index}>
      {row.group && row.group !== card.rows[index - 1]?.group && <span className="observed-date">{row.group}</span>}
      <strong dir="auto">{row.title}</strong>
      {row.detail && <span className="observed-detail" dir="auto">{row.detail}</span>}
      {row.excerpt && card.kind !== 'web' && <p className="observed-excerpt" dir="auto">{row.excerpt}</p>}
      {row.link && <a className="observed-link" href={row.link} rel="noreferrer noopener" referrerPolicy="no-referrer">
        원본 열기
      </a>}
      {row.excerpt && card.kind === 'web' && <details className="observed-source">
          <summary>본문 발췌 보기</summary>
          <p className="observed-excerpt" dir="auto">{row.excerpt}</p>
        </details>}
    </li>)}</ul>
    {card.partial && <p className="observed-detail">{card.kind === 'web' ? '자료 일부 표시' : '일부 결과'}</p>}
  </section>
}
