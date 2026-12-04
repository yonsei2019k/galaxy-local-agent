import './ui.css'

export type StatusTone = 'ok' | 'attention' | 'neutral'

/** 4. Status chip: a few plain words in a soft pill. Same as ZipStatusChip in Compose. */
export function StatusChip({ label, tone = 'neutral' }: { label: string; tone?: StatusTone }) {
  return <span className={`zu-chip zu-chip--${tone}`} data-tone={tone}>{label}</span>
}
