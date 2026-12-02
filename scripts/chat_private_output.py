"""Create local diagnostic output with an owner-private ACL before any content is written."""

from contextlib import contextmanager
import os
from pathlib import Path
import secrets
import stat


def _real_folders(directory):
    # Do not create or change a target reached through a symlink or Windows junction.
    for parent in (*reversed(directory.parents), directory):
        try:
            state = parent.lstat()
        except FileNotFoundError:
            continue
        if not stat.S_ISDIR(state.st_mode) or getattr(state, "st_file_attributes", 0) & 0x400:
            raise PermissionError("unsafe output directory")


def private_output(data, directory):
    directory = Path(directory).absolute()
    _real_folders(directory)
    directory.parent.mkdir(parents=True, exist_ok=True)
    name = "conversation-" + secrets.token_hex(16) + ".json"
    if os.name == "nt":
        return _windows_output(data, directory, name)
    directory.mkdir(mode=0o700, exist_ok=True)
    folder = os.open(directory, os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        if os.fstat(folder).st_uid != os.geteuid():
            raise PermissionError("unsafe output directory owner")
        os.fchmod(folder, 0o700)
        if stat.S_IMODE(os.fstat(folder).st_mode) != 0o700:
            raise PermissionError("private directory mode unavailable")
        descriptor = os.open(name, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600, dir_fd=folder)
        try:
            with os.fdopen(descriptor, "wb") as out:
                if stat.S_IMODE(os.fstat(out.fileno()).st_mode) & 0o077:
                    raise PermissionError("private file mode unavailable")
                out.write(data)
        except BaseException:
            os.unlink(name, dir_fd=folder)
            raise
    finally:
        os.close(folder)
    return directory / name


if os.name == "nt":
    import ctypes as ct
    from ctypes import wintypes as wt

    kernel = ct.WinDLL("kernel32", use_last_error=True)
    security = ct.WinDLL("advapi32", use_last_error=True)
    P = ct.c_void_p
    D = wt.DWORD
    B = wt.BOOL
    W = wt.LPCWSTR
    invalid_handle = P(-1).value

    def _api(library, name, result, *arguments):
        function = getattr(library, name)
        function.argtypes = arguments
        function.restype = result
        return function

    class Attributes(ct.Structure):
        _fields_ = [("length", D), ("descriptor", P), ("inherit_handle", B)]

    class AttributeTag(ct.Structure):
        _fields_ = [("attributes", D), ("tag", D)]

    _close = _api(kernel, "CloseHandle", B, P)
    _free = _api(kernel, "LocalFree", P, P)
    _process = _api(kernel, "GetCurrentProcess", P)
    _open_token = _api(security, "OpenProcessToken", B, P, D, P)
    _token_info = _api(security, "GetTokenInformation", B, P, D, P, D, P)
    _sid_string = _api(security, "ConvertSidToStringSidW", B, P, P)
    _from_sddl = _api(security, "ConvertStringSecurityDescriptorToSecurityDescriptorW", B, W, D, P, P)
    _to_sddl = _api(security, "ConvertSecurityDescriptorToStringSecurityDescriptorW", B, P, D, D, P, P)
    _get_security = _api(security, "GetSecurityInfo", D, P, D, D, P, P, P, P, P)
    _mkdir = _api(kernel, "CreateDirectoryW", B, W, P)
    _open = _api(kernel, "CreateFileW", P, W, D, D, P, D, D, P)
    _info = _api(kernel, "GetFileInformationByHandleEx", B, P, D, P, D)
    _set_info = _api(kernel, "SetFileInformationByHandle", B, P, D, P, D)
    _write = _api(kernel, "WriteFile", B, P, P, D, P, P)
    _flush = _api(kernel, "FlushFileBuffers", B, P)

    def _ok(value):
        if not value:
            raise ct.WinError(ct.get_last_error())

    def _system_text(function, *args):
        result = P()
        _ok(function(*args, ct.byref(result)))
        try:
            return ct.wstring_at(result)
        finally:
            _free(result)

    def _current_sid():
        token = P()
        _ok(_open_token(_process(), 0x8, ct.byref(token)))  # TOKEN_QUERY
        try:
            size = D()
            _token_info(token, 1, None, 0, ct.byref(size))  # TokenUser
            _ok(size.value)
            buf = ct.create_string_buffer(size.value)
            _ok(_token_info(token, 1, buf, size, ct.byref(size)))
            return _system_text(_sid_string, P.from_buffer(buf))
        finally:
            _close(token)

    def _dacl_signature(descriptor):
        text = P()
        _ok(_to_sddl(descriptor, 1, 4, ct.byref(text), None))  # DACL_SECURITY_INFORMATION
        try:
            header, *aces = ct.wstring_at(text).split("(")
            return ("P" in header, sorted(aces))
        finally:
            _free(text)

    @contextmanager
    def _descriptor(sid, *, directory):
        flags = "OICI" if directory else ""
        sddl = "O:" + sid + "D:P" + "".join(f"(A;{flags};FA;;;{who})" for who in (sid, "SY", "BA"))
        descriptor = P()
        _ok(_from_sddl(sddl, 1, ct.byref(descriptor), None))
        try:
            yield descriptor
        finally:
            _free(descriptor)

    @contextmanager
    def _handle(path, access, share, attributes, disposition, flags):
        handle = _open(str(path), access, share, attributes, disposition, flags, None)
        if handle == invalid_handle:
            raise ct.WinError(ct.get_last_error())
        try:
            tag = AttributeTag()
            _ok(_info(handle, 9, ct.byref(tag), ct.sizeof(tag)))  # FileAttributeTagInfo
            if tag.attributes & 0x400:
                raise PermissionError("output handle is a reparse point")
            yield handle
        finally:
            _close(handle)

    def _private_acl(handle, descriptor, sid):
        owner = P()
        actual = P()
        # Read the opened object's owner and effective DACL, including its protected flag.
        err = _get_security(handle, 1, 5, ct.byref(owner), None, None, None, ct.byref(actual))
        if err:
            raise ct.WinError(err)
        try:
            if _system_text(_sid_string, owner) not in (sid, "S-1-5-18", "S-1-5-32-544"):
                raise PermissionError("unsafe output owner")
            return _dacl_signature(actual) == _dacl_signature(descriptor)
        finally:
            _free(actual)

    _DIRECTORY_FLAGS = 0x02000000 | 0x00200000  # BACKUP_SEMANTICS | OPEN_REPARSE_POINT

    @contextmanager
    def _folder(path, descriptor, sid):
        _real_folders(path)
        sa = Attributes(ct.sizeof(Attributes), descriptor, False)
        if not _mkdir(str(path), ct.byref(sa)) and ct.get_last_error() != 183:
            raise ct.WinError(ct.get_last_error())
        with _handle(path, 0x20080, 1, None, 3, _DIRECTORY_FLAGS) as folder:
            yield _private_acl(folder, descriptor, sid)

    def _write_private_file(data, destination, sid):
        with _descriptor(sid, directory=False) as desc:
            sa = Attributes(ct.sizeof(Attributes), desc, False)
            # CREATE_NEW, private descriptor from the start; the handle pins the checked file.
            with _handle(destination, 0x40030080, 0, ct.byref(sa), 1, 0x00200080) as file:
                try:
                    if not _private_acl(file, desc, sid):
                        raise PermissionError("private file ACL verification failed")
                    for start in range(0, len(data), 65536):
                        part = data[start:start + 65536]
                        n = D()
                        _ok(_write(file, part, len(part), ct.byref(n), None))
                        if n.value != len(part):
                            raise OSError("short private output write")
                    _ok(_flush(file))
                except BaseException:
                    remove = ct.c_ubyte(1)  # FileDispositionInfo, delete exactly this handle's object
                    _ok(_set_info(file, 4, ct.byref(remove), ct.sizeof(remove)))
                    raise
        return destination

    def _windows_output(data, directory, name):
        sid = _current_sid()
        with _handle(directory.parent, 0x80, 3, None, 3, _DIRECTORY_FLAGS), _descriptor(sid, directory=True) as desc:
            with _folder(directory, desc, sid) as protected:
                if protected:
                    return _write_private_file(data, directory / name, sid)
                # Previous versions may have created a folder with inherited ACLs. Never change
                # existing ACLs: Windows can propagate even a directory-only update to siblings.
                target = directory / "private-exports"
                with _folder(target, desc, sid) as protected_child:
                    if not protected_child:
                        raise PermissionError("private output directory ACL verification failed")
                    return _write_private_file(data, target / name, sid)
