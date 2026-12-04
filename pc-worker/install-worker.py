"""Prepare a new per-user Windows installation from trusted local worker and Python files."""
import argparse
import csv
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import tempfile

SOURCE = Path(__file__).resolve().parent / 'deployed'


def run(args, *, env=None):
    return subprocess.run(args, env=env, check=True, capture_output=True, text=True, timeout=90,
                          creationflags=subprocess.CREATE_NO_WINDOW)


def restrict_installation(directory):
    account = next(csv.reader(run(['whoami.exe', '/user', '/fo', 'csv', '/nh']).stdout.splitlines()))
    sid = account[1]
    if not re.fullmatch(r'S-1(?:-\d+)+', sid):
        raise RuntimeError('Could not verify the Windows user for this installation')
    run(['icacls.exe', str(directory), '/grant:r', f'*{sid}:(OI)(CI)F', '*S-1-5-18:(OI)(CI)F',
         '/inheritance:r'])


def copy_file(source, target):
    if Path(source).lstat().st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT:
        raise RuntimeError('The installation source contains a filesystem redirect')
    return shutil.copyfile(source, target)


def excluded(directory, names):
    paths = [Path(directory) / name for name in names]
    if any(path.lstat().st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT for path in paths):
        raise RuntimeError('The installation source contains a filesystem redirect')
    return shutil.ignore_patterns('__pycache__', '*.pyc', 'site-packages')(directory, names)


def install(runtime, target, prefer_overlay=False):
    runtime = runtime.resolve(strict=True)
    target = target.absolute()
    if target.exists() or target.is_symlink():
        raise RuntimeError('Choose a new installation directory. The existing installation was kept.')
    target.parent.mkdir(parents=True, exist_ok=True)
    target = target.parent.resolve(strict=True) / target.name
    if target.is_relative_to(runtime) or target.is_relative_to(SOURCE):
        raise RuntimeError('Choose an installation directory outside the source package')
    if not all((runtime / name).is_file() for name in ('python.exe', 'pythonw.exe')):
        raise RuntimeError('Select a prepared Windows Python runtime containing python.exe and pythonw.exe')

    with tempfile.TemporaryDirectory(prefix='.ziphap-install-', dir=target.parent) as staging:
        staging = Path(staging)
        new = staging / 'installation'
        new.mkdir()
        restrict_installation(new)
        python = new / 'python'
        python.mkdir()
        for item in runtime.iterdir():
            if item.is_file() and (item.suffix in {'.exe', '.dll', '.zip', '._pth'} or item.name == 'LICENSE.txt'):
                copy_file(item, python / item.name)
            elif item.name in {'Lib', 'DLLs'} and item.is_dir():
                if item.lstat().st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT:
                    raise RuntimeError('The Python runtime contains a filesystem redirect')
                shutil.copytree(item, python / item.name, ignore=excluded, copy_function=copy_file)
        worker = new / 'worker'
        worker.mkdir()
        for module in SOURCE.glob('*.py'):
            if not module.name.startswith('patch_') and module.name != 'supervisor.py':
                copy_file(module, worker / module.name)
        if (SOURCE / 'skills').is_dir():
            shutil.copytree(SOURCE / 'skills', worker / 'skills', ignore=excluded, copy_function=copy_file)
        copy_file(SOURCE / 'supervisor.py', new / 'supervisor.py')

        args = [str(python / 'python.exe'), '-E', '-s', str(worker / 'security.py')]
        if prefer_overlay:
            args.append('--overlay')
        run(args, env={**os.environ, 'ZIPHAP_COMPUTE_HOME': str(new)})
        if not all((new / name).is_file() for name in ('config.json', 'pairing.json', 'server-cert.pem', 'server-key.pem')):
            raise RuntimeError('Pairing setup did not finish')
        new.rename(target)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--runtime', type=Path, required=True, help='Trusted Windows Python runtime directory')
    parser.add_argument('--target', type=Path, help='New installation directory')
    parser.add_argument('--overlay', action='store_true', help='Use the Tailscale address for initial pairing')
    args = parser.parse_args()
    if os.name != 'nt':
        parser.error('This installer requires Windows')
    target = args.target or Path(os.environ['LOCALAPPDATA']) / 'ZipHap' / 'Compute'
    try:
        install(args.runtime, target, args.overlay)
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        parser.exit(1, (str(error) if type(error) is RuntimeError else
                        'Setup could not finish. Check the selected runtime, pairing prerequisites and install folder.') + '\n')
    print('Installed the PC worker and prepared its private pairing file.')


if __name__ == '__main__':
    main()
