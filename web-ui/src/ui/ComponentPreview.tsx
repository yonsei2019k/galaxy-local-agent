import { useState, type ReactNode } from 'react'
import { IconButton, LargeTitle, ListGroup, ListRow, Pill, Sheet, StatusChip, TopBar, TopBarTitle } from '.'

const noop = () => {}

function Section({ name, children }: { name: string; children: ReactNode }) {
  return <section className="zu-preview-section" data-part={name}>
    <p className="zu-preview-name">{name}</p>
    {children}
  </section>
}

/**
 * Every state of the six design 2.0 components on one page (ui-preview.html), for screenshots
 * (scripts/browser-validation/ui-components.cjs) and the component test.
 */
export function ComponentPreview({ sheetOpen: initialSheet = false }: { sheetOpen?: boolean }) {
  const [sheetOpen, setSheetOpen] = useState(initialSheet)
  return <main className="zu-page zu-preview">
    <Section name="1 TopBar">
      <TopBar leading="menu" leadingLabel="메뉴" onLeading={noop} center={<TopBarTitle>교육 영상 이수증</TopBarTitle>} />
      <TopBar leading="back" leadingLabel="뒤로" onLeading={noop} center={<TopBarTitle>보관함</TopBarTitle>}
        action={<IconButton icon="search" label="찾기" onClick={noop} />} />
      <TopBar leading="back" leadingLabel="뒤로" onLeading={noop} center={<TopBarTitle>설정</TopBarTitle>}
        action={<Pill kind="secondary" size="small" onClick={noop}>수동 설정</Pill>} />
      <TopBar leading="back" leadingLabel="뒤로" onLeading={noop} />
    </Section>

    <Section name="2 LargeTitle">
      <LargeTitle>설정</LargeTitle>
      <LargeTitle subtitle="모습 · 한 일 · 사용량">나의 집순이</LargeTitle>
    </Section>

    <Section name="3 ListRow">
      <div className="zu-groups">
        <ListGroup label="서랍">
          <ListRow clay="explore" title="할 수 있는 일" onClick={noop} />
          <ListRow clay="archive" title="보관함" onClick={noop} />
          <ListRow clay="connections" title="앱과 서비스 연결" trailing={{ value: '5개' }} onClick={noop} />
          <ListRow clay="settings" title="설정" onClick={noop} />
        </ListGroup>
        <ListGroup label="보관함">
          <ListRow clay="pdf" title="이수증_3강.pdf" secondary="어제 · 교육 영상" onClick={noop} />
          <ListRow clay="memo" title="캠핑 준비물 목록" secondary="12월 2일 · 메모" onClick={noop} />
          <ListRow clay="photo" title="가족 사진" secondary="12월 1일 · 사진" onClick={noop} />
          <ListRow clay="sheet" title="엄마 생신 선물 후보" secondary="11월 30일 · 표" />
          <ListRow clay="calendar" title="주말 일정" secondary="11월 28일 · 일정" />
          <ListRow clay="tasks" title="이수증 저장" secondary="11월 27일 · 한 일" />
          <ListRow clay="searchHistory" title="제주 숙소 찾기" secondary="11월 26일 · 검색 기록" />
          <ListRow clay="file" title="아주 긴 이름의 파일은 줄을 바꿔서 끝까지 보여 줘요_2026년_12월_정리본.txt" secondary="오늘 · 파일" />
        </ListGroup>
        <ListGroup label="상태">
          <ListRow clay="computer" title="내 컴퓨터" trailing={{ chip: { label: '연결됨', tone: 'ok' } }} />
          <ListRow clay="privacy" title="개인정보와 권한" trailing={{ chip: { label: '확인 필요', tone: 'attention' } }} onClick={noop} />
          <ListRow clay="bell" title="알림" trailing={{ chip: { label: '꺼짐', tone: 'neutral' } }} onClick={noop} />
          <ListRow clay="update" title="업데이트" trailing={{ value: '0.2.85' }} />
          <ListRow clay="voice" title="음성" secondary="지금은 쓸 수 없어요" disabled onClick={noop} />
          <ListRow title="아이콘 없는 줄" secondary="보조 글" />
        </ListGroup>
      </div>
    </Section>

    <Section name="4 StatusChip">
      <div className="zu-preview-row">
        <StatusChip label="연결됨" tone="ok" />
        <StatusChip label="확인 필요" tone="attention" />
        <StatusChip label="연결 안 됨" />
      </div>
    </Section>

    <Section name="5 Pill">
      <div className="zu-preview-row">
        <Pill onClick={noop}>저장</Pill>
        <Pill kind="secondary" onClick={noop}>취소</Pill>
        <Pill icon="plus" onClick={noop}>새 대화</Pill>
        <Pill kind="secondary" icon="copy" onClick={noop}>복사</Pill>
      </div>
      <div className="zu-preview-row">
        <Pill size="small" onClick={noop}>열기</Pill>
        <Pill kind="secondary" size="small" onClick={noop}>접기</Pill>
        <Pill disabled onClick={noop}>보내기</Pill>
        <Pill kind="secondary" disabled onClick={noop}>멈추기</Pill>
      </div>
      <ListGroup label="묶음 안의 보조 알약">
        <ListRow clay="account" title="Google 계정" secondary="서비스별 권한" />
        <li className="zu-preview-inline"><Pill kind="secondary" size="small" onClick={noop}>권한 확인</Pill></li>
      </ListGroup>
      <Pill fullWidth onClick={() => setSheetOpen(true)}>아래 시트 열기</Pill>
    </Section>

    <Section name="6 Sheet">
      <p className="zu-preview-note">위의 검은 알약을 누르면 열려요.</p>
    </Section>

    <Sheet open={sheetOpen} title="집순이" onClose={() => setSheetOpen(false)}
      footer={<Pill kind="secondary" fullWidth onClick={() => setSheetOpen(false)}>모습·이름 바꾸기</Pill>}>
      <ListRow clay="newChat" title="새 대화" onClick={noop} />
      <ListRow clay="running" title="진행 중인 작업" trailing={{ chip: { label: '2개', tone: 'attention' } }} onClick={noop} />
      <ListRow clay="conversation" title="이 대화" secondary="이름 바꾸기, 지우기, 내보내기" onClick={noop} />
      <ListRow clay="me" title="나의 집순이" onClick={noop} />
    </Sheet>
  </main>
}
