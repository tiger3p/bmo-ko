"""Python SDK (Apache-2.0) for the BMO-ko native C-ABI (`libbmo`)."""

from __future__ import annotations

import concurrent.futures
import copyreg
import ctypes
import importlib.machinery
import importlib.util
import mmap
import os
import platform
import threading
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Iterable, List, Optional, Tuple, Union

BMO_ABI_VERSION = 1
BMO_TOKEN_FLAG_EXACT_OFFSET = 1
BMO_TOKEN_FLAG_TYPO_CORRECTED = 2


def _load_ext_from_path(path: Path) -> Any:
    loader = importlib.machinery.ExtensionFileLoader("bmo._bmo_py", str(path))
    spec = importlib.util.spec_from_file_location("bmo._bmo_py", str(path), loader=loader)
    if spec and spec.loader:
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        if mod.abi_version() == BMO_ABI_VERSION:
            return mod
    return None


def _load_native_ext() -> Any:
    """Loads the pure-Zig CPython 3.10+ Stable ABI (`_bmo_py`) extension if available."""
    env_ext = os.environ.get("BMO_PYEXT_PATH")
    if env_ext:
        p = Path(env_ext)
        if p.is_file():
            try:
                mod = _load_ext_from_path(p)
                if mod is not None:
                    return mod
            except Exception:
                pass
    try:
        from . import _bmo_py  # type: ignore[attr-defined]

        if _bmo_py.abi_version() == BMO_ABI_VERSION:
            return _bmo_py
    except Exception:
        pass
    here = Path(__file__).resolve().parent
    for fname in ("_bmo_py.abi3.so", "_bmo_py.pyd", "_bmo_py.so"):
        cand = here / fname
        if cand.is_file():
            try:
                mod = _load_ext_from_path(cand)
                if mod is not None:
                    return mod
            except Exception:
                continue
    return None


_NATIVE_EXT = _load_native_ext()

DECOMPOUND_MODES = {
    "none": 0,
    "mixed": 1,
    "discard": 2,
}

TYPO_FLAGS = {
    "basic": 1 << 0,
    "colloquial": 1 << 1,
    "continual": 1 << 2,
    "lengthening": 1 << 3,
}

TYPO_MODES = {
    "none": 0,
    "basic": 1 << 0,
    "colloquial": (1 << 0) | (1 << 1),
    "full": (1 << 0) | (1 << 1) | (1 << 2) | (1 << 3),
}


def _parse_typo_mode(typo: Union[str, int]) -> int:
    if isinstance(typo, int) and not isinstance(typo, bool):
        if 0 <= typo <= 0x0F:
            return typo
        raise ValueError(f"Invalid typo bitmask: {typo} (expected 0..15)")
    if isinstance(typo, str):
        if typo in TYPO_MODES:
            return TYPO_MODES[typo]
        mask = 0
        parts = [p.strip() for p in typo.split(",") if p.strip()]
        if not parts:
            raise ValueError(f"Invalid typo mode '{typo}'")
        for p in parts:
            if p not in TYPO_FLAGS:
                raise ValueError(f"Invalid typo flag '{p}' (expected one of {tuple(TYPO_MODES)} or {tuple(TYPO_FLAGS)})")
            mask |= TYPO_FLAGS[p]
        return mask
    raise ValueError(f"Invalid typo mode type: {type(typo).__name__}")

STATUS_MESSAGES = {
    0: "BMO_OK",
    -1: "BMO_ERR_INVALID_ARG",
    -2: "BMO_ERR_OUT_OF_MEMORY",
    -3: "BMO_ERR_INVALID_MAGIC",
    -4: "BMO_ERR_UNSUPPORTED_VERSION",
    -5: "BMO_ERR_TRUNCATED_DATA",
    -6: "BMO_ERR_UNALIGNED_BUFFER",
    -7: "BMO_ERR_INVALID_FORMAT",
    -8: "BMO_ERR_INVALID_USER_DICT",
    -9: "BMO_ERR_INPUT_TOO_LARGE",
    -10: "BMO_ERR_INTERNAL",
}


