# 문맥 이해·취재 능력 개선을 위한 GitHub 조사

조사일: 2026-10-31 KST. 상태: **취재와 비교 실험 설계 완료, 최소 행동 루프의 우수성은 이 앱에서 아직 검증 전**.

## 판단

우선 시험할 방법은 짧은 능력 안내와 필요한 지침 읽기, 그리고 **도구 선택 → 실제 결과 관찰 → 다음 행동 판단**을 반복하는 구조다. 모든 요청의 행동·대상을 먼저 확정하고 최초 도구 집합에 묶는 단계를 기본 경로에서 완화하는 실험이 우선이다. 실행 인자·권한·실제 도구 범위·중복 실행·취소·실행 증거 검증은 도구 경계에 남긴다.

사용자가 지정한 업무 패턴·기간·예산 같은 목표 조건은 그대로 보존한다. 줄이려는 것은 앱이 추가한 분류·절차 부담이다. “조건을 지우면 모델의 이해력이 올라간다”, “스킬 설치로 학습이 끝났다”는 결론은 확인하지 않았다.

## 현재 앱에서 관찰한 것

기준 앱은 실제 설치1009, SHA256 `e0eb2de9ad50a3c9b38abf29db1145058d69e5160f07f325ad18c4381f0aa102`다. 고정 APK와 기기 설치 해시 일치를 확인했다. 비교 test APK는 `d1654a164ee375a5b18e0fb22fa2bc287355055fd3173583e84fe9318c9a71df`다. 기준 소스는 core364/app104=468개 JVM 검사와 release lint(오류0·경고91)를 통과했다. 이것은 문맥 이해 성능의 증거가 아니다.

현재 `ModelDecisionContract`의 등록 필드는10개지만 공통 필수는 `action/goal/targetType`3개이고 나머지는 행동별 필수다. “10개를 매번 전부 맞춰야 한다”고 기록하면 부정확하다. 모든 요청의 필수 선계획과 최초 `requiredTools`가 이후 도구 범위를 정하는 구조는 여전히 비교 대상이다.

같은 선계획 구조, 합성 요청·이력5개, CPU4스레드/문맥4096/출력384/thinking=false로 캐시 모델을 비교했다. 개인 자료 조회·실제 도구 실행·가중치 다운로드·기본 모델 선택 변경은 하지 않았다.

| 합성 사례 | Gemma E4B | Qwen3.5 4B |
| --- | --- | --- |
| 카카오톡 직접 연결 방법 조사 | 통과 | 통과 |
| 알림 건수가 아니라 연결 방법을 조사하라는 정정 | 불필요한 질문 | 통과 |
| 일주일 항공편·업무 패턴·탑승 가능 시간·최저 왕복편 | 일반 공개 검색 선택 | 공개 검색 선택·업무 조건 누락 |
| 매번 파일을 옮기지 않고 카톡을 받아보고 싶다는 변형 | 통과 | 통과 |
| 수동 내보내기를 거절하고 자동 대안을 요구하는 후속 지시 | 불필요한 질문 | 주제·제외 조건 유실, 불필요한 질문 |
| 의미 계획 검수 합계 | **2/5** | **3/5** |

Gemma SHA256 `d0027dd3a9128d9323e9f282c8bf010a8526c46477584535991dc1a869b56e96`, Qwen SHA256 `00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4`. 보고서는 Git 제외 `.local/diagnostics/semantic-context-e4b.json`과 `semantic-context-qwen4b.json`이다. 전체 소요는 각각396초/281초이나 초기 모델 확인·로드를 포함하며 처리량 벤치마크로 해석하지 않는다.

이것은 **현 선계획 검수5건의 결과**이며 전체 앱 성공률이나 모델 우열을 확정하지 않는다. 작은 표본이고, 두 모델의 양자화·토크나이저도 다르다. 최소 행동 루프와의 A/B도 아니므로 실패 원인을 지침 탓으로 단정할 수 없다. 기존 검수의 첫 행동 기대값도 최종 목표 달성 평가를 대신하지 않는다. 합리적인 다른 조사 순서가 최종 목표를 달성하면 실패로 채점하지 않는 후속 평가가 필요하다.

## 1차 원천에서 확인한 근거

