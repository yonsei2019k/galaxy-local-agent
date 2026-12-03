# 집순이를 열지 않고 대화 확인하기

휴대폰에서 집순이를 닫아 둔 채로 페어링된 개발 PC에서 방과 대화를 조회할 수 있다. 무선 또는 USB ADB 연결과 해당 기능이 포함된 앱이 필요하다. 휴대폰을 재부팅했다면 저장 공간을 열기 위해 처음 한 번 잠금을 해제한다. 이후 화면을 끄거나 다른 앱으로 이동해도 조회를 위해 집순이를 다시 열 필요가 없다.

프로젝트 폴더에서 아래 명령을 실행한다. `ROOM`, `BRANCH`, `MESSAGE`, `RUN`은 직전 목록에서 가져온 ID로 바꾼다.

| 확인할 내용 | 명령 |
| --- | --- |
| 대화방 ID, 활성 분기, 최근 변경 시각 | `py scripts/chat_inspect.py rooms` |
| 방 이름까지 포함한 목록 | `py scripts/chat_inspect.py rooms --titles` |
| 선택한 방의 대화 분기 | `py scripts/chat_inspect.py branches ROOM` |
| 최근 메시지 ID, 작성자, 시각, 연결된 실행 상태 | `py scripts/chat_inspect.py messages ROOM` |
| 선택한 방의 최근 요청과 답변 4개 | `py scripts/chat_inspect.py read ROOM --limit 4` |
| 한 메시지의 표시용 본문 | `py scripts/chat_inspect.py read ROOM --branch BRANCH --message MESSAGE` |
| 한 작업의 단계·시각·검증 상태 | `py scripts/chat_inspect.py work ROOM RUN --branch BRANCH` |
| 실패한 작업의 중단 분류와 검증 건수 | `py scripts/chat_inspect.py work ROOM RUN --branch BRANCH --failure-details` |

분기를 생략하면 그 방의 활성 분기를 사용한다. 각 페이지의 `nextCursor`로 이전 메시지나 앞선 작업 기록(`--before`) 또는 다음 방·분기 목록(`--after`)을 읽는다. 메시지 페이지 안에서는 먼저 보낸 메시지가 먼저 나온다. 긴 답변은 한글·이모지 경계를 보존해 가져오며 전송 중 답변이 바뀌면 다시 조회하도록 알린다.

기본 조회는 본문을 읽지 않는다. 제목이나 본문을 요청하면 Git에서 제외한 `.local/chat-inspect/`에 UTF-8 JSON을 저장하고 그 경로만 출력한다. Windows에서는 파일을 쓰기 전에 현재 사용자, SYSTEM, 로컬 관리자에게만 접근 권한이 있는지 검사한다. 조회를 마친 뒤 이 JSON 파일을 삭제하면 PC의 사본이 지워진다. 본문에는 채팅에 표시할 텍스트를 사용하고 인식한 자격증명 값을 가린다. 개발자가 콘솔에 본문을 표시하려는 경우에만 `--stdout`을 사용한다. 작업 기록에는 실제로 저장된 이벤트와 검증 상태가 포함된다. 상세 도구 인자, 첨부 원본, 타사 메신저 내용은 조회 범위에서 제외한다.

여러 휴대폰이 연결돼 있으면 `--serial`로 단말을 지정한다. Android SDK가 PATH에 없으면 `--adb`로 실행 파일 경로를 지정한다. 두 옵션 모두 하위 명령 앞에 둔다. 개발 연결을 끊으려면 휴대폰에서 해당 PC의 무선 디버깅 페어링을 해제하거나 USB 디버깅 승인을 철회한다. 이 기능은 이미 승인된 ADB 연결을 사용한다.

`--failure-details`는 대화에 속한다고 확인된 실행만 대상으로 한다. 휴대폰이 반환할 수 있는 두 개의 최근 로그에서 해당 실행의 마지막 세 건까지 시각, 알려진 분류, 확인한 단계 수를 출력한다. 로그 원본과 도구 이름은 출력하거나 저장하지 않는다. `missing`은 조회할 수 있었지만 해당 기록이 없다는 뜻이고, `unavailable`은 단말에서 로그에 접근하지 못했다는 뜻이다.
