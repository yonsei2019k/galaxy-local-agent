import importlib.util
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from unittest import TestCase, skipUnless
from unittest.mock import patch


spec = importlib.util.spec_from_file_location(
    'worker_installer', Path(__file__).resolve().parents[1] / 'install-worker.py'
)
installer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(installer)


@skipUnless(os.name == 'nt', 'Windows worker installer')
class WorkerInstallTest(TestCase):
    def setUp(self):
        self.area = Path(self.enterContext(TemporaryDirectory()))
        self.runtime = self.area / 'runtime'
        self.target = self.area / 'new worker'
        (self.runtime / 'Lib').mkdir(parents=True)
        for name in ('python.exe', 'pythonw.exe', 'Lib/fixture.py'):
            (self.runtime / name).write_text(name)
        self.enterContext(patch.object(installer, 'restrict_installation'))

    def test_publishes_only_after_pairing_and_keeps_existing_install(self):
        def prepare_pairing(args, *, env):
            staged = Path(env['ZIPHAP_COMPUTE_HOME'])
            self.assertFalse(self.target.exists())
            self.assertEqual('Lib/fixture.py', (staged / 'python/Lib/fixture.py').read_text())
            self.assertEqual(staged / 'worker/security.py', Path(args[-1]))
            for name in ('config.json', 'pairing.json', 'server-cert.pem', 'server-key.pem'):
                (staged / name).write_text(name)

        with patch.object(installer, 'run', side_effect=prepare_pairing) as run:
            installer.install(self.runtime, self.target)
            with self.assertRaisesRegex(RuntimeError, 'existing installation was kept'):
                installer.install(self.runtime, self.target)
        run.assert_called_once()
        self.assertEqual('config.json', (self.target / 'config.json').read_text())
        self.assertEqual([], list(self.area.glob('.ziphap-install-*')))

    def test_failed_pairing_leaves_install_path_retryable(self):
        failed = subprocess.CalledProcessError(1, ['pairing'])
        with patch.object(installer, 'run', side_effect=failed):
            with self.assertRaises(subprocess.CalledProcessError):
                installer.install(self.runtime, self.target)
        self.assertFalse(self.target.exists())
        self.assertEqual([], list(self.area.glob('.ziphap-install-*')))