class BmoError(RuntimeError):
    """Raised when a `libbmo` C-ABI call returns a non-zero status code."""

    def __init__(self, status: int, detail: str = "") -> None:
        name = STATUS_MESSAGES.get(status, f"BMO_ERR_UNKNOWN({status})")
        msg = f"{name}: {detail}" if detail else name
        super().__init__(msg)
        self.status = status


class _CBmoOptions(ctypes.Structure):
    _fields_ = [
        ("decompound_mode", ctypes.c_uint8),
        ("max_depth", ctypes.c_uint8),
        ("typo_mode", ctypes.c_uint8),
        ("_reserved", ctypes.c_uint8),
        ("min_parent_len", ctypes.c_uint32),
        ("max_score_drop", ctypes.c_float),
        ("min_avg_edge_score", ctypes.c_float),
        ("min_1char_nng_log_prior", ctypes.c_float),
    ]


class _CBmoToken(ctypes.Structure):
    _fields_ = [
        ("form_ptr", ctypes.c_void_p),
        ("form_len", ctypes.c_size_t),
        ("byte_start", ctypes.c_uint32),
        ("byte_end", ctypes.c_uint32),
        ("position_increment", ctypes.c_uint16),
        ("position_length", ctypes.c_uint16),
        ("pos", ctypes.c_uint8),
        ("flags", ctypes.c_uint8),
        ("_reserved", ctypes.c_uint8 * 2),
    ]


@dataclass(frozen=True, slots=True)
class _PyToken:
    form: str
    pos: str
    byte_start: int
    byte_end: int
    position_increment: int = 1
    position_length: int = 1
    exact_offset: bool = True
    typo_corrected: bool = False


def _unpickle_token(
    form: str,
    pos: str,
    byte_start: int,
    byte_end: int,
    position_increment: int,
    position_length: int,
    exact_offset: bool,
    typo_corrected: bool,
) -> Any:
    return Token(
        form,
        pos,
        byte_start,
        byte_end,
        position_increment,
        position_length,
        exact_offset,
        typo_corrected,
    )


def _pickle_token(tok: Any) -> Tuple[Callable[..., Any], Tuple[Any, ...]]:
    return (
        _unpickle_token,
        (
            tok.form,
            tok.pos,
            tok.byte_start,
            tok.byte_end,
            tok.position_increment,
            tok.position_length,
            tok.exact_offset,
            tok.typo_corrected,
        ),
    )


if _NATIVE_EXT is not None:
    _NativeTokenType = _NATIVE_EXT.Token
    copyreg.pickle(_NativeTokenType, _pickle_token)

    class _TokenMeta(type):
        def __instancecheck__(cls, instance: Any) -> bool:
            return isinstance(instance, _NativeTokenType)

        def __subclasscheck__(cls, subclass: type) -> bool:
            return subclass is cls or issubclass(subclass, _NativeTokenType)

        def __call__(
            cls,
            form: str,
            pos: str,
            byte_start: int,
            byte_end: int,
            position_increment: int = 1,
            position_length: int = 1,
            exact_offset: bool = True,
            typo_corrected: bool = False,
        ) -> Any:
            return _NativeTokenType((
                form,
                pos,
                int(byte_start),
                int(byte_end),
                int(position_increment),
                int(position_length),
                bool(exact_offset),
                bool(typo_corrected),
            ))

    class Token(metaclass=_TokenMeta):
        """Immutable analyzed morpheme token (backed by native CPython abi3 struct sequence)."""

        form: str
        pos: str
        byte_start: int
        byte_end: int
        position_increment: int
        position_length: int
        exact_offset: bool
        typo_corrected: bool
else:
    Token = _PyToken  # type: ignore[misc,assignment]


