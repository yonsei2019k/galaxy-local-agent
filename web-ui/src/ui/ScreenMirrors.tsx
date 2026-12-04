import type { ReactNode } from 'react'
import { Character } from '../character/Character'
import { DEFAULT_CHARACTER } from '../character/characterData'
import { CHARACTER_SIZE } from '../character/characterSizes'
import { quickJobs } from '../QuickJobs'
import { IconButton, LargeTitle, ListGroup, ListRow, Pill, StatusChip, TopBar, TopBarTitle } from '.'

const noop = () => {}

/**
 * Web mirrors of the native design 2.0 screens (보관함, 할 수 있는 일, 설정, 개인정보와 권한, 나의 집순이), drawn with
 * the same six shared components, the same rows, words and clay icons as the Compose code in MainActivity.kt,
 * ConversationHistoryPanel.kt, OfficeCapabilityShelf.kt and MyCharacterPage.kt. They exist only for the concept
 * comparison and the harness (ui-preview.html?screen=...). They are not device photos: the phone still needs its own.
 */
export type MirrorScreen = 'archive' | 'capabilities' | 'settings' | 'privacy' | 'me'
export const mirrorScreens: MirrorScreen[] = ['archive', 'capabilities', 'settings', 'privacy', 'me']

function Page({ title, back, action, children }: { title?: string; back: string; action?: ReactNode; children: ReactNode }) {
  return <main className="zu-page zu-mirror" data-mirror>
    <TopBar leading="back" leadingLabel={back} onLeading={noop} center={title ? <TopBarTitle>{title}</TopBarTitle> : undefined} action={action} />
    <div className="zu-mirror-body">{children}</div>
  </main>
}

function Segments({ labels }: { labels: string[] }) {
  return <div className="zu-mirror-segments" role="group" aria-label="종류">
    {labels.map((label, i) => <button key={label} type="button" className="zu-mirror-segment" aria-pressed={i === 0}>{label}</button>)}
  </div>
}

function Archive() {
  return <Page back="대화로 돌아가기" action={<IconButton icon="search" label="보관함 검색" onClick={noop} />}>
    <LargeTitle>보관함</LargeTitle>
    <Segments labels={['전체', '파일', '사진', '대화']} />
    <StatusChip label="기록 6개 · 6개 표시" />
    <ListGroup>
      <ListRow clay="pdf" title="이수증_3강.pdf" secondary="2026.12.04 21:10 · 집순이" onClick={noop} />
      <ListRow clay="sheet" title="엄마 생신 선물 후보" secondary="2026.12.02 18:42 · 집순이" onClick={noop} />
      <ListRow clay="photo" title="이미지 1개" secondary="2026.12.01 11:05 · 집순이" onClick={noop} />
      <ListRow clay="file" title="캠핑 준비물 목록" secondary="2026.11.30 09:12 · 집순이" onClick={noop} />
      <ListRow clay="conversation" title="주말 일정 정리해 줘" secondary="2026.11.28 08:01 · 나" onClick={noop} />
      <ListRow clay="conversation" title="토요일 오전에 장보기, 오후에 영화가 있어요." secondary="2026.11.28 08:01 · 집순이" onClick={noop} />
    </ListGroup>
    <ListGroup>
      <ListRow clay="archive" title="대화 파일로 저장" secondary="검색 범위의 기록을 파일로 저장해요." onClick={noop} />
    </ListGroup>
  </Page>
}

function Capabilities() {
  return <Page back="대화로 돌아가기">
    <LargeTitle>할 수 있는 일</LargeTitle>
    <input className="zu-mirror-field" placeholder="이름이나 하고 싶은 일 검색" aria-label="검색" />
    <ListGroup label="자주 맡는 알바">
      {quickJobs.map(job => <ListRow key={job.label} clay={job.clay} title={job.label} onClick={noop} />)}
    </ListGroup>
    <ListGroup label="해볼 일">
      <ListRow clay="calendar" title="휴대폰 일정 확인" secondary="채팅에 예시 넣기" onClick={noop} />
      <ListRow clay="explore" title="웹에서 자료 찾기" secondary="채팅에 예시 넣기" onClick={noop} />
      <ListRow clay="sheet" title="상품과 가격 비교" secondary="채팅에 예시 넣기" onClick={noop} />
      <ListRow clay="memo" title="메모 저장" secondary="채팅에 예시 넣기" onClick={noop} />
      <ListRow clay="image" title="이미지 만들기" secondary="이미지 작업실 열기" onClick={noop} />
    </ListGroup>
    <ListGroup label="휴대폰 앱">
      <ListRow clay="phone" title="쿠팡" secondary="채팅에서 요청하기" trailing={{ chip: { label: '휴대폰에서 이용 가능', tone: 'ok' } }} onClick={noop} />
    </ListGroup>
    <ListGroup>
      <ListRow clay="connections" title="앱과 서비스 연결" secondary="휴대폰, 계정, 컴퓨터의 연결을 확인해요." onClick={noop} />
    </ListGroup>
  </Page>
}

