import './ui.css'

/** 2. Large title: 28/900 heading with optional secondary text. Same as ZipLargeTitle in Compose. */
export function LargeTitle({ children, subtitle }: { children: string; subtitle?: string }) {
  return <div className="zu-largetitle">
    <h1>{children}</h1>
    {subtitle && <p>{subtitle}</p>}
  </div>
}
