import os
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import patch

from compute_paths import compute_home, personal_data_home


class ComputePathsTest(TestCase):
    def test_default_keeps_the_existing_compute_and_data_layout(self):
        with TemporaryDirectory() as directory, patch.dict(os.environ, {'LOCALAPPDATA': directory}, clear=True):
            base = Path(directory) / 'ZipHap'
            self.assertEqual(base / 'Compute', compute_home())
            self.assertEqual(base / 'Data', personal_data_home())

    def test_nonstandard_installation_keeps_data_inside_its_own_root(self):
        with TemporaryDirectory(prefix='ZipHap custom home ') as directory:
            installation = Path(directory)
            with patch.dict(os.environ, {'ZIPHAP_COMPUTE_HOME': directory}, clear=True):
                self.assertEqual(installation, compute_home())
                self.assertEqual(installation / 'Data', personal_data_home())
            with patch.dict(os.environ, {'ZIPHAP_COMPUTE_HOME': directory,
                                        'ZIPHAP_DATA_ROOT': str(installation / 'custom-data')}, clear=True):
                self.assertEqual(installation / 'custom-data', personal_data_home())

    def test_relative_override_is_invalid(self):
        with patch.dict(os.environ, {'ZIPHAP_COMPUTE_HOME': 'relative/root'}, clear=True):
            with self.assertRaises(ValueError):
                compute_home()