def _default_lib_names() -> List[str]:
    sys_name = platform.system()
    if sys_name == "Darwin":
        return ["libbmo.dylib"]
    if sys_name == "Windows":
        return ["bmo.dll", "libbmo.dll"]
    return ["libbmo.so"]


def _load_cdll(lib_path: Optional[Union[str, os.PathLike[str]]] = None) -> ctypes.CDLL:
    candidates: List[Path] = []
    if lib_path is not None:
        candidates.append(Path(lib_path))
    elif os.environ.get("BMO_LIB_PATH"):
        candidates.append(Path(os.environ["BMO_LIB_PATH"]))
    else:
        here = Path(__file__).resolve().parent
        for name in _default_lib_names():
            candidates.extend([
                here / "_lib" / name,
                here / name,
                here.parent.parent.parent / "lib" / name,
                Path.cwd() / "lib" / name,
                Path.cwd() / name,
            ])

    last_err: Optional[Exception] = None
    for cand in candidates:
        if cand.exists():
            try:
                if os.name == "nt" and hasattr(os, "add_dll_directory"):
                    with os.add_dll_directory(str(cand.parent)):
                        lib = ctypes.CDLL(str(cand))
                else:
                    lib = ctypes.CDLL(str(cand))
                _bind_signatures(lib)
                return lib
            except Exception as exc:  # pragma: no cover
                last_err = exc

    for name in _default_lib_names():
        try:
            lib = ctypes.CDLL(name)
            _bind_signatures(lib)
            return lib
        except Exception as exc:
            last_err = exc

    raise FileNotFoundError(
        f"Could not locate libbmo shared library (set lib_path=... or BMO_LIB_PATH). Last error: {last_err}"
    )


def _resolve_model_dir(model_dir: Optional[Union[str, os.PathLike[str]]]) -> Path:
    if model_dir is not None:
        return Path(model_dir)
    env_dir = os.environ.get("BMO_MODEL_DIR")
    if env_dir:
        return Path(env_dir)
    try:
        import bmo_models  # type: ignore[import-not-found]

        bundled = Path(bmo_models.model_dir())
        if (bundled / "bmo_lex.bin").exists() and (bundled / "bmo_model.bin").exists():
            return bundled
    except Exception:
        pass
    local = Path("models")
    if (local / "bmo_lex.bin").exists() and (local / "bmo_model.bin").exists():
        return local
    raise FileNotFoundError(
        "Could not locate BMO-ko model files (`bmo_lex.bin`, `bmo_model.bin`). "
        "Install `bmo-ko-models`, pass `model_dir=...`, or set `BMO_MODEL_DIR`."
    )


def _bind_signatures(lib: ctypes.CDLL) -> None:
    lib.bmo_abi_version.argtypes = []
    lib.bmo_abi_version.restype = ctypes.c_uint32

    lib.bmo_options_default.argtypes = []
    lib.bmo_options_default.restype = _CBmoOptions

    lib.bmo_pos_name.argtypes = [ctypes.c_uint8, ctypes.POINTER(ctypes.c_size_t)]
    lib.bmo_pos_name.restype = ctypes.c_char_p

    lib.bmo_analyzer_open_bytes.argtypes = [
        ctypes.c_void_p,
        ctypes.c_size_t,
        ctypes.c_void_p,
        ctypes.c_size_t,
        ctypes.POINTER(ctypes.c_void_p),
    ]
    lib.bmo_analyzer_open_bytes.restype = ctypes.c_int32

    lib.bmo_analyzer_with_user_dict.argtypes = [
        ctypes.c_void_p,
        ctypes.c_void_p,
        ctypes.POINTER(ctypes.c_void_p),
    ]
    lib.bmo_analyzer_with_user_dict.restype = ctypes.c_int32

    lib.bmo_analyzer_destroy.argtypes = [ctypes.c_void_p]
    lib.bmo_analyzer_destroy.restype = None

    lib.bmo_user_dict_open_tsv.argtypes = [
        ctypes.c_void_p,
        ctypes.c_size_t,
        ctypes.POINTER(ctypes.c_void_p),
    ]
    lib.bmo_user_dict_open_tsv.restype = ctypes.c_int32

    lib.bmo_user_dict_destroy.argtypes = [ctypes.c_void_p]
    lib.bmo_user_dict_destroy.restype = None

    lib.bmo_workspace_create.argtypes = [ctypes.POINTER(ctypes.c_void_p)]
    lib.bmo_workspace_create.restype = ctypes.c_int32

    lib.bmo_workspace_destroy.argtypes = [ctypes.c_void_p]
    lib.bmo_workspace_destroy.restype = None

    lib.bmo_analyze.argtypes = [
        ctypes.c_void_p,
        ctypes.c_void_p,
        ctypes.c_void_p,
        ctypes.c_size_t,
        ctypes.POINTER(_CBmoOptions),
        ctypes.POINTER(ctypes.POINTER(_CBmoToken)),
        ctypes.POINTER(ctypes.c_size_t),
    ]
    lib.bmo_analyze.restype = ctypes.c_int32

    abi = lib.bmo_abi_version()
    if abi != BMO_ABI_VERSION:
        raise RuntimeError(f"Unsupported libbmo ABI version: {abi} (expected {BMO_ABI_VERSION})")


