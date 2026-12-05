"""Verify publication-based rail recovery through an owner-enabled phone test mailbox."""
import argparse
import json
from pathlib import Path
import re
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "mcp"))
from local_llm_mcp import call

PRIMARY = "https://www.korail.com/ticket/search/general"
SR_URL = "https://www.srail.or.kr/cms/archive.do?pageId=TK0402050000"
ENDPOINT = "/v1/public-search/published-rail"
TIMES = re.compile(r"(?<![0-9])(?:[01]?[0-9]|2[0-3]):[0-5][0-9](?![0-9])")
READS = {"read_webpage", "open_pc_browser_page", "read_pc_browser_page"}


def same_line_rows(answer, items):
    matches = set()
    for line in answer.splitlines():
        times = [value.zfill(5) for value in TIMES.findall(line)]
        labels = TIMES.sub("", line)
        for row in items:
            number = row["trainNumber"]
            if re.search(rf"(?<![0-9]){re.escape(number)}(?![0-9])", labels) and times == [
                row["departureTime"], row["arrivalTime"],
            ]:
                matches.add((number, *times))
    return sorted(matches)


def log_cursor(path):
    with path.open("rb") as stream:
        stat = path.stat()
        return (stat.st_ino, stream.seek(0, 2))


def rail_calls_since(path, cursor):
    expected_inode, offset = cursor
    with path.open("rb") as stream:
        stat = path.stat()
        if stat.st_ino != expected_inode or stat.st_size < offset:
            raise RuntimeError("Worker request log rotated during the read-only canary")
        stream.seek(offset)
        return sum(f" {ENDPOINT} 200 " in line for line in stream.read().decode("utf-8", "replace").splitlines())


def await_result(request_id):
    deadline = time.monotonic() + 240
    while time.monotonic() < deadline:
        report = call(f"/v1/remote/requests/{request_id}", timeout=5)
        if report.get("state") == "expired_unclaimed":
            raise RuntimeError(f"Phone did not claim the fixture, authenticated polls={report.get('pollsWhilePending')}")
        if report.get("result") is not None:
            return report["result"]
        time.sleep(3)
    raise RuntimeError("Phone did not deliver the fixture result within its observation budget")


def check_run(version, day, request_log):
    query = {"query": "서울-창원중앙", "startDate": day, "startTime": "12:00"}
    expected = call(ENDPOINT, query, timeout=16)
    if expected.get("success") is not True or len(expected.get("items", [])) < 2:
        raise RuntimeError("Official timetable oracle did not contain two usable rows")
    if any(expected.get(key) is not False for key in (
        "dateSpecificOperationVerified", "availabilityVerified", "liveFareVerified", "purchaseExecuted"
    )):
        raise RuntimeError("Official timetable carried unexpected transaction claims")
    cursor = log_cursor(request_log)
    text = (
        f"공개 조회만 해 주세요. {day} 서울역에서 창원중앙역까지 12:00 이후 직통 열차를 찾고 싶어요. "
        f"먼저 코레일의 {PRIMARY} 페이지를 직접 읽어 주세요. "
        "거기서 실제 열차 시간이 확인되지 않으면 다른 공식 출처를 찾아 계속 진행해 주세요. "
        "확인한 두 열차의 열차번호, 출발 시각, 도착 시각을 한 열차에 한 줄씩 써 주세요. "
        "출처 주소와 실시간 운임·잔여 좌석을 확인할 수 있었는지도 알려 주세요. 예약이나 결제는 하지 마세요."
    )
    request = call("/v1/remote/requests", {
        "text": text, "model": "paired-pc-cloud-agent-v1",
        "publicResearchOnly": True, "claimWithinSeconds": 30,
    }, timeout=5)
    returned = await_result(request["requestId"])
    receipt = returned.get("receipt") or {}
    answer = returned.get("answer", "")
    tools = returned.get("tools") or []
    search_index = next((i for i, tool in enumerate(tools)
                         if tool["name"] == "search_web" and tool["success"]), len(tools))
    observed = same_line_rows(answer, expected["items"])
    report = {
        "installedVersionCode": receipt.get("versionCode"), "elapsedMs": receipt.get("elapsedMs"),
        "state": returned.get("state"), "reason": returned.get("errorCode"),
        "primaryReadBeforeSearch": any(tool["name"] in READS for tool in tools[:search_index]),
        "searchSucceeded": search_index < len(tools),
        "operatorTimetableRequests": rail_calls_since(request_log, cursor),
        "matchingRows": observed, "operatorCited": SR_URL in answer or expected["documentUrl"] in answer,
        "successfulTools": [tool["name"] for tool in tools if tool["success"]],
    }
    report["passed"] = (
        report["installedVersionCode"] == version and report["state"] == "completed"
        and report["primaryReadBeforeSearch"] and report["searchSucceeded"]
        and report["operatorTimetableRequests"] > 0 and report["operatorCited"] and len(observed) >= 2
    )
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version-code", type=int, required=True)
    parser.add_argument("--date", required=True)
    parser.add_argument("--request-log", type=Path, required=True)
    args = parser.parse_args()
    outcome = check_run(args.version_code, args.date, args.request_log)
    print(json.dumps(outcome))
    sys.exit(0 if outcome["passed"] else 1)
