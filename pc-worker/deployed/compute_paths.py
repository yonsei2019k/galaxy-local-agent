"""Resolve files under the host's installation, without accessing another installation."""
import os
from pathlib import Path


def compute_home():
    configured = os.environ.get('ZIPHAP_COMPUTE_HOME')
    if configured:
        home = Path(configured)
        if not home.is_absolute():
            raise ValueError('ZIPHAP_COMPUTE_HOME must be an absolute path')
        return home
    local = os.environ.get('LOCALAPPDATA')
    return (Path(local) if local else Path.home() / 'AppData' / 'Local') / 'ZipHap' / 'Compute'


def personal_data_home():
    configured = os.environ.get('ZIPHAP_DATA_ROOT')
    if configured is not None:
        return Path(configured)
    home = compute_home()
    if home.name.casefold() == 'compute' and home.parent.name.casefold() == 'ziphap':
        return home.parent / 'Data'
    return home / 'Data'