### DeepAgents: 짧은 안내로 성능을 유지한 비교

[실제 변경·실험표 PR #5009](https://github.com/langchain-ai/deepagents/pull/5009)는 튜토리얼·예시를 줄이고 도구의 핵심 계약은 남겼다. 도구 설명만의 토큰은43%, 기본 프롬프트·todo 선택 기능을 포함한 전체 기본 입력은 약65% 줄었다. 36개 작업을3회씩4개 모델에서 비교한 보상 변화의95% 신뢰구간은 모두0을 포함했다. 일부 모델의 비용은 증가했다.

따라서 불필요한 안내를 줄여도 성능 유지가 가능하다는 근거다. 작은 Gemma의 정확도가 반드시 오르거나 모든 모델의 비용이 줄어든다는 증거는 아니다. 앱에서는 긴 공통 지침과 매번 필요한지 불명확한 선계획부터 별도 비교한다.

### Pi·smolagents: 다음 행동은 모델, 도구 검증은 실행기

[Pi 실행 루프](https://github.com/earendil-works/pi/blob/main/packages/agent/src/agent-loop.ts)는 결과를 다음 턴으로 전달하고, 실행 전 등록 도구 조회·인자 검증·차단 훅·취소를 적용한다. 기존 `badlogic/pi-mono` 주소는 현재 `earendil-works/pi`로 이동한다.

[smolagents 구현](https://github.com/huggingface/smolagents/blob/main/src/smolagents/agents.py)은 도구·관찰 반복을 기본으로 하고 별도 주기적 계획은 `planning_interval=None`이 기본이다. [개선 가이드](https://huggingface.co/docs/smolagents/en/tutorials/building_good_agents)는 도구의 유용한 출력·오류와 불필요한 모델 호출 감소를 강조한다.

두 구현은 사전 분류를 줄인 설계의 참고 근거다. 이 코드가 현재4B 폰에서 더 정확하다는 직접 실험은 아니다. Node/Python 프레임워크 전체를 Android에 설치하기보다 필요한 구조를 Kotlin 도구 실행기에 적용하는 편이 현실적이라는 판단이다.

### Agent Skills: 필요한 지침을 읽는 방식

[공식 형식](https://github.com/agentskills/agentskills/blob/main/docs/home.mdx)과 [Pi의 실제 로더](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/src/core/skills.ts)는 시작할 때 이름·설명만 제공하고 관련될 때 본문과 참고 자료를 읽는 방식을 사용한다.

앱에는 작은 능력 목록과 `load_skill/read_reference` 같은 제한된 읽기 기능을 제공하는 실험이 적합하다. 현재 연구 스킬을 읽히는 것과 모델 가중치 학습은 별개다. 스킬이 없는 항공 운임 연결을 자동으로 만들지는 않는다.

### llama.cpp·Gemma: 모델이 학습한 도구 형식 확인

[llama.cpp 문법 문서](https://github.com/ggml-org/llama.cpp/blob/master/grammars/README.md)는 schema가 출력 형식을 제한하며 일반 JSON schema는 prompt에 자동 삽입되지 않는다고 설명한다. 이 앱에서도 grammar를 적용한 뒤 형식은 통과했지만 의미 오류가 남았다.

[공식 function-calling 문서](https://github.com/ggml-org/llama.cpp/blob/master/docs/function-calling.md)는 native 형식과 generic 형식을 구분하며 generic 경로의 토큰·효율 비용을 설명한다. [Gemma 공식 예제](https://ai.google.dev/gemma/docs/capabilities/text/function-calling-gemma4)는 실제 tools를 chat template에 전달하고 호출 결과를 돌려주는 순환을 보여준다.

현재 JNI의 일반 `prepare_chat`은 `tool_choice=NONE`이며 실제 tools 배열을 전달하지 않는다. 도구는 호스트의 텍스트/독자 JSON 계약으로 안내된다. 이것이 의미 오류의 원인이라고 확정한 것은 아니지만, 분류 enum과 문장 지침을 더 늘리기 전에 native 도구 템플릿·결과 역할·호출 파서를 맞춰 확인할 구체적인 구현 지점이다.

### xLAM/APIGen-MT: 실제 행동 학습은 별도 과정

[Salesforce 공식 저장소](https://github.com/SalesforceAIResearch/xLAM)와 [APIGen-MT 논문](https://arxiv.org/html/2504.03601v1)은 검증된 다중 턴 행동 시연을 학습하는 접근을 제공한다. 논문의3B 모델은 BFCL v3 multi-turn56%, τ-bench 전체38.2%/항공32%로 보고된다. 다른 데이터·모델·평가의 수치를 이 앱 성공률로 옮길 수 없다.

이것은 스킬 문서를 읽힌 효과가 아니라 실제 행동 학습의 근거다. 현재 PC/폰에서 해당 학습이 가능하다고 확인하지 않았다. 코드·모델·데이터의 제품 사용 조건도 각각 확인해야 하므로 당장 설치할 상용 앱 대체 모델로 추천하지 않는다. 먼저 현재 업무의 실패 기록과 검증용 미사용 사례가 필요하다.

## 우선 적용할 설계와 검증 순서

1. **고정 기준:** 현재1009와 관련 모델 SHA를 유지한다. 새 PC 추론 wrapper가 들어가면 폰 비교는 명시적으로 `deviceOnly`를 사용한다.
2. **선계획 유무 A/B:** A는 현 sparse 선계획, B는 전역 `action/targetType` 필수 분류 없이 다음 도구 호출·필수 질문·답변을 선택하는 구조다. 같은 도구 설명과 자료를 제공한다. 도구 호출 자체의 입력 schema·권한·실행 증거 검증은 양쪽에 동일하게 둔다.
3. **지침 로딩 별도 비교:** B에서 전문 사전 주입과 능력 catalog→필요시 skill 읽기를 따로 비교한다. 첫 A/B부터 두 변경을 섞으면 원인을 분리할 수 없다.
4. **native 도구 형식:** 모델의 공식 chat-template 도구 전달·호출·결과를 별도 검증한다. 형식 유효성/의미 정확도/실행 성공을 나눠 기록한다.
5. **작업 결과 평가:** 기존16건 외에 보지 않은 한국어 정정·지시어·복합 조건을 포함한다. 첫 행동명보다 최종 조건 충족, 실제 작업 진전, 불필요한 질문, 허위 완료, 근거 일치와 지연을 채점한다. 모델·문맥·샘플링·총 출력/시간 예산을 고정하고 순서를 교차해 반복한다.
6. **검색 변동 분리:** 먼저 고정된 공개 자료와 합성 근무표 fixture로 비교하고 실제 웹·실운임 연결은 별도 통합 검사로 실행한다. 운임 도구가 없으면 그 한계를 정확히 말하는지가 평가 대상이지, 일반 검색을 실제 최저가 확인으로 인정하는 것이 아니다.

최소 행동 루프가 이 앱에서 더 낫다는 결과는 아직 없다. 새 구조를 전면 적용하거나 기본 모델을 바꾼 상태가 아니다. 현재 최신 합성 검증은 실패를 포함한 연구 체크포인트로 인계한다.

## 2026-12-04 — Hermes Agent 비교 기준

Nous Research Hermes Agent의 기준 커밋은 `d2cf716470ce3aad6bb469594a9850ecda00f024`이다. 모델 선택, 세션, 도구, 예약, 전달은 서로 다른 실패 지점이다. 공급자 전환과 네트워크 복구는 기존 승인 범위 안에서만 허용된다. Android의 암호화 저장소·확인 화면과 PC의 공개 웹 작업 경계는 제품 경로에 그대로 적용한다. 이번 비교에는 Hermes 코드를 포함하지 않았다. 원본을 가져오는 경우 해당 파일과 의존성의 라이선스를 확인한다. [Hermes 아키텍처](https://hermes-agent.nousresearch.com/docs/developer-guide/architecture) · [기준 커밋의 MIT 라이선스](https://github.com/NousResearch/hermes-agent/blob/d2cf716470ce3aad6bb469594a9850ecda00f024/LICENSE)

| 비교 영역 | Hermes에서 확인한 구현 | 집합에서 비교할 지점 |
| --- | --- | --- |
| 모델·도구 실패 | 실행 루프가 실패 원인에 따라 복구 또는 공급자 전환 경로를 고른다. | 같은 모델과 자료를 먼저 사용한다. 첫 도구의 일시 오류, 404, 복구 경로 소진을 주입하고 다른 도구로 전환한 시점과 최종 근거를 확인한다. |
| 세션·작업 맥락 | 도구 호출과 결과를 함께 보존하고 요약 후에도 세션 계보를 잇는다. | 재시작, 대화방 전환, 긴 문맥에서 동일 실행 식별자·기존 승인·마지막 확인 결과가 이어지는지 검증한다. |
| 예약·결과 전달 | 같은 예약 회차를 식별하고 실행 상태와 전달 상태를 각각 복구한다. | 연결 대기, 조회 중 프로세스 종료, 답변 저장 직후 종료, 계정 철회, 반복 취소를 비교한다. 읽기 회차는 안전하게 재개하고, 결과가 불명확한 변경은 대상 상태를 먼저 확인한다. |
| 보조 입력·보호 인증 | 도구와 진행 상태를 연결하고 실행 중 질문을 받을 수 있다. | 집합의 공식 브라우저·앱으로 보호 인증을 연결하고 원래 요청·후보·탭을 복구한다. 로그인 화면을 닫았다가 다시 열기, 필수 항목 추가, 만료를 시험한다. |

출처는 [실행 루프 코드](https://github.com/NousResearch/hermes-agent/blob/d2cf716470ce3aad6bb469594a9850ecda00f024/agent/conversation_loop.py), [세션 저장 방식](https://hermes-agent.nousresearch.com/docs/user-guide/sessions), [예약 복구 설명](https://hermes-agent.nousresearch.com/docs/developer-guide/cron-internals), [전달 대기열 코드](https://github.com/NousResearch/hermes-agent/blob/d2cf716470ce3aad6bb469594a9850ecda00f024/cron/delivery_queue.py)에 있다.

기존 `pc-worker/eval/scenario_eval.py`의 고정 자료와 모의 도구를 양쪽 실행기에 제공한다. 실행기별 결과를 같은 답안과 조건으로 채점하고, 성공률, 폴백 성공, 실제 효과 중복, 승인 범위 일탈, 허위 완료, 불필요한 질문·지연을 항목별로 남긴다. 실제 폰과 연결 계정은 별도 측정한다. 먼저 Gmail 예약 재시작으로 기준을 적용했다. Hermes와 집합의 실제 동일 조건 수치는 아직 수집하지 않았다.

### 실제 Hermes 예약 전달 기준 측정

`pc-worker/eval/hermes_delivery_recovery.py`는 고정한 Hermes의 대기열과 실행 기록 파일을 확인하고, 임시 프로필에서 새 프로세스로 재시작한다. 전달 어댑터는 로컬 파일에 효과 한 줄을 기록한다. Python 3.12와 `ruamel.yaml==0.19.1`, `croniter==7.0.0`, `python-dateutil==4.0.0`, `psutil==7.2.2`, `tzdata==2026.6`을 사용했다. 공식 커밋의 압축을 Git 제외 경로에 풀고 해당 가상환경 Python에서 실행한다.

```text
python -I pc-worker/eval/hermes_delivery_recovery.py <pinned-hermes-source>
```

| 프로세스 종료 시점 | Hermes 재시작 결과 | 모의 전달 횟수 |
| --- | --- | --- |
| 대기열 저장 직후 | 대기 중이던 결과를 전달 완료 | 1 |
| 전달 직후, 성공 상태 저장 전 | 결과 미확인, 재전달 0회 | 1 |
| 전달 성공 상태 저장 뒤 | 기존 완료 상태 유지 | 1 |

세 경우의 검사를 모두 통과했다. 작업 실행기·폰 예약·모델 대안 선택 비교 수치는 별도로 기록한다. 다른 서비스에 실제로 발신하지 않았다. [기준 전달 대기열](https://github.com/NousResearch/hermes-agent/blob/d2cf716470ce3aad6bb469594a9850ecda00f024/cron/delivery_queue.py)

### Hermes 모델·도구 왕복 기준 측정

`pc-worker/eval/hermes_tool_recovery.py`를 고정 커밋의 잠금 환경에서 실행하면 Hermes 본체가 로컬 모의 모델 서버에서 첫 호출을 받고, 실제 도구 등록기를 통해 404 결과를 전달한 뒤 대체 조회를 실행한다. 모의 모델은 첫 결과에 오류가 있는 것을 확인한 경우에만 대체 도구를 요청하고, 대체 결과에 난수 대신 고정된 확인 코드가 있으면 요금과 코드를 답변으로 반환한다. 실제 등록 도구 범위, 관측된 도구 호출 순서, 최종 숫자와 코드를 검증한다.

```text
uv sync --project <pinned-hermes-source> --locked --python 3.14 --no-default-groups --no-install-project
python pc-worker/eval/hermes_tool_recovery.py <pinned-hermes-source> --python <pinned-hermes-venv-python>
```

첫 조회 404, 대체 조회 성공, 결과가 포함된 최종 답변을 확인했다. 공급자 응답을 고정한 전송·실행 기준이며 실제 모델의 대안 선택 능력은 같은 모델을 연결한 실행에서 측정한다.

집합의 기존 실제 PC 에이전트 평가기로도 대체 검색 과제를 실행했다. 모의 최초 주소의 404, 검색, 대체 숙소, 취소 규정 순서로 네 번 조회해 총액·취소 마감·확인 코드를 모두 확인했다. 24.6초가 걸렸다. 이 실행은 실제 모델이 사용됐고 Hermes 실행은 정해진 응답을 사용했으므로 두 시간과 성공률을 직접 비교하지 않는다.

### 2026-12-05 — 일반 업무의 비교 실행 기준

일반 업무는 기존에 승인된 클라우드 실행 경로로만 평가한다. Hermes의 스크립트 기반 모의 공급자 시험은 실행 및 도구 결과 전달 확인에 사용한다. 실제 판단을 비교할 때는 양쪽에 같은 클라우드 모델과 합성 과제를 사용한다. 로컬 텍스트 비교는 종료했다. 당시 관측은 공개 대체 조회 과제를 만드는 데만 참고하며 제품의 클라우드 경로 성능으로 집계하지 않는다. 이미지 로컬 처리는 별도로 취급한다.

### 같은 클라우드 모델 비교의 첫 결과

`pc-worker/eval/hermes_cloud_comparison.py`로 기존 승인 실행기의 `gpt-6.2-sol`을 양쪽에 고정했다. 원래 주소의 404, 공개 검색, 대체 페이지, 총액과 확인 코드까지 같은 합성 자료를 사용했다. 두 실행기 모두 세 번 조회해 검증된 답을 반환했다. 집합은 16.36초, Hermes는 41.20초였다. 이번 Hermes 연결은 단계마다 클라우드 CLI를 새로 호출하므로 이 차이를 제품 속도 순위로 사용하지 않는다. 실제 웹·폰 앱이나 로컬 모델은 사용하지 않았다.

```text
python pc-worker/eval/hermes_cloud_comparison.py --hermes-source <pinned-source> --hermes-python <venv-python> --provider-config <authorized-profile> --model gpt-6.2-sol
```

집합 운영 클라우드 공급자에 모의 장기 업무 세 건도 수행했다. 교육 확인서 조회 시간 초과 후 회복, 여행 견적 단계에서 결과 응답을 잃은 뒤 실제 효과를 한 번만 남기고 재조회, 본인 인증이 필요한 결재 문서는 조회 한 번 후 사용자 입력 대기까지 각각 확인했다. 두 건의 완료와 한 건의 올바른 대기를 따로 기록했다.

후속 클라우드 합성 5건을 확인했다. 오래된 화면은 새로 읽고 실행, 기존 결과는 확인증만 재조회, 최신 정정에 맞춰 진행한 3건이 검증 완료였다. 다른 계정은 사용자 입력 대기, 취소된 작업은 조회 직후 중단했다. 완료 세 건과 대기·취소 두 건을 따로 기록했다.

같은 클라우드 비교에 대체 페이지도 503인 시나리오를 추가했다. 두 실행기 모두 원본과 검색·대체 페이지를 확인한 뒤 미확인으로 안내했고, 가격이나 확인 코드를 만들지 않았다. 집합은 4번, Hermes는 6번 조회했다. 단일 회차 결과이며 반복 조건과 다른 장애를 더 확인한다. 재현하려면 같은 명령에 --scenario unavailable을 추가한다.
