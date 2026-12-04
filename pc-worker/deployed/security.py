"""Per-user private setup. No pairing token or network address is printed."""
import argparse
import base64
import ctypes
import hashlib
import ipaddress
import json
import os
import secrets
import shutil
import socket
import ssl
import subprocess
import tempfile
import uuid
from pathlib import Path
from compute_paths import compute_home
from overlay_endpoint import overlay_endpoint

TOOLS=Path(__file__).resolve().parent
HOME=compute_home()
HOME.mkdir(parents=True,exist_ok=True)
LEGACY_OPENSSL = Path(r'C:\Program Files\Git\usr\bin\openssl.exe')
class Blob(ctypes.Structure):
 _fields_=[('size',ctypes.c_uint32),('data',ctypes.POINTER(ctypes.c_ubyte))]
def dpapi(data:bytes,decrypt:bool=False)->bytes:
 buffer=ctypes.create_string_buffer(data);source=Blob(len(data),ctypes.cast(buffer,ctypes.POINTER(ctypes.c_ubyte)));target=Blob()
 if decrypt:ok=ctypes.windll.crypt32.CryptUnprotectData(ctypes.byref(source),None,None,None,None,0,ctypes.byref(target))
 else:ok=ctypes.windll.crypt32.CryptProtectData(ctypes.byref(source),'ZipHap paired compute',None,None,None,0,ctypes.byref(target))
 if not ok:raise ctypes.WinError()
 try:return ctypes.string_at(target.data,target.size)
 finally:ctypes.windll.kernel32.LocalFree(target.data)
def private_v4(value):
 try:
  ip=ipaddress.ip_address(value)
  return ip.version==4 and (ip.is_loopback or any(ip in ipaddress.ip_network(n) for n in ['10.0.0.0/8','172.16.0.0/12','192.168.0.0/16','100.64.0.0/10']))
 except ValueError:return False
def current_address():
 with socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as sock:
  sock.connect(('192.0.2.1',9));address=sock.getsockname()[0]
 assert private_v4(address) and address!='127.0.0.1','Connect the PC to the local network first'
 return address
def load():
 data=json.loads((HOME/'config.json').read_text())
 data['token']=dpapi(base64.b64decode(data['token_dpapi']),True).decode('ascii')
 return data
def _openssl():
    override = os.environ.get('ZIPHAP_OPENSSL')
    if override:
        binary = Path(override)
        if binary.is_absolute() and binary.is_file():
            return binary
        raise RuntimeError('ZIPHAP_OPENSSL must point to an existing absolute executable')
    for candidate in (HOME / 'bin' / 'openssl.exe', LEGACY_OPENSSL):
        if candidate.is_file():
            return candidate
    available = shutil.which('openssl')
    if available:
        return Path(available).resolve()
    raise RuntimeError('OpenSSL is required for initial pairing setup')


def _write_json(path, value):
    with tempfile.TemporaryDirectory(dir=path.parent) as folder:
        draft = Path(folder) / path.name
        with draft.open('w', encoding='utf-8') as stream:
            json.dump(value, stream, indent=2)
            stream.flush()
            os.fsync(stream.fileno())
        draft.replace(path)


def _certificate_fingerprint(cert, key):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert, key)
    return hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text(encoding='ascii'))).hexdigest()


def _setup_identity(prefer_overlay):
    cert = HOME / 'server-cert.pem'
    key = HOME / 'server-key.pem'
    config_file = HOME / 'config.json'
    existing = config_file.exists()
    if not (cert.is_file() and key.is_file()):
        if existing:
            raise RuntimeError('Existing pairing certificate files are incomplete')
        with tempfile.TemporaryDirectory(dir=HOME) as folder:
            staged_cert = Path(folder) / cert.name
            staged_key = Path(folder) / key.name
            subprocess.run([str(_openssl()), 'req', '-x509', '-newkey', 'ec', '-pkeyopt',
                            'ec_paramgen_curve:P-256', '-sha256', '-days', '3650', '-nodes',
                            '-keyout', str(staged_key), '-out', str(staged_cert), '-subj', '/CN=ZipHap paired compute'],
                           check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                           creationflags=subprocess.CREATE_NO_WINDOW)
            _certificate_fingerprint(staged_cert, staged_key)
            staged_key.replace(key)
            staged_cert.replace(cert)
    fingerprint = _certificate_fingerprint(cert, key)
    if existing:
        config = json.loads(config_file.read_text(encoding='utf-8'))
        if config['certificate_sha256'] != fingerprint:
            raise RuntimeError('Certificate does not match the existing pairing')
        token = dpapi(base64.b64decode(config['token_dpapi']), True).decode('ascii')
    else:
        token = secrets.token_hex(32)
        config = {'version': 1, 'server_id': str(uuid.uuid4()), 'port': 18434, 'discovery_port': 18435,
                  'token_dpapi': base64.b64encode(dpapi(token.encode())).decode(),
                  'certificate_sha256': fingerprint}
        _write_json(config_file, config)
    if prefer_overlay:
        endpoint = overlay_endpoint(config['port']).get('overlayEndpoint')
        if not endpoint:
            raise RuntimeError('Tailscale is not connected on this PC')
    else:
        endpoint = f"https://{current_address()}:{config['port']}"
    pairing = {'version': 1, 'serverId': config['server_id'],
               'endpoint': endpoint, 'token': token,
               'certificateSha256': fingerprint, 'discoveryPort': config['discovery_port']}
    _write_json(HOME / 'pairing.json', pairing)


def setup(prefer_overlay=False):
    import msvcrt

    with (HOME / 'setup.lock').open('a+b') as lock:
        lock.seek(0)
        try:
            msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
        except OSError as error:
            raise RuntimeError('Pairing setup is already running') from error
        _setup_identity(prefer_overlay)
    print('Private compute identity, certificate, DPAPI credential and pairing file ready.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description='Prepare the private PC pairing file')
    parser.add_argument('--overlay', action='store_true', help='Use the installed Tailscale address in the pairing file')
    setup(prefer_overlay=parser.parse_args().overlay)
