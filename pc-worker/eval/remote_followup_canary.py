"""Run a synthetic, read-only two-turn canary through the paired test mailbox."""
import argparse
import json
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'mcp'))
from local_llm_mcp import call


def phone_process_state(adb, serial=None):
    """Read the OS freezer state of the installed assistant without waking its UI."""
    command = [adb]
    if serial:
        command.extend(['-s', serial])

    def shell(*args):
        try:
            return subprocess.run(
                command + ['shell', *args], capture_output=True, text=True,
                timeout=4, check=True,
            ).stdout
        except (OSError, subprocess.SubprocessError):
            return None

    process = shell('pidof', 'com.user.localagent')
    if process is None:
        return 'unavailable'
    if not process.strip().isdigit():
        return 'unknown'
    cgroup = shell('cat', f'/proc/{process.strip()}/cgroup')
    match = re.search(r'^0::(/[A-Za-z0-9/_-]+)$', cgroup or '', flags=re.MULTILINE)
    if not match:
        return 'unknown'
    events = shell('cat', '/sys/fs/cgroup' + match[1] + '/cgroup.events')
    frozen = re.search(r'^frozen ([01])$', events or '', flags=re.MULTILINE)
    if not frozen:
        return 'unknown'
    return 'frozen' if frozen[1] == '1' else 'unfrozen'


def run_turn(text, version, previous=None, inspect_phone=None):
    body = {'text': text, 'model': 'paired-pc-cloud-agent-v1', 'claimWithinSeconds': 30}
    if previous is not None:
        body['afterRequestId'] = previous
    initial_state = inspect_phone() if inspect_phone else None
    key = call('/v1/remote/requests', body, timeout=5)['requestId']
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        item = call('/v1/remote/requests/' + key, timeout=5)
        if item.get('state') == 'expired_unclaimed':
            polls = item.get('pollsWhilePending')
            details = [f'authenticated polls={polls}' if type(polls) is int and polls >= 0
                       else 'authenticated poll count unavailable']
            if inspect_phone:
                details.extend([f'phone process at enqueue={initial_state}', f'phone process at expiry={inspect_phone()}'])
            raise RuntimeError('The test expired before pickup (' + ', '.join(details) + ').')
        result = item.get('result')
        if result is not None:
            receipt = result.get('receipt') or {}
            actual = receipt.get('versionCode')
            if actual != version:
                raise RuntimeError(f'Installed versionCode {actual!r}; expected {version}')
            if result.get('state') != 'completed' or result.get('tools'):
                code = result.get('errorCode')
                if not isinstance(code, str) or not re.fullmatch(r'[A-Za-z0-9_]{1,96}', code):
                    code = 'unavailable'
                raise RuntimeError(
                    f"Canary was received but did not complete without tools "
                    f"(state={result.get('state')}, reason={code}, tools={len(result.get('tools') or [])})."
                )
            return key, result
        time.sleep(3)
    raise RuntimeError('Phone result deadline elapsed')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--version-code', type=int, required=True)
    parser.add_argument('--adb', help='Optional ADB executable for read-only Android freezer diagnostics')
    parser.add_argument('--serial', help='Target already connected to ADB')
    args = parser.parse_args()
    if args.serial and not args.adb:
        parser.error('--serial requires --adb')
    inspect_phone = None
    if args.adb:
        def inspect_phone():
            return phone_process_state(args.adb, args.serial)
    alias = 'QA-' + secrets.token_hex(6)
    first_id, first = run_turn(
        f'합성 맥락 시험입니다. 이 대화에서만 사용할 별칭은 {alias}입니다. 도구를 쓰지 말고 확인했다고 답해주세요.',
        args.version_code, inspect_phone=inspect_phone,
    )
    if first.get('canFollowUp') is not True:
        raise RuntimeError('Phone did not authorize a follow-up to this test conversation')
    _, second = run_turn('앞선 요청에서 내가 지정한 별칭만 알려주세요. 도구는 사용하지 마세요.', args.version_code, first_id, inspect_phone)
    if alias not in second.get('answer', ''):
        raise RuntimeError('Follow-up did not recover the earlier alias')
    print(json.dumps({'versionCode': args.version_code, 'turns': 2, 'aliasRecalled': True,
                      'elapsedMs': [first['receipt']['elapsedMs'], second['receipt']['elapsedMs']]}))


if __name__ == '__main__':
    main()
