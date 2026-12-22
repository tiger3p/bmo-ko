//! Low-level dynamic C ABI (`include/bmo.h`, `BMO_ABI_VERSION = 1`) loader.

use crate::BmoError;
use libloading::Library;
use std::collections::HashMap;
use std::ffi::{c_char, c_void, CStr};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock};

pub(crate) const EXPECTED_ABI_VERSION: u32 = 1;
pub(crate) const FLAG_EXACT_OFFSET: u8 = 1;
pub(crate) const FLAG_TYPO_CORRECTED: u8 = 2;

#[repr(C)]
pub(crate) struct BmoAnalyzerRaw {
    _private: [u8; 0],
}

#[repr(C)]
pub(crate) struct BmoUserDictRaw {
    _private: [u8; 0],
}

#[repr(C)]
pub(crate) struct BmoWorkspaceRaw {
    _private: [u8; 0],
}

#[repr(C)]
#[derive(Copy, Clone)]
pub(crate) struct BmoOptionsRaw {
    pub decompound_mode: u8,
    pub max_depth: u8,
    pub typo_mode: u8,
    pub _reserved: u8,
    pub min_parent_len: u32,
    pub max_score_drop: f32,
    pub min_avg_edge_score: f32,
    pub min_1char_nng_log_prior: f32,
}

#[repr(C)]
#[derive(Copy, Clone)]
pub(crate) struct BmoTokenRaw {
    pub form_ptr: *const c_char,
    pub form_len: usize,
    pub byte_start: u32,
    pub byte_end: u32,
    pub position_increment: u16,
    pub position_length: u16,
    pub pos: u8,
    pub flags: u8,
    pub _reserved: [u8; 2],
}

pub(crate) fn intern_pos_tag(s: &str) -> &'static str {
    match s {
        "PAD" => "PAD",
        "NNG" => "NNG",
        "NNP" => "NNP",
        "NNB" => "NNB",
        "NP" => "NP",
        "NR" => "NR",
        "VV" => "VV",
        "VA" => "VA",
        "VX" => "VX",
        "VCP" => "VCP",
        "VCN" => "VCN",
        "MM" => "MM",
        "MAG" => "MAG",
        "MAJ" => "MAJ",
        "IC" => "IC",
        "JKS" => "JKS",
        "JKC" => "JKC",
        "JKG" => "JKG",
        "JKO" => "JKO",
        "JKB" => "JKB",
        "JKV" => "JKV",
        "JKQ" => "JKQ",
        "JX" => "JX",
        "JC" => "JC",
        "EP" => "EP",
        "EF" => "EF",
        "EC" => "EC",
        "ETN" => "ETN",
        "ETM" => "ETM",
        "XPN" => "XPN",
        "XSN" => "XSN",
        "XSV" => "XSV",
        "XSA" => "XSA",
        "XR" => "XR",
        "SF" => "SF",
        "SE" => "SE",
        "SSO" => "SSO",
        "SSC" => "SSC",
        "SC" => "SC",
        "SY" => "SY",
        "SL" => "SL",
        "SH" => "SH",
        "SN" => "SN",
        "OTHER" => "OTHER",
        "BOS" => "BOS",
        "EOS" => "EOS",
        "SP" => "SP",
        "SS" => "SS",
        "SO" => "SO",
        "SW" => "SW",
        other => Box::leak(other.to_owned().into_boxed_str()),
    }
}

