import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import supervisor


class WorkerSupervisorTest(unittest.TestCase):
    def test_stale_pid_reused_by_an_unrelated_python_process_is_not_the_worker(self):
        with tempfile.TemporaryDirectory(prefix='ziphap supervisor ') as directory:
            home = Path(directory)
            (home / 'worker.pid').write_text('1074', encoding='ascii')
            command = supervisor.worker_command(home)
            process = {'Name': 'pythonw.exe', 'ExecutablePath': command[0]}
            lookup = Mock(return_value={
                **process, 'CommandLine': subprocess.list2cmdline(supervisor.worker_command(home, 'provider_startup.py')),
            })
            self.assertIs(supervisor.running(home, lookup), False)
            lookup.assert_called_once_with(1074)
            lookup.return_value = {**process, 'CommandLine': subprocess.list2cmdline(command)}
            self.assertIs(supervisor.running(home, lookup), True)

    def test_unavailable_process_identity_does_not_start_a_duplicate(self):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            (home / 'worker.pid').write_text('1074', encoding='ascii')
            lookup = Mock(side_effect=subprocess.TimeoutExpired('identity lookup', 5))
            self.assertIsNone(supervisor.running(home, lookup))
            lookup.side_effect = None
            lookup.return_value = None
            self.assertIs(supervisor.running(home, lookup), False)
            lookup.return_value = {'Name': 'pythonw.exe', 'CommandLine': None}
            self.assertIsNone(supervisor.running(home, lookup))

    def test_slow_worker_is_not_spawned_again_before_it_publishes_its_pid(self):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            with (patch.object(supervisor, 'HOME', home),
                  patch.object(supervisor, 'running', return_value=False) as running,
                  patch.object(supervisor.subprocess, 'Popen') as spawn,
                  patch.object(supervisor.time, 'sleep', side_effect=[None, None, StopIteration])):
                spawn.return_value.poll.return_value = None
                with self.assertRaises(StopIteration):
                    supervisor.main()
            spawn.assert_called_once()
            running.assert_called_once()
            self.assertEqual(supervisor.worker_command(home), spawn.call_args.args[0])
