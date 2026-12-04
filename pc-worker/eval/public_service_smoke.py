"""Check live public task entry pages through a paired PC worker in one disposable session."""
import json
import secrets
import sys
import time
from pathlib import Path
from urllib.parse import urlsplit

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'mcp'))
from local_llm_mcp import WorkerError, call, worker_state


# Match the actual controls the next step needs, including the requested government service.
KORAIL = ('Korail', 'https://www.korail.com/ticket/search/general',
          (('input', '출발역'), ('input', '도착역'), ('button', '열차 조회')))
SRT = ('SRT', 'https://eticket.srail.kr/hpg/hra/01/selectScheduleList.do?pageId=TK0100000000',
       (('input', '출발지 선택'), ('input', '도착지 선택'), ('input', '조회하기')))
GOV24 = ('Government24', 'https://www.gov.kr/mw/AA020InfoCappView.do?CappBizCD=13100000015', (('a', '발급하기'),))


def page_result(snapshot, expected_url, required):
    if snapshot.get('loginRequired'):
        return dict(status='login_requested')
    if snapshot.get('error') or snapshot.get('blocked') or not snapshot.get('snapshotId'):
        return dict(status='page_unavailable')
    if urlsplit(snapshot.get('url', '')) != urlsplit(expected_url):
        return dict(status='different_page')
    controls = {(e.get('tag'), e.get('label')) for e in snapshot.get('elements', [])
                if e.get('ref') and not e.get('disabled')}
    missing = [label for tag, label in required if (tag, label) not in controls]
    return dict(status='missing_controls', missingControls=missing) if missing else dict(status='verified')


def korail_notice_close(snapshot, expected_url):
    if (expected_url != KORAIL[1] or snapshot.get('url') != expected_url
            or not snapshot.get('snapshotId') or snapshot.get('error') or snapshot.get('blocked')
            or snapshot.get('loginRequired') or '1일간 그만보기' not in snapshot.get('text', '')):
        return None
    elements = snapshot.get('elements', [])
    if len(elements) != 1:
        return None
    button = elements[0]
    if (button.get('tag') == 'button' and button.get('label') == '창닫기'
            and button.get('needsApproval') is False and not button.get('disabled')):
        return button.get('ref')
    return None


def run(rpc=call):
    work = secrets.token_hex(32)
    results = []
    allocated = False
    closed = False
    try:
        for name, url, required in (KORAIL, SRT, GOV24, KORAIL):
            health = rpc('/v1/health', timeout=5)
            worker_state(health)
            bridge = health.get('deviceToolBridge')
            if not isinstance(bridge, dict) or type(bridge.get('activeProviders')) is not int:
                raise WorkerError('WORKER_STATUS_UNCONFIRMED')
            if bridge['activeProviders'] != 0:
                raise WorkerError('PC_BUSY')
            started = time.monotonic()
            # Binding the request before the call also covers a lost reply to open.
            allocated = True
            stage = 'open'
            try:
                snapshot = rpc('/v1/browser/open', {'work': work, 'url': url})
                outcome = page_result(snapshot, url, required)
                if outcome['status'] == 'verified':
                    stage = 'readback'
                    snapshot = rpc('/v1/browser/read', {'work': work})
                    outcome = page_result(snapshot, url, required)
                dismiss = korail_notice_close(snapshot, url) if outcome['status'] == 'missing_controls' else None
                if dismiss:
                    stage = 'notice_readback'
                    response = rpc('/v1/browser/act', {
                        'work': work, 'snapshotId': snapshot['snapshotId'], 'action': 'click', 'ref': dismiss,
                    })
                    outcome = (dict(status='notice_requires_approval') if response.get('status') == 'approval_required'
                               else page_result(rpc('/v1/browser/read', {'work': work}), url, required))
            except (WorkerError, OSError) as error:
                outcome = dict(status=safe_error(error))
            results.append(dict(service=name, stage=stage, elapsedMs=round((time.monotonic() - started) * 1000), **outcome))
    except ModuleNotFoundError:
        results.append(dict(status='WORKER_INSTALLATION_INCOMPLETE'))
    except (WorkerError, OSError) as error:
        results.append(dict(status=safe_error(error)))
    finally:
        if allocated:
            try:
                closed = rpc('/v1/browser/release', {'work': work}, timeout=15).get('closed') is True
            except (WorkerError, OSError):
                pass
    passed = closed and len(results) == 4 and all(row['status'] == 'verified' for row in results)
    return dict(passed=passed, sessionReleased=closed, results=results)


def safe_error(error):
    # WorkerError maps the response to the MCP client's fixed set of error codes.
    return error.code if isinstance(error, WorkerError) else 'WORKER_UNAVAILABLE'


if __name__ == '__main__':
    result = run()
    print(json.dumps(result, ensure_ascii=False))
    sys.exit(0 if result['passed'] else 1)