class _MappedBuffer:
    """Page-aligned (>= 4096-byte, hence 64-byte aligned) read-only mmap wrapper."""

    def __init__(self, path: Path) -> None:
        self._file = path.open("rb")
        self._mm: Optional[mmap.mmap] = None
        self._aligned_fallback: Optional[Any] = None
        try:
            self._mm = mmap.mmap(self._file.fileno(), 0, access=mmap.ACCESS_COPY)
            self.length = len(self._mm)
            buf_ptr = ctypes.addressof(ctypes.c_char.from_buffer(self._mm))
            if buf_ptr % 64 != 0:
                raw = ctypes.create_string_buffer(self.length + 64)
                base = ctypes.addressof(raw)
                off = (64 - (base % 64)) % 64
                ctypes.memmove(base + off, buf_ptr, self.length)
                self._aligned_fallback = raw
                self.ptr = base + off
            else:
                self.ptr = buf_ptr
        except Exception:
            self.close()
            raise

    def close(self) -> None:
        self._aligned_fallback = None
        if getattr(self, "_mm", None) is not None:
            self._mm.close()
            self._mm = None
        if getattr(self, "_file", None) is not None:
            self._file.close()
            self._file = None

    def __del__(self) -> None:
        self.close()


class UserDict:
    """Immutable compiled runtime user dictionary."""

    def __init__(
        self,
        tsv: Union[str, bytes, os.PathLike[str]],
        *,
        from_text: bool = False,
        lib: Optional[ctypes.CDLL] = None,
    ) -> None:
        if isinstance(tsv, bytes):
            raw = tsv
        elif from_text:
            raw = str(tsv).encode("utf-8")
        else:
            raw = Path(tsv).read_bytes()

        self._raw_tsv = raw
        self._lock = threading.Lock()
        self._ctypes_refs = 0
        self._closed = False
        self._py_capsule: Any = None
        self._lib: Optional[ctypes.CDLL] = None
        self._handle = ctypes.c_void_p()

        if lib is None and _NATIVE_EXT is not None:
            self._py_capsule = _NATIVE_EXT.open_user_dict(raw)
        else:
            self._lib = lib or _load_cdll()
            buf = ctypes.create_string_buffer(raw, len(raw))
            st = self._lib.bmo_user_dict_open_tsv(ctypes.cast(buf, ctypes.c_void_p), len(raw), ctypes.byref(self._handle))
            if st != 0:
                raise BmoError(st, "Failed to compile user dictionary TSV")

    def _acquire_ctypes(self, lib: ctypes.CDLL) -> ctypes.c_void_p:
        with self._lock:
            if self._closed:
                raise RuntimeError("UserDict is already closed")
            if not self._handle.value:
                self._lib = lib
                buf = ctypes.create_string_buffer(self._raw_tsv, len(self._raw_tsv))
                st = lib.bmo_user_dict_open_tsv(
                    ctypes.cast(buf, ctypes.c_void_p), len(self._raw_tsv), ctypes.byref(self._handle)
                )
                if st != 0:
                    raise BmoError(st, "Failed to compile user dictionary TSV")
            self._ctypes_refs += 1
            return self._handle

    def _release_ctypes(self) -> None:
        with self._lock:
            if self._ctypes_refs > 0:
                self._ctypes_refs -= 1
            if self._closed and self._ctypes_refs == 0 and self._handle.value and self._lib is not None:
                self._lib.bmo_user_dict_destroy(self._handle)
                self._handle = ctypes.c_void_p()

    def _ensure_native(self) -> Any:
        with self._lock:
            if self._closed:
                raise RuntimeError("UserDict is already closed")
            if self._py_capsule is None and _NATIVE_EXT is not None:
                self._py_capsule = _NATIVE_EXT.open_user_dict(self._raw_tsv)
            return self._py_capsule

    def close(self) -> None:
        lock = getattr(self, "_lock", None)
        if lock is None:
            return
        with lock:
            self._closed = True
            self._py_capsule = None
            if self._ctypes_refs == 0 and getattr(self, "_handle", None) and self._handle.value and self._lib is not None:
                self._lib.bmo_user_dict_destroy(self._handle)
                self._handle = ctypes.c_void_p()

    def __del__(self) -> None:
        self.close()


