import './composer-sheet.css'
import { StickerText } from './icons/Sticker'
import type { Snapshot } from './bridge'
import { ListRow, Pill, Sheet } from './ui'

/**
 * The composer "+" menu on the shared Sheet: one row to attach a file (clay icon), then the answer modes as radio
 * rows in the same grey group. The choices and what they send are unchanged.
 */
export function ComposerSheet({ open, enabled, snapshot, activeLabel, onAttach, onSelectModel, onClose }: {
  open: boolean
  enabled: boolean
  snapshot: Snapshot | null
  /** Name of the model of the run in progress, shown read-only. */
  activeLabel?: string
  onAttach(): void
  onSelectModel(id: string): void
  onClose(): void
}) {
  const models = snapshot?.models ?? []
  const selectedLabel = snapshot?.modelLabel || models.find(model => model.id === snapshot?.modelId)?.label || '답변 방식'
  return <Sheet open={open} onClose={onClose} label="더하기 메뉴" className="composer-sheet"
    footer={<>
      <fieldset className="model-choices" disabled={!enabled || models.length === 0}>
        <legend>답변 방식</legend>
        {models.length === 0 && <p className="active-model-note">선택할 수 있는 답변 방식이 없어요</p>}
        {models.length > 0 && <div className="zu-group-rows model-choice-rows">
          {models.map(model => <label key={model.id} className="zu-row model-choice">
            <span className="zu-row-text"><span className="zu-row-title">
              <StickerText text={model.id === snapshot?.modelId ? selectedLabel : model.label} />
            </span></span>
            <input type="radio" name="answer-model" value={model.id} checked={model.id === snapshot?.modelId}
              onChange={() => onSelectModel(model.id)} />
          </label>)}
        </div>}
      </fieldset>
      {activeLabel && <p className="active-model-note">실행 중: {activeLabel}</p>}
      <Pill kind="secondary" fullWidth onClick={onClose}>닫기</Pill>
    </>}>
    <ListRow clay="attach" title="파일 첨부" trailing="none" disabled={!enabled} onClick={() => { onClose(); onAttach() }} />
  </Sheet>
}
