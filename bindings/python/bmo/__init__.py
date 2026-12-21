"""Python SDK (Apache-2.0) for the BMO-ko native C-ABI (`libbmo`)."""

from __future__ import annotations

import ctypes
import mmap
import os
import platform
import threading
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable, List, Optional, Union

BMO_ABI_VERSION = 1
BMO_TOKEN_FLAG_EXACT_OFFSET = 1
BMO_TOKEN_FLAG_TYPO_CORRECTED = 2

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
class Token:
    form: str
    pos: str
    byte_start: int
    byte_end: int
    position_increment: int = 1
    position_length: int = 1
    exact_offset: bool = True
    typo_corrected: bool = False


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
                    os.add_dll_directory(str(cand.parent))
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
        ctypes.c_char_p,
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
            self._aligned_fallback = None
            self.ptr = buf_ptr

    def close(self) -> None:
        self._aligned_fallback = None
        if getattr(self, "_mm", None) is not None:
            self._mm.close()
            self._mm = None
        if getattr(self, "_file", None) is not None:
            self._file.close()
            self._file = None


class UserDict:
    """Immutable compiled runtime user dictionary."""

    def __init__(
        self,
        tsv: Union[str, bytes, os.PathLike[str]],
        *,
        from_text: bool = False,
        lib: Optional[ctypes.CDLL] = None,
    ) -> None:
        self._lib = lib or _load_cdll()
        self._handle = ctypes.c_void_p()
        if isinstance(tsv, bytes):
            raw = tsv
        elif from_text:
            raw = str(tsv).encode("utf-8")
        else:
            raw = Path(tsv).read_bytes()
        buf = ctypes.create_string_buffer(raw, len(raw))
        st = self._lib.bmo_user_dict_open_tsv(ctypes.cast(buf, ctypes.c_void_p), len(raw), ctypes.byref(self._handle))
        if st != 0:
            raise BmoError(st, "Failed to compile user dictionary TSV")

    def close(self) -> None:
        if getattr(self, "_handle", None) and self._handle.value:
            self._lib.bmo_user_dict_destroy(self._handle)
            self._handle = ctypes.c_void_p()

    def __del__(self) -> None:
        self.close()


class Workspace:
    """Reusable per-thread scratch workspace."""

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
    """Thread-safe Korean morphological analyzer backed by `libbmo`."""

    def __init__(
        self,
        model_dir: Optional[Union[str, os.PathLike[str]]] = None,
        *,
        lib_path: Optional[Union[str, os.PathLike[str]]] = None,
        user_dict: Optional[Union[str, os.PathLike[str], UserDict]] = None,
    ) -> None:
        self._lib = _load_cdll(lib_path)
        mdir = _resolve_model_dir(model_dir)
        self._lex_buf = _MappedBuffer(mdir / "bmo_lex.bin")
        self._mod_buf = _MappedBuffer(mdir / "bmo_model.bin")
        self._base_handle = ctypes.c_void_p()
        self._active_handle = ctypes.c_void_p()
        self._owned_ud: Optional[UserDict] = None
        self._ud_ref: Optional[UserDict] = None
        self._tls = threading.local()
        self._pos_tags: List[str] = []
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
            if isinstance(user_dict, UserDict):
                self._ud_ref = user_dict
            else:
                self._owned_ud = UserDict(user_dict, lib=self._lib)
                self._ud_ref = self._owned_ud
            st = self._lib.bmo_analyzer_with_user_dict(
                self._base_handle,
                self._ud_ref._handle,
                ctypes.byref(self._active_handle),
            )
            if st != 0:
                self.close()
                raise BmoError(st, "Failed to attach user dictionary")
        else:
            self._active_handle = self._base_handle

    def _get_workspace(self) -> Workspace:
        ws = getattr(self._tls, "ws", None)
        if ws is None:
            ws = Workspace(self._lib)
            self._tls.ws = ws
        return ws

    def analyze(
        self,
        text: str,
        *,
        decompound: str = "none",
        typo: Union[str, int] = "none",
        workspace: Optional[Workspace] = None,
    ) -> List[Token]:
        if not text:
            return []
        if decompound not in DECOMPOUND_MODES:
            raise ValueError(f"Invalid decompound mode '{decompound}' (expected one of {tuple(DECOMPOUND_MODES)})")
        typo_mask = _parse_typo_mode(typo)

        ws = workspace or self._get_workspace()
        raw = text.encode("utf-8")
        opt = self._lib.bmo_options_default()
        opt.decompound_mode = DECOMPOUND_MODES[decompound]
        opt.typo_mode = typo_mask

        toks_ptr = ctypes.POINTER(_CBmoToken)()
        count = ctypes.c_size_t(0)
        st = self._lib.bmo_analyze(
            self._active_handle,
            ws._handle,
            raw,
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
        for i in range(n):
            ct = toks_ptr[i]
            form = ctypes.string_at(ct.form_ptr, ct.form_len).decode("utf-8")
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

    def analyze_batch(
        self,
        texts: Iterable[str],
        *,
        decompound: str = "none",
        typo: Union[str, int] = "none",
    ) -> List[List[Token]]:
        ws = self._get_workspace()
        return [self.analyze(t, decompound=decompound, typo=typo, workspace=ws) for t in texts]

    def close(self) -> None:
        ws = getattr(getattr(self, "_tls", None), "ws", None)
        if ws is not None:
            ws.close()
            self._tls.ws = None
        if getattr(self, "_active_handle", None) and self._active_handle.value:
            if self._active_handle.value != self._base_handle.value:
                self._lib.bmo_analyzer_destroy(self._active_handle)
            self._active_handle = ctypes.c_void_p()
        if getattr(self, "_base_handle", None) and self._base_handle.value:
            self._lib.bmo_analyzer_destroy(self._base_handle)
            self._base_handle = ctypes.c_void_p()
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

    def __enter__(self) -> "Analyzer":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()

    def __del__(self) -> None:
        self.close()


__all__ = ["Analyzer", "UserDict", "Workspace", "Token", "BmoError", "BMO_ABI_VERSION"]