class Workspace:
    """Internal reusable scratch workspace for the `ctypes` fallback backend.

    Both the default `abi3` backend and the `ctypes` fallback manage per-thread / pooled native
    workspaces automatically, so callers do not need to instantiate `Workspace` directly.
    """

    def __init__(self, lib: ctypes.CDLL) -> None:
        self._lib = lib
        self._handle = ctypes.c_void_p()
        st = self._lib.bmo_workspace_create(ctypes.byref(self._handle))
        if st != 0:
            raise BmoError(st, "Failed to create workspace")

    def close(self) -> None:
        if getattr(self, "_handle", None) and self._handle.value:
            self._lib.bmo_workspace_destroy(self._handle)
            self._handle = ctypes.c_void_p()

    def __del__(self) -> None:
        self.close()


class Analyzer:
    """Thread-safe Korean morphological analyzer backed by native `_bmo_py` (abi3) or `libbmo` (ctypes)."""

    def __init__(
        self,
        model_dir: Optional[Union[str, os.PathLike[str]]] = None,
        *,
        lib_path: Optional[Union[str, os.PathLike[str]]] = None,
        user_dict: Optional[Union[str, os.PathLike[str], UserDict]] = None,
    ) -> None:
        mdir = _resolve_model_dir(model_dir)
        self._owned_ud: Optional[UserDict] = None
        self._ud_ref: Optional[UserDict] = None
        self._py_ext: Any = None
        self._py_handle: Any = None
        self._lib: Optional[ctypes.CDLL] = None
        self._lex_buf: Optional[_MappedBuffer] = None
        self._mod_buf: Optional[_MappedBuffer] = None
        self._base_handle = ctypes.c_void_p()
        self._active_handle = ctypes.c_void_p()
        self._state_lock = threading.Lock()
        self._in_flight: int = 0
        self._ws_pool: List[Workspace] = []
        self._max_ws_pool: int = max(8, (os.cpu_count() or 1) * 4)
        self._ud_ctypes_acquired: bool = False
        self._default_opt: Optional[_CBmoOptions] = None
        self._pos_tags: List[str] = []
        self._closed: bool = False

        if lib_path is None and _NATIVE_EXT is not None:
            self._backend = "abi3"
            self._py_ext = _NATIVE_EXT
            ud_cap = None
            if user_dict is not None:
                if isinstance(user_dict, UserDict):
                    self._ud_ref = user_dict
                else:
                    self._owned_ud = UserDict(user_dict)
                    self._ud_ref = self._owned_ud
                ud_cap = self._ud_ref._ensure_native()
            self._py_handle = _NATIVE_EXT.open_analyzer(
                str(mdir / "bmo_lex.bin"),
                str(mdir / "bmo_model.bin"),
                ud_cap,
            )
            return

        self._backend = "ctypes"
        self._lib = _load_cdll(lib_path)
        self._default_opt = self._lib.bmo_options_default()
        self._lex_buf = _MappedBuffer(mdir / "bmo_lex.bin")
        try:
            self._mod_buf = _MappedBuffer(mdir / "bmo_model.bin")
        except Exception:
            self.close()
            raise
        for pid in range(64):
            p = self._lib.bmo_pos_name(pid, None)
            self._pos_tags.append(p.decode("ascii") if p else "UNK")

        st = self._lib.bmo_analyzer_open_bytes(
            self._lex_buf.ptr,
            self._lex_buf.length,
            self._mod_buf.ptr,
            self._mod_buf.length,
            ctypes.byref(self._base_handle),
        )
        if st != 0:
            self.close()
            raise BmoError(st, f"Failed to load model/lexicon from {mdir}")

        if user_dict is not None:
            try:
                if isinstance(user_dict, UserDict):
                    self._ud_ref = user_dict
                else:
                    self._owned_ud = UserDict(user_dict, lib=self._lib)
                    self._ud_ref = self._owned_ud
                ud_h = self._ud_ref._acquire_ctypes(self._lib)
                self._ud_ctypes_acquired = True
            except Exception:
                self.close()
                raise
            st = self._lib.bmo_analyzer_with_user_dict(
                self._base_handle,
                ud_h,
                ctypes.byref(self._active_handle),
            )
            if st != 0:
                self.close()
                raise BmoError(st, "Failed to attach user dictionary")
        else:
            self._active_handle = self._base_handle

    def _borrow_workspace(self) -> Workspace:
        with self._state_lock:
            if self._ws_pool:
                return self._ws_pool.pop()
        assert self._lib is not None
        return Workspace(self._lib)

    def _release_workspace_locked(self, ws: Workspace) -> None:
        if self._closed or len(self._ws_pool) >= self._max_ws_pool:
            ws.close()
        else:
            self._ws_pool.append(ws)

    def _release_ctypes_resources_locked(self) -> None:
        for ws in self._ws_pool:
            ws.close()
        self._ws_pool.clear()
        if getattr(self, "_active_handle", None) and self._active_handle.value and self._lib is not None:
            if self._active_handle.value != self._base_handle.value:
                self._lib.bmo_analyzer_destroy(self._active_handle)
            self._active_handle = ctypes.c_void_p()
        if getattr(self, "_base_handle", None) and self._base_handle.value and self._lib is not None:
            self._lib.bmo_analyzer_destroy(self._base_handle)
            self._base_handle = ctypes.c_void_p()
        if self._ud_ctypes_acquired and self._ud_ref is not None:
            self._ud_ctypes_acquired = False
            self._ud_ref._release_ctypes()
        if getattr(self, "_owned_ud", None) is not None:
            self._owned_ud.close()
            self._owned_ud = None
        self._ud_ref = None
        if getattr(self, "_mod_buf", None) is not None:
            self._mod_buf.close()
            self._mod_buf = None
        if getattr(self, "_lex_buf", None) is not None:
            self._lex_buf.close()
            self._lex_buf = None

    def analyze(
        self,
        text: str,
        *,
        decompound: str = "none",
        typo: Union[str, int] = "none",
        workspace: Optional[Workspace] = None,
    ) -> List[Token]:
        if self._closed:
            raise RuntimeError("BMO-ko Analyzer is already closed")
        if not isinstance(text, str):
            raise TypeError(f"text must be str, got {type(text).__name__}")
        dcode = DECOMPOUND_MODES.get(decompound)
        if dcode is None:
            raise ValueError(f"Invalid decompound mode '{decompound}' (expected one of {tuple(DECOMPOUND_MODES)})")
        typo_mask = _parse_typo_mode(typo)

        if self._backend == "abi3":
            if workspace is not None:
                raise TypeError("Explicit ctypes Workspace is only supported with the ctypes backend (lib_path=...)")
            h = self._py_handle
            if h is None:
                raise RuntimeError("BMO-ko Analyzer is already closed")
            if not text:
                return []
            return self._py_ext.analyze(h, text, dcode, typo_mask)

        if not text:
            return []

        with self._state_lock:
            if self._closed:
                raise RuntimeError("BMO-ko Analyzer is already closed")
            self._in_flight += 1
        borrowed_ws: Optional[Workspace] = None
        try:
            assert self._lib is not None
            if workspace is not None:
                ws = workspace
            else:
                borrowed_ws = self._borrow_workspace()
                ws = borrowed_ws
            raw = text.encode("utf-8")
            opt = _CBmoOptions()
            ctypes.memmove(ctypes.byref(opt), ctypes.byref(self._default_opt), ctypes.sizeof(_CBmoOptions))
            opt.decompound_mode = dcode
            opt.typo_mode = typo_mask

            toks_ptr = ctypes.POINTER(_CBmoToken)()
            count = ctypes.c_size_t(0)
            st = self._lib.bmo_analyze(
                self._active_handle,
                ws._handle,
                ctypes.cast(raw, ctypes.c_void_p),
                len(raw),
                ctypes.byref(opt),
                ctypes.byref(toks_ptr),
                ctypes.byref(count),
            )
            if st != 0:
                raise BmoError(st)

            out: List[Token] = []
            n = count.value
            pos_tags = self._pos_tags
            string_at = ctypes.string_at
            for i in range(n):
                ct = toks_ptr[i]
                form = string_at(ct.form_ptr, ct.form_len).decode("utf-8")
                pos = pos_tags[ct.pos] if ct.pos < len(pos_tags) else "UNK"
                out.append(
                    Token(
                        form=form,
                        pos=pos,
                        byte_start=ct.byte_start,
                        byte_end=ct.byte_end,
                        position_increment=ct.position_increment,
                        position_length=ct.position_length,
                        exact_offset=bool(ct.flags & BMO_TOKEN_FLAG_EXACT_OFFSET),
                        typo_corrected=bool(ct.flags & BMO_TOKEN_FLAG_TYPO_CORRECTED),
                    )
                )
            return out
        finally:
            with self._state_lock:
                if borrowed_ws is not None:
                    self._release_workspace_locked(borrowed_ws)
                self._in_flight -= 1
                if self._closed and self._in_flight == 0:
                    self._release_ctypes_resources_locked()

    def analyze_batch(
        self,
        texts: Iterable[str],
        *,
        decompound: str = "none",
        typo: Union[str, int] = "none",
        num_threads: int = 1,
    ) -> List[List[Token]]:
        if self._closed:
            raise RuntimeError("BMO-ko Analyzer is already closed")
        if not isinstance(num_threads, int) or isinstance(num_threads, bool) or num_threads < 0:
            raise ValueError(f"num_threads must be a non-negative int (0 = auto), got {num_threads!r}")
        dcode = DECOMPOUND_MODES.get(decompound)
        if dcode is None:
            raise ValueError(f"Invalid decompound mode '{decompound}' (expected one of {tuple(DECOMPOUND_MODES)})")
        typo_mask = _parse_typo_mode(typo)

        if self._backend == "abi3":
            h = self._py_handle
            if h is None:
                raise RuntimeError("BMO-ko Analyzer is already closed")
            return self._py_ext.analyze_batch(h, texts, dcode, typo_mask, int(num_threads))

        texts_list = list(texts)
        if not texts_list:
            return []
        eff_threads = (os.cpu_count() or 1) if num_threads == 0 else num_threads
        if eff_threads <= 1 or len(texts_list) <= 1:
            return [self.analyze(t, decompound=decompound, typo=typo) for t in texts_list]
        workers = min(eff_threads, len(texts_list))
        with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as ex:
            return list(ex.map(lambda s: self.analyze(s, decompound=decompound, typo=typo), texts_list))

    def analyze_streaming(
        self,
        text: str,
        callback: Callable[[Token], Any],
        *,
        decompound: str = "none",
        typo: Union[str, int] = "none",
    ) -> None:
        """Streams tokens from large documents in bounded ~256 KiB newline-aligned chunks (O(1) extra memory)."""
        if self._closed:
            raise RuntimeError("BMO-ko Analyzer is already closed")
        if not isinstance(text, str):
            raise TypeError(f"text must be str, got {type(text).__name__}")
        if not callable(callback):
            raise TypeError("callback must be callable")
        dcode = DECOMPOUND_MODES.get(decompound)
        if dcode is None:
            raise ValueError(f"Invalid decompound mode '{decompound}' (expected one of {tuple(DECOMPOUND_MODES)})")
        typo_mask = _parse_typo_mode(typo)
        if not text:
            return

        if self._backend == "abi3":
            h = self._py_handle
            if h is None:
                raise RuntimeError("BMO-ko Analyzer is already closed")
            self._py_ext.analyze_streaming(h, text, dcode, typo_mask, callback)
            return

        # True chunked O(1)-memory streaming for ctypes fallback (64K codepoints <= 256 KiB UTF-8 per chunk).
        chunk_target = 64 * 1024
        n_chars = len(text)
        c_start = 0
        byte_base = 0
        while c_start < n_chars:
            if self._closed:
                raise RuntimeError("BMO-ko Analyzer is already closed")
            if n_chars - c_start <= chunk_target:
                c_end = n_chars
            else:
                limit = c_start + chunk_target
                nl = text.rfind("\n", c_start, limit)
                if nl != -1:
                    c_end = nl + 1
                else:
                    ws_pos = max(text.rfind(" ", c_start, limit), text.rfind("\t", c_start, limit), text.rfind("\r", c_start, limit))
                    c_end = (ws_pos + 1) if ws_pos != -1 else limit
            chunk = text[c_start:c_end]
            chunk_toks = self.analyze(chunk, decompound=decompound, typo=typo)
            if byte_base == 0:
                for tok in chunk_toks:
                    if self._closed:
                        raise RuntimeError("BMO-ko Analyzer is already closed")
                    callback(tok)
            else:
                for tok in chunk_toks:
                    if self._closed:
                        raise RuntimeError("BMO-ko Analyzer is already closed")
                    callback(
                        Token(
                            form=tok.form,
                            pos=tok.pos,
                            byte_start=tok.byte_start + byte_base,
                            byte_end=tok.byte_end + byte_base,
                            position_increment=tok.position_increment,
                            position_length=tok.position_length,
                            exact_offset=tok.exact_offset,
                            typo_corrected=tok.typo_corrected,
                        )
                    )
            byte_base += len(chunk.encode("utf-8"))
            c_start = c_end

    def close(self) -> None:
        self._closed = True
        if getattr(self, "_py_handle", None) is not None and self._py_ext is not None:
            h = self._py_handle
            self._py_handle = None
            self._py_ext.close_analyzer(h)
        lock = getattr(self, "_state_lock", None)
        if lock is None:
            return
        with lock:
            if self._in_flight == 0:
                self._release_ctypes_resources_locked()

    def __enter__(self) -> "Analyzer":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()

    def __del__(self) -> None:
        self.close()


__all__ = ["Analyzer", "UserDict", "Token", "BmoError", "BMO_ABI_VERSION"]