function Settings() {
  return <Page back="대화로 돌아가기">
    <LargeTitle>설정</LargeTitle>
    <ListGroup>
      <ListRow clay="connections" title="앱과 서비스 연결" secondary="휴대폰, 계정, 컴퓨터의 연결을 확인해요." onClick={noop} />
      <ListRow clay="computer" title="내 컴퓨터" secondary="이 휴대폰과 연결한 컴퓨터를 확인해요." onClick={noop} />
    </ListGroup>
    <ListGroup>
      <ListRow clay="mic" title="음성을 글로 바꾸기" secondary="녹음에 쓸 언어와 휴대폰의 음성 인식을 설정해요." onClick={noop} />
      <ListRow clay="bell" title="자동으로 도와주기" secondary="통화 뒤 정리하거나 사용 중에 도움을 받도록 설정해요." onClick={noop} />
      <ListRow clay="privacy" title="개인정보와 권한" secondary="화면 접근이나 전에 허용한 작업을 확인해요." onClick={noop} />
    </ListGroup>
    <ListGroup>
      <ListRow clay="update" title="앱 업데이트" trailing={{ value: '0.2.85' }} onClick={noop} />
    </ListGroup>
    <ListGroup label="저장한 자료">
      <ListRow clay="file" title="파일 작업" secondary="Word·Excel, 이메일, 사진과 영상 도구를 열어요." onClick={noop} />
      <ListRow clay="searchHistory" title="검색 기록" secondary="웹과 쇼핑에서 찾은 자료를 봐요." onClick={noop} />
    </ListGroup>
  </Page>
}

function Privacy() {
  return <Page title="개인정보와 권한" back="설정으로 돌아가기">
    <ListGroup><ListRow clay="privacy" title="휴대폰 앱 권한" secondary="연락처와 캘린더 등에 허용한 접근을 관리해요." onClick={noop} /></ListGroup>
    <ListGroup><ListRow clay="phone" title="다른 앱 화면 접근" secondary="화면을 읽거나 조작할 수 있는 범위를 정해요." onClick={noop} /></ListGroup>
    <ListGroup><ListRow clay="privacy" title="이전에 허용한 작업" secondary="반복 작업에 저장한 허용을 해제할 수 있어요." onClick={noop} /></ListGroup>
    <ListGroup><ListRow clay="code" title="Codex 연결" secondary="이 앱이 Codex를 사용하도록 허용한 상태를 관리해요." onClick={noop} /></ListGroup>
    <ListGroup><ListRow clay="code" title="Claude 연결" secondary="이 앱이 Claude를 사용하도록 허용한 상태를 관리해요." onClick={noop} /></ListGroup>
  </Page>
}

function Me() {
  return <Page back="대화로 돌아가기">
    <div className="zu-mirror-me">
      <Character choice={DEFAULT_CHARACTER} size={CHARACTER_SIZE.myCharacter} decorative />
      <h1>나의 집순이</h1>
      <Pill kind="secondary" size="small" onClick={noop}>모습·이름 바꾸기</Pill>
    </div>
    <ListGroup label="한 일"><ListRow clay="tasks" title="한 일 보기" secondary="보관함에서 끝낸 일과 대화를 봐요." onClick={noop} /></ListGroup>
    <ListGroup label="예약한 일">
      <ListRow clay="running" title="대기 중인 요청" trailing={{ value: '2개' }} onClick={noop} />
      <ListRow clay="calendar" title="대화의 목표" secondary="이 대화에서 이어 갈 목표를 정해요." onClick={noop} />
    </ListGroup>
    <ListGroup label="사용량"><ListRow clay="archive" title="저장한 대화" trailing={{ value: '128개' }} /></ListGroup>
    <ListGroup>
      <ListRow clay="chat" title="설정 도우미에게 묻기" secondary="업데이트, 음성, 연결 설정을 물어봐요." onClick={noop} />
      <ListRow clay="settings" title="설정" onClick={noop} />
    </ListGroup>
  </Page>
}

export function ScreenMirror({ screen }: { screen: MirrorScreen }) {
  switch (screen) {
    case 'archive': return <Archive />
    case 'capabilities': return <Capabilities />
    case 'settings': return <Settings />
    case 'privacy': return <Privacy />
    case 'me': return <Me />
  }
}
