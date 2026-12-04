import json
import os
from pathlib import Path
import shutil
import ssl
from tempfile import TemporaryDirectory
from unittest import TestCase, skipUnless
from unittest.mock import patch

import security


@skipUnless(os.name == 'nt' and (shutil.which('openssl') or Path(r'C:\Program Files\Git\usr\bin\openssl.exe').is_file()),
            'requires Windows DPAPI and OpenSSL')
class PcSecuritySetupTest(TestCase):
    def test_overlay_pairing_file_reuses_identity_without_lan_discovery(self):
        with TemporaryDirectory() as directory:
            home = Path(directory)
            with patch.object(security, 'HOME', home):
                with patch.object(security, 'current_address', return_value='192.168.0.2'):
                    security.setup()
                configuration = (home / 'config.json').read_bytes()
                previous = json.loads((home / 'pairing.json').read_bytes())
                with (patch.object(security, 'current_address', side_effect=AssertionError('LAN unused')),
                      patch.object(security, 'overlay_endpoint', return_value={'overlayEndpoint': 'https://100.70.1.2:18434'})):
                    security.setup(prefer_overlay=True)
                self.assertEqual(configuration, (home / 'config.json').read_bytes())
                self.assertEqual({**previous, 'endpoint': 'https://100.70.1.2:18434'},
                                 json.loads((home / 'pairing.json').read_bytes()))

    def test_concurrent_setup_reports_busy_before_changing_identity(self):
        import msvcrt

        with TemporaryDirectory() as directory:
            home = Path(directory)
            with (home / 'setup.lock').open('w+b') as lock:
                msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
                with patch.object(security, 'HOME', home):
                    with self.assertRaisesRegex(RuntimeError, 'already running'):
                        security.setup()
                self.assertFalse((home / 'config.json').exists())

    def test_certificate_only_first_setup_can_recover(self):
        with TemporaryDirectory() as directory:
            first = Path(directory) / 'seed'
            fresh = Path(directory) / 'fresh installation'
            first.mkdir()
            fresh.mkdir()
            with patch.object(security, 'current_address', return_value='127.0.0.1'):
                with patch.object(security, 'HOME', first):
                    security.setup()
                shutil.copyfile(first / 'server-cert.pem', fresh / 'server-cert.pem')
                with patch.object(security, 'HOME', fresh):
                    security.setup()
                context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
                context.load_cert_chain(fresh / 'server-cert.pem', fresh / 'server-key.pem')
                self.assertTrue((fresh / 'config.json').is_file())

    def test_setup_reuses_the_original_pairing_configuration(self):
        with TemporaryDirectory() as directory:
            home = Path(directory)
            with (patch.object(security, 'HOME', home),
                  patch.object(security, 'current_address', return_value='127.0.0.1')):
                security.setup()
                configuration = (home / 'config.json').read_bytes()
                pairing = json.loads((home / 'pairing.json').read_bytes())
                security.setup()
                self.assertEqual(configuration, (home / 'config.json').read_bytes())
                self.assertEqual(pairing, json.loads((home / 'pairing.json').read_bytes()))
                (home / 'server-key.pem').unlink()
                with self.assertRaisesRegex(RuntimeError, 'Existing pairing.*incomplete'):
                    security.setup()
                self.assertEqual(configuration, (home / 'config.json').read_bytes())
                self.assertEqual(pairing, json.loads((home / 'pairing.json').read_bytes()))