pub(crate) struct NativeLib {
    _lib: Library,
    pub default_options: BmoOptionsRaw,
    pub analyzer_open_bytes: unsafe extern "C" fn(
        *const u8,
        usize,
        *const u8,
        usize,
        *mut *mut BmoAnalyzerRaw,
    ) -> i32,
    pub analyzer_with_user_dict: unsafe extern "C" fn(
        *const BmoAnalyzerRaw,
        *const BmoUserDictRaw,
        *mut *mut BmoAnalyzerRaw,
    ) -> i32,
    pub analyzer_destroy: unsafe extern "C" fn(*mut BmoAnalyzerRaw),
    pub user_dict_open_tsv:
        unsafe extern "C" fn(*const u8, usize, *mut *mut BmoUserDictRaw) -> i32,
    pub user_dict_destroy: unsafe extern "C" fn(*mut BmoUserDictRaw),
    pub workspace_create: unsafe extern "C" fn(*mut *mut BmoWorkspaceRaw) -> i32,
    pub workspace_destroy: unsafe extern "C" fn(*mut BmoWorkspaceRaw),
    pub analyze: unsafe extern "C" fn(
        *const BmoAnalyzerRaw,
        *mut BmoWorkspaceRaw,
        *const c_char,
        usize,
        *const BmoOptionsRaw,
        *mut *const BmoTokenRaw,
        *mut usize,
    ) -> i32,
    pub pos_names: [&'static str; 64],
}

// SAFETY: All function pointers inside `NativeLib` are stateless C ABI entrypoints
// backed by `_lib` kept alive for the lifetime of `NativeLib`.
unsafe impl Send for NativeLib {}
unsafe impl Sync for NativeLib {}

static GLOBAL_LIB: Mutex<Option<Arc<NativeLib>>> = Mutex::new(None);
static EXPLICIT_LIBS: OnceLock<Mutex<HashMap<PathBuf, Arc<NativeLib>>>> = OnceLock::new();

pub(crate) fn load_default_lib() -> Result<Arc<NativeLib>, BmoError> {
    let mut guard = GLOBAL_LIB
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if let Some(lib) = guard.as_ref() {
        return Ok(Arc::clone(lib));
    }
    let loaded = Arc::new(load_lib_from_candidates(None)?);
    *guard = Some(Arc::clone(&loaded));
    Ok(loaded)
}

pub(crate) fn load_explicit_lib(path: &Path) -> Result<Arc<NativeLib>, BmoError> {
    let key = std::fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf());
    let map_lock = EXPLICIT_LIBS.get_or_init(|| Mutex::new(HashMap::new()));
    let mut map = map_lock
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if let Some(existing) = map.get(&key) {
        return Ok(Arc::clone(existing));
    }
    let loaded = Arc::new(load_lib_from_candidates(Some(&key))?);
    map.insert(key, Arc::clone(&loaded));
    Ok(loaded)
}

fn default_lib_filename() -> &'static str {
    if cfg!(target_os = "macos") {
        "libbmo.dylib"
    } else if cfg!(target_os = "windows") {
        "bmo.dll"
    } else {
        "libbmo.so"
    }
}

fn load_lib_from_candidates(explicit: Option<&Path>) -> Result<NativeLib, BmoError> {
    let mut candidates: Vec<PathBuf> = Vec::new();
    if let Some(p) = explicit {
        candidates.push(p.to_path_buf());
    } else {
        if let Ok(env_path) = std::env::var("BMO_LIB_PATH") {
            if !env_path.is_empty() {
                candidates.push(PathBuf::from(env_path));
            }
        }
        let name = default_lib_filename();
        if let Some(cache) = crate::default_cache_dir() {
            candidates.push(cache.join("lib").join(name));
            candidates.push(cache.join(name));
        }
        candidates.push(PathBuf::from("lib").join(name));
        candidates.push(PathBuf::from("zig-out").join("lib").join(name));
        candidates.push(PathBuf::from(name));
    }

    let mut last_err = String::new();
    for cand in &candidates {
        // SAFETY: Loading the user-configured or standard BMO-ko C ABI shared library.
        match unsafe { Library::new(cand) } {
            Ok(lib) => return resolve_symbols(lib),
            Err(e) => last_err = format!("{}: {e}", cand.display()),
        }
    }

    Err(BmoError::LibraryLoad(format!(
        "Could not load `{}` (last error: {last_err}). Download prebuilt libbmo from \
         https://github.com/tiger3p/bmo-ko/releases and set BMO_LIB_PATH or pass lib_path.",
        default_lib_filename()
    )))
}

