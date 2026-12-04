"""Keeps the ZipHap compute worker alive across crashes. Started at sign-in; never touches other processes."""
import errno
import json
import os
from pathlib import Path
import subprocess
import time

HOME = Path(__file__).resolve().parent
NO_WINDOW = 0x08000000


def worker_command(home, script='server.py'):
    return [str(home / 'python/pythonw.exe'), '-E', '-s', str(home / 'worker' / script)]


def worker_process(pid):
    script = (
        "[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false); "
        f"$p = Get-CimInstance Win32_Process -Filter 'ProcessId = {pid}' -ErrorAction Stop; "
        "if ($null -eq $p) { 'null' } "
        "else { $p | Select-Object Name,ExecutablePath,CommandLine | ConvertTo-Json -Compress }"
    )
    result = subprocess.run(['powershell.exe', '-NoProfile', '-NonInteractive', '-Command', script],
                            capture_output=True, encoding='utf-8', timeout=5, check=True,
                            creationflags=NO_WINDOW)
    return json.loads(result.stdout)


def running(home=HOME, lookup=worker_process):
    """True for the worker, False if absent, None when the process could not be verified."""
    try:
        text = (home / 'worker.pid').read_text(encoding='ascii').strip()
    except FileNotFoundError:
        return False
    except (OSError, UnicodeError):
        return None
    if not text.isascii() or not text.isdecimal() or len(text) > 10 or not 0 < int(text) < 2**32:
        return False
    try:
        process = lookup(int(text))
    except (OSError, ValueError, subprocess.SubprocessError):
        return None
    if process is None:
        return False
    if not isinstance(process, dict) or not isinstance(process.get('Name'), str):
        return None
    if process['Name'].casefold() != 'pythonw.exe':
        return False
    executable, command_line = process.get('ExecutablePath'), process.get('CommandLine')
    if not isinstance(executable, str) or not executable or not isinstance(command_line, str) or not command_line:
        return None
    expected = worker_command(home)
    return (os.path.normcase(executable) == os.path.normcase(expected[0])
            and command_line.casefold() == subprocess.list2cmdline(expected).casefold())


def supervise():
    worker = HOME / 'worker'
    env = dict(os.environ, ZIPHAP_COMPUTE_HOME=str(HOME))
    if HOME.name.casefold() == 'compute' and HOME.parent.name.casefold() == 'ziphap':
        # Keep the existing encrypted website vault under this installation's local data directory.
        env['LOCALAPPDATA'] = str(HOME.parent.parent)

    def launch(script):
        return subprocess.Popen(worker_command(HOME, script), cwd=worker, env=env,
                                creationflags=NO_WINDOW | 8, close_fds=True)

    def report(message):
        with (HOME / 'supervisor.log').open('a', encoding='utf-8') as log:
            log.write(time.strftime('%Y-%m-%d %H:%M:%S ') + message + '\n')

    # Check both subscription CLIs without making a model request at sign-in.
    if (worker / 'provider_startup.py').is_file():
        try:
            launch('provider_startup.py')
        except OSError as error:
            report(f'provider startup unavailable ({error.errno})')
    started = None
    delay = 2
    while True:
        if started is None or started.poll() is not None:
            state = running(HOME)
            if state is True:
                delay = 2
            elif state is False:
                report('starting worker')
                try:
                    started = launch('server.py')
                except OSError as error:
                    report(f'worker launch failed ({error.errno}); retrying')
                time.sleep(delay)
                delay = min(delay * 2, 60)
        else:
            delay = 2
        time.sleep(10)


def main():
    import msvcrt

    with (HOME / 'supervisor.lock').open('a+b') as lock:
        lock.seek(0)
        try:
            msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
        except OSError as error:
            if error.errno == errno.EACCES:
                return
            raise
        supervise()


if __name__ == '__main__':
    main()
