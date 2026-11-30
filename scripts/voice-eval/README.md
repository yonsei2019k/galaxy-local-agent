# 집순이 말투 평가

실행 (CI 아님, 필요할 때만):

    C:/Users/VICTUS/AppData/Local/Python/pythoncore-3.12-64/python.exe -X utf8 scripts/voice-eval/run_eval.py [--compare .local/voice-eval/<이전 실행>]

- 일반 채팅에서 함께 보내는 `JipsooniVoice.kt`의 `GUIDANCE`와 `TASK_GUIDANCE`를 읽는다. 합성 관찰을 주고 답변을 평가하며, 실제 도구 실행은 따로 확인한다.
- 기본 실행기는 이 PC의 `claude -p`(도구 없음, 설정 없음, 임시 폴더). 시나리오는 모두 합성 자료다.
- 이미 있는 답을 채점하려면 `--answers a.jsonl` (`{"id":..., "answer":...}` 줄들).
- 동시 2개, 호출당 150초, 전체 1500초 상한. 결과는 `.local/voice-eval/<시각>/report.md`와 `results.jsonl`.