fn resolve_symbols(lib: Library) -> Result<NativeLib, BmoError> {
    macro_rules! sym {
        ($name:literal, $ty:ty) => {{
            // SAFETY: Symbol names and C signatures match `include/bmo.h` ABI v1.
            let s: libloading::Symbol<'_, $ty> = unsafe {
                lib.get($name)
                    .map_err(|e| BmoError::LibraryLoad(format!("Missing symbol: {e}")))?
            };
            *s
        }};
    }

    let abi_version = sym!(b"bmo_abi_version\0", unsafe extern "C" fn() -> u32);
    // SAFETY: Pure version query returning constant ABI integer.
    let actual_abi = unsafe { abi_version() };
    if actual_abi != EXPECTED_ABI_VERSION {
        return Err(BmoError::AbiMismatch {
            expected: EXPECTED_ABI_VERSION,
            actual: actual_abi,
        });
    }

    let pos_name = sym!(
        b"bmo_pos_name\0",
        unsafe extern "C" fn(u8, *mut usize) -> *const c_char
    );
    let mut pos_names: [&'static str; 64] = ["UNK"; 64];
    for id in 0u8..64u8 {
        let mut len: usize = 0;
        // SAFETY: `bmo_pos_name` returns a static NUL-terminated ASCII POS tag or NULL.
        let ptr = unsafe { pos_name(id, &mut len) };
        if !ptr.is_null() {
            // SAFETY: Valid NUL-terminated static UTF-8 string.
            if let Ok(s) = unsafe { CStr::from_ptr(ptr) }.to_str() {
                pos_names[id as usize] = intern_pos_tag(s);
            }
        }
    }

    let options_default_fn = sym!(b"bmo_options_default\0", unsafe extern "C" fn() -> BmoOptionsRaw);
    // SAFETY: Pure value constructor returning default `bmo_options_t`.
    let default_options = unsafe { options_default_fn() };

    Ok(NativeLib {
        default_options,
        analyzer_open_bytes: sym!(
            b"bmo_analyzer_open_bytes\0",
            unsafe extern "C" fn(
                *const u8,
                usize,
                *const u8,
                usize,
                *mut *mut BmoAnalyzerRaw,
            ) -> i32
        ),
        analyzer_with_user_dict: sym!(
            b"bmo_analyzer_with_user_dict\0",
            unsafe extern "C" fn(
                *const BmoAnalyzerRaw,
                *const BmoUserDictRaw,
                *mut *mut BmoAnalyzerRaw,
            ) -> i32
        ),
        analyzer_destroy: sym!(
            b"bmo_analyzer_destroy\0",
            unsafe extern "C" fn(*mut BmoAnalyzerRaw)
        ),
        user_dict_open_tsv: sym!(
            b"bmo_user_dict_open_tsv\0",
            unsafe extern "C" fn(*const u8, usize, *mut *mut BmoUserDictRaw) -> i32
        ),
        user_dict_destroy: sym!(
            b"bmo_user_dict_destroy\0",
            unsafe extern "C" fn(*mut BmoUserDictRaw)
        ),
        workspace_create: sym!(
            b"bmo_workspace_create\0",
            unsafe extern "C" fn(*mut *mut BmoWorkspaceRaw) -> i32
        ),
        workspace_destroy: sym!(
            b"bmo_workspace_destroy\0",
            unsafe extern "C" fn(*mut BmoWorkspaceRaw)
        ),
        analyze: sym!(
            b"bmo_analyze\0",
            unsafe extern "C" fn(
                *const BmoAnalyzerRaw,
                *mut BmoWorkspaceRaw,
                *const c_char,
                usize,
                *const BmoOptionsRaw,
                *mut *const BmoTokenRaw,
                *mut usize,
            ) -> i32
        ),
        pos_names,
        _lib: lib,
    })
}

pub(crate) fn status_to_error(code: i32) -> BmoError {
    let msg = match code {
        -1 => "invalid argument",
        -2 => "out of memory",
        -3 => "invalid binary magic",
        -4 => "unsupported binary format version",
        -5 => "truncated binary data",
        -6 => "buffer is not 64-byte aligned",
        -7 => "invalid binary format",
        -8 => "invalid user dictionary TSV",
        -9 => "input exceeds maximum size limit",
        _ => "internal error",
    };
    BmoError::Native { code, message: msg }
}

// Keep `c_void` imported only if needed by future extensions.
#[allow(dead_code)]
type _OpaquePtr = *mut c_void;
