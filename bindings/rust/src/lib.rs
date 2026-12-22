//! Safe, thread-safe Rust bindings for **BMO-ko**, a fast native Korean morphological analyzer.
//!
//! # Architecture & Safety
//! - `Analyzer` is immutable (`Send + Sync + Clone`), backed by read-only zero-copy `mmap`
//!   (`bmo_lex.bin`, `bmo_model.bin`) and keeps any attached `UserDict` alive via `Arc`.
//! - Convenience methods (`analyze`, `analyze_with_options`) borrow reusable native workspaces
//!   from a bounded pool (`max = max(8, 4 * cpus)`), making them safe under high-concurrency
//!   Tokio / async workloads without unbounded workspace accumulation.
//! - Latency-critical loops can also hold an explicit per-thread [`Workspace`] and call
//!   [`Analyzer::analyze_with_workspace`].

mod ffi;

use crate::ffi::{
    BmoAnalyzerRaw, BmoOptionsRaw, BmoTokenRaw, BmoUserDictRaw, BmoWorkspaceRaw, NativeLib,
    FLAG_EXACT_OFFSET, FLAG_TYPO_CORRECTED,
};
use memmap2::Mmap;
use std::cell::Cell;
use std::ffi::c_char;
use std::fmt;
use std::fs::File;
use std::marker::PhantomData;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

/// Errors returned by BMO-ko initialization or analysis.
#[derive(Debug)]
pub enum BmoError {
    Io(std::io::Error),
    LibraryLoad(String),
    AbiMismatch { expected: u32, actual: u32 },
    Native { code: i32, message: &'static str },
    InvalidArgument(String),
}

impl fmt::Display for BmoError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            BmoError::Io(e) => write!(f, "I/O error: {e}"),
            BmoError::LibraryLoad(m) => write!(f, "failed to load libbmo: {m}"),
            BmoError::AbiMismatch { expected, actual } => {
                write!(f, "libbmo ABI mismatch: expected {expected}, got {actual}")
            }
            BmoError::Native { code, message } => write!(f, "BMO error ({code}): {message}"),
            BmoError::InvalidArgument(m) => write!(f, "invalid argument: {m}"),
        }
    }
}

impl std::error::Error for BmoError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            BmoError::Io(e) => Some(e),
            _ => None,
        }
    }
}

impl From<std::io::Error> for BmoError {
    fn from(e: std::io::Error) -> Self {
        BmoError::Io(e)
    }
}

/// Compound noun decompounding mode for search indexing.
#[derive(Debug, Copy, Clone, Eq, PartialEq, Default)]
pub enum DecompoundMode {
    /// Preserve lexicalized compound nouns as-is.
    #[default]
    None = 0,
    /// Emit both the original compound and its constituent sub-nouns (recommended for search).
    Mixed = 1,
    /// Emit constituent sub-nouns only.
    Discard = 2,
}

/// Opt-in runtime typo recovery bitmask.
#[derive(Debug, Copy, Clone, Eq, PartialEq, Default)]
pub struct TypoMode(u8);

impl TypoMode {
    pub const NONE: Self = Self(0);
    pub const BASIC: Self = Self(1 << 0);
    pub const COLLOQUIAL: Self = Self((1 << 0) | (1 << 1));
    pub const CONTINUAL: Self = Self(1 << 2);
    pub const LENGTHENING: Self = Self(1 << 3);
    pub const FULL: Self = Self((1 << 0) | (1 << 1) | (1 << 2) | (1 << 3));

    /// Combines two typo recovery flags.
    pub const fn union(self, other: Self) -> Self {
        Self((self.0 | other.0) & 0x0F)
    }

    /// Creates from a raw bitmask (`0..=15`).
    pub const fn from_bits(bits: u8) -> Option<Self> {
        if bits <= 0x0F {
            Some(Self(bits))
        } else {
            None
        }
    }

    pub const fn bits(self) -> u8 {
        self.0
    }
}

/// Per-call analysis options.
#[derive(Debug, Copy, Clone, Default)]
pub struct AnalyzeOptions {
    pub decompound: DecompoundMode,
    pub typo: TypoMode,
}

impl AnalyzeOptions {
    pub const fn new(decompound: DecompoundMode, typo: TypoMode) -> Self {
        Self { decompound, typo }
    }
}

/// Analyzed morpheme token with UTF-8 byte offsets and search token-graph metadata.
#[derive(Debug, Clone, Eq, PartialEq)]
pub struct Token {
    pub form: String,
    pub pos: String,
    pub byte_start: usize,
    pub byte_end: usize,
    pub position_increment: u16,
    pub position_length: u16,
    pub exact_offset: bool,
    pub typo_corrected: bool,
}

/// Zero-allocation borrowed token view yielded by [`Analyzer::analyze_borrowed`] and
/// [`Analyzer::analyze_borrowed_with_workspace`].
///
/// `form` borrows directly from the native workspace / lexicon / input text for the duration
/// of the callback, and `pos` is a `&'static str` tag (zero heap allocations per token).
#[derive(Debug, Copy, Clone, Eq, PartialEq)]
pub struct TokenRef<'a> {
    pub form: &'a str,
    pub pos: &'static str,
    pub byte_start: usize,
    pub byte_end: usize,
    pub position_increment: u16,
    pub position_length: u16,
    pub exact_offset: bool,
    pub typo_corrected: bool,
}

impl<'a> TokenRef<'a> {
    /// Converts this borrowed view into an owned [`Token`].
    #[inline]
    pub fn to_owned_token(self) -> Token {
        Token {
            form: self.form.to_owned(),
            pos: self.pos.to_owned(),
            byte_start: self.byte_start,
            byte_end: self.byte_end,
            position_increment: self.position_increment,
            position_length: self.position_length,
            exact_offset: self.exact_offset,
            typo_corrected: self.typo_corrected,
        }
    }
}

/// Returns the user-isolated cache directory (`BMO_CACHE_DIR` -> XDG/OS cache dir).
/// Never uses a shared fixed path under `/tmp` to avoid multi-user permission conflicts.
pub fn default_cache_dir() -> Option<PathBuf> {
    if let Ok(custom) = std::env::var("BMO_CACHE_DIR") {
        if !custom.is_empty() {
            return Some(PathBuf::from(custom));
        }
    }
    if cfg!(target_os = "macos") {
        return std::env::var_os("HOME").map(|h| PathBuf::from(h).join("Library/Caches/bmo-ko"));
    }
    if cfg!(target_os = "windows") {
        return std::env::var_os("LOCALAPPDATA").map(|d| PathBuf::from(d).join("bmo-ko"));
    }
    if let Ok(xdg) = std::env::var("XDG_CACHE_HOME") {
        if !xdg.is_empty() {
            return Some(PathBuf::from(xdg).join("bmo-ko"));
        }
    }
    std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".cache/bmo-ko"))
}

struct UserDictInner {
    lib: Arc<NativeLib>,
    raw: *mut BmoUserDictRaw,
}

// SAFETY: `bmo_user_dict_t` is immutable after construction and thread-safe per `include/bmo.h`.
unsafe impl Send for UserDictInner {}
unsafe impl Sync for UserDictInner {}

impl Drop for UserDictInner {
    fn drop(&mut self) {
        if !self.raw.is_null() {
            // SAFETY: Valid handle created by `bmo_user_dict_open_tsv`; all analyzers holding
            // this `Arc<UserDictInner>` have already been dropped.
            unsafe { (self.lib.user_dict_destroy)(self.raw) };
            self.raw = std::ptr::null_mut();
        }
    }
}

/// Immutable compiled runtime user dictionary (thread-safe, cloneable via `Arc`).
#[derive(Clone)]
pub struct UserDict {
    inner: Arc<UserDictInner>,
}

impl UserDict {
    /// Compiles a user dictionary from UTF-8 TSV text.
    pub fn from_tsv_str(tsv: &str) -> Result<Self, BmoError> {
        let lib = ffi::load_default_lib()?;
        Self::from_tsv_with_lib(lib, tsv.as_bytes())
    }

    /// Compiles a user dictionary from a UTF-8 TSV file path.
    pub fn from_tsv_file(path: impl AsRef<Path>) -> Result<Self, BmoError> {
        let content = std::fs::read_to_string(path)?;
        Self::from_tsv_str(&content)
    }

    pub(crate) fn from_tsv_with_lib(lib: Arc<NativeLib>, tsv: &[u8]) -> Result<Self, BmoError> {
        let mut raw: *mut BmoUserDictRaw = std::ptr::null_mut();
        // SAFETY: `tsv` pointer and length are valid for the duration of the call.
        let status = unsafe { (lib.user_dict_open_tsv)(tsv.as_ptr(), tsv.len(), &mut raw) };
        if status != 0 || raw.is_null() {
            return Err(ffi::status_to_error(status));
        }
        Ok(Self {
            inner: Arc::new(UserDictInner { lib, raw }),
        })
    }
}

/// Reusable per-thread native analysis workspace (`Send`, `!Sync`).
pub struct Workspace {
    lib: Arc<NativeLib>,
    raw: *mut BmoWorkspaceRaw,
    _not_sync: PhantomData<Cell<()>>,
}

// SAFETY: A workspace may be moved across threads (e.g., inside a pool) as long as it is never
// accessed concurrently (`!Sync` enforced by `PhantomData<Cell<()>>`).
unsafe impl Send for Workspace {}

impl Workspace {
    fn new_with_lib(lib: Arc<NativeLib>) -> Result<Self, BmoError> {
        let mut raw: *mut BmoWorkspaceRaw = std::ptr::null_mut();
        // SAFETY: Allocates an independent `bmo_workspace_t`.
        let status = unsafe { (lib.workspace_create)(&mut raw) };
        if status != 0 || raw.is_null() {
            return Err(ffi::status_to_error(status));
        }
        Ok(Self {
            lib,
            raw,
            _not_sync: PhantomData,
        })
    }
}

impl Drop for Workspace {
    fn drop(&mut self) {
        if !self.raw.is_null() {
            // SAFETY: Valid workspace handle owned exclusively by `self`.
            unsafe { (self.lib.workspace_destroy)(self.raw) };
            self.raw = std::ptr::null_mut();
        }
    }
}

struct BackingModels {
    lib: Arc<NativeLib>,
    _lex_mmap: Mmap,
    _model_mmap: Mmap,
    base_raw: *mut BmoAnalyzerRaw,
}

// SAFETY: Read-only mmaps and immutable `bmo_analyzer_t` are safe to share across threads.
unsafe impl Send for BackingModels {}
unsafe impl Sync for BackingModels {}

impl Drop for BackingModels {
    fn drop(&mut self) {
        if !self.base_raw.is_null() {
            // SAFETY: Destroyed before `_lex_mmap` and `_model_mmap` are unmapped.
            unsafe { (self.lib.analyzer_destroy)(self.base_raw) };
            self.base_raw = std::ptr::null_mut();
        }
    }
}

struct AnalyzerInner {
    backing: Arc<BackingModels>,
    _user_dict: Option<Arc<UserDictInner>>,
    active_raw: *mut BmoAnalyzerRaw,
    owns_active: bool,
    ws_pool: Mutex<Vec<Workspace>>,
    max_pool: usize,
}

// SAFETY: `bmo_analyzer_t` is immutable and thread-safe; `ws_pool` is synchronized by `Mutex`.
unsafe impl Send for AnalyzerInner {}
unsafe impl Sync for AnalyzerInner {}

impl Drop for AnalyzerInner {
    fn drop(&mut self) {
        // Deterministically release all pooled workspaces before destroying the analyzer.
        if let Ok(mut pool) = self.ws_pool.lock() {
            pool.clear();
        }
        if self.owns_active && !self.active_raw.is_null() {
            // SAFETY: `active_raw` is a derived handle distinct from `backing.base_raw`,
            // destroyed while `backing` and `_user_dict` are still alive.
            unsafe { (self.backing.lib.analyzer_destroy)(self.active_raw) };
            self.active_raw = std::ptr::null_mut();
        }
    }
}

/// Immutable, thread-safe BMO-ko Korean morphological analyzer (`Send + Sync + Clone`).
#[derive(Clone)]
pub struct Analyzer {
    inner: Arc<AnalyzerInner>,
}

fn default_max_pool_size() -> usize {
    std::thread::available_parallelism()
        .map(|n| n.get().saturating_mul(4))
        .unwrap_or(8)
        .max(8)
}

fn map_read_only_aligned(path: &Path) -> Result<Mmap, BmoError> {
    let file = File::open(path)?;
    // SAFETY: Read-only mapping of immutable BMO-ko binary model file.
    let mmap = unsafe { Mmap::map(&file)? };
    if mmap.is_empty() {
        return Err(BmoError::InvalidArgument(format!(
            "Model file is empty: {}",
            path.display()
        )));
    }
    if (mmap.as_ptr() as usize) & 63 != 0 {
        return Err(BmoError::Native {
            code: -6,
            message: "mmap buffer is not 64-byte aligned",
        });
    }
    Ok(mmap)
}

impl Analyzer {
    /// Opens an analyzer from a directory containing `bmo_lex.bin` and `bmo_model.bin`.
    pub fn open(model_dir: impl AsRef<Path>) -> Result<Self, BmoError> {
        let lib = ffi::load_default_lib()?;
        Self::open_with_lib(model_dir.as_ref(), lib)
    }

    /// Opens an analyzer using an explicit path to `libbmo.{dylib,so}` / `bmo.dll`.
    pub fn open_with_lib_path(
        model_dir: impl AsRef<Path>,
        lib_path: impl AsRef<Path>,
    ) -> Result<Self, BmoError> {
        let lib = ffi::load_explicit_lib(lib_path.as_ref())?;
        Self::open_with_lib(model_dir.as_ref(), lib)
    }

    fn open_with_lib(model_dir: &Path, lib: Arc<NativeLib>) -> Result<Self, BmoError> {
        let lex_mmap = map_read_only_aligned(&model_dir.join("bmo_lex.bin"))?;
        let model_mmap = map_read_only_aligned(&model_dir.join("bmo_model.bin"))?;

        let mut base_raw: *mut BmoAnalyzerRaw = std::ptr::null_mut();
        // SAFETY: Both mmaps are 64-byte aligned and live inside `BackingModels` longer than `base_raw`.
        let status = unsafe {
            (lib.analyzer_open_bytes)(
                lex_mmap.as_ptr(),
                lex_mmap.len(),
                model_mmap.as_ptr(),
                model_mmap.len(),
                &mut base_raw,
            )
        };
        if status != 0 || base_raw.is_null() {
            return Err(ffi::status_to_error(status));
        }

        let backing = Arc::new(BackingModels {
            lib,
            _lex_mmap: lex_mmap,
            _model_mmap: model_mmap,
            base_raw,
        });
        let max_pool = default_max_pool_size();
        Ok(Self {
            inner: Arc::new(AnalyzerInner {
                active_raw: backing.base_raw,
                owns_active: false,
                backing,
                _user_dict: None,
                ws_pool: Mutex::new(Vec::new()),
                max_pool,
            }),
        })
    }

    /// Compiles a runtime user dictionary using the same loaded `libbmo` instance as this analyzer.
    pub fn compile_user_dict(&self, tsv: &str) -> Result<UserDict, BmoError> {
        UserDict::from_tsv_with_lib(Arc::clone(&self.inner.backing.lib), tsv.as_bytes())
    }

    /// Returns a lightweight derived analyzer sharing the same mmap'd models with `dict` attached.
    pub fn with_user_dict(&self, dict: &UserDict) -> Result<Self, BmoError> {
        if !Arc::ptr_eq(&self.inner.backing.lib, &dict.inner.lib) {
            return Err(BmoError::InvalidArgument(
                "UserDict was loaded from a different libbmo instance; use Analyzer::compile_user_dict".to_string(),
            ));
        }
        let mut derived: *mut BmoAnalyzerRaw = std::ptr::null_mut();
        // SAFETY: `backing.base_raw` and `dict.inner.raw` are kept alive by `Arc` inside the returned `Analyzer`.
        let status = unsafe {
            (self.inner.backing.lib.analyzer_with_user_dict)(
                self.inner.backing.base_raw,
                dict.inner.raw,
                &mut derived,
            )
        };
        if status != 0 || derived.is_null() {
            return Err(ffi::status_to_error(status));
        }
        Ok(Self {
            inner: Arc::new(AnalyzerInner {
                backing: Arc::clone(&self.inner.backing),
                _user_dict: Some(Arc::clone(&dict.inner)),
                active_raw: derived,
                owns_active: true,
                ws_pool: Mutex::new(Vec::new()),
                max_pool: self.inner.max_pool,
            }),
        })
    }

    /// Allocates an explicit reusable [`Workspace`] for tight single-thread loops.
    pub fn create_workspace(&self) -> Result<Workspace, BmoError> {
        Workspace::new_with_lib(Arc::clone(&self.inner.backing.lib))
    }

    /// Analyzes UTF-8 text with default options (`DecompoundMode::None`, `TypoMode::NONE`).
    pub fn analyze(&self, text: &str) -> Result<Vec<Token>, BmoError> {
        self.analyze_with_options(text, AnalyzeOptions::default())
    }

    /// Analyzes UTF-8 text using the internal bounded workspace pool (safe under async/multi-thread).
    pub fn analyze_with_options(
        &self,
        text: &str,
        options: AnalyzeOptions,
    ) -> Result<Vec<Token>, BmoError> {
        if text.is_empty() {
            return Ok(Vec::new());
        }
        let mut ws = self.borrow_workspace()?;
        let res = self.analyze_with_workspace(&mut ws, text, options);
        self.return_workspace(ws);
        res
    }

    /// Analyzes UTF-8 text using a caller-owned reusable [`Workspace`].
    pub fn analyze_with_workspace(
        &self,
        ws: &mut Workspace,
        text: &str,
        options: AnalyzeOptions,
    ) -> Result<Vec<Token>, BmoError> {
        let mut tokens = Vec::new();
        self.analyze_into(ws, text, options, &mut tokens)?;
        Ok(tokens)
    }

    /// Analyzes UTF-8 text into a caller-provided reusable `Vec<Token>` (cleared before writing).
    pub fn analyze_into(
        &self,
        ws: &mut Workspace,
        text: &str,
        options: AnalyzeOptions,
        out: &mut Vec<Token>,
    ) -> Result<(), BmoError> {
        out.clear();
        if !Arc::ptr_eq(&self.inner.backing.lib, &ws.lib) {
            return Err(BmoError::InvalidArgument(
                "Workspace was created from a different libbmo instance; use Analyzer::create_workspace".to_string(),
            ));
        }
        if text.is_empty() {
            return Ok(());
        }
        let lib = &self.inner.backing.lib;
        let mut raw_opt: BmoOptionsRaw = lib.default_options;
        raw_opt.decompound_mode = options.decompound as u8;
        raw_opt.typo_mode = options.typo.bits();

        let mut out_ptr: *const BmoTokenRaw = std::ptr::null();
        let mut out_count: usize = 0;

        // SAFETY: `active_raw` is immutable, `ws.raw` is exclusively borrowed (`&mut Workspace`),
        // and `text` stays valid until all token strings are copied into owned `Token`s below.
        let status = unsafe {
            (lib.analyze)(
                self.inner.active_raw,
                ws.raw,
                text.as_ptr() as *const c_char,
                text.len(),
                &raw_opt,
                &mut out_ptr,
                &mut out_count,
            )
        };
        if status != 0 {
            return Err(ffi::status_to_error(status));
        }
        if out_count == 0 || out_ptr.is_null() {
            return Ok(());
        }

        // SAFETY: `out_ptr` points to `out_count` valid `bmo_token_t` entries owned by `ws`.
        let raw_slice = unsafe { std::slice::from_raw_parts(out_ptr, out_count) };
        out.reserve(out_count);
        let pos_names = &lib.pos_names;
        for raw in raw_slice {
            let form_str = if raw.form_len == 0 || raw.form_ptr.is_null() {
                ""
            } else {
                let bytes = unsafe { std::slice::from_raw_parts(raw.form_ptr as *const u8, raw.form_len) };
                std::str::from_utf8(bytes).map_err(|_| BmoError::Native {
                    code: -10,
                    message: "invalid UTF-8 token returned by native library",
                })?
            };
            let pos = if (raw.pos as usize) < pos_names.len() {
                pos_names[raw.pos as usize]
            } else {
                "UNK"
            };
            out.push(Token {
                form: form_str.to_owned(),
                pos: pos.to_owned(),
                byte_start: raw.byte_start as usize,
                byte_end: raw.byte_end as usize,
                position_increment: raw.position_increment,
                position_length: raw.position_length,
                exact_offset: (raw.flags & FLAG_EXACT_OFFSET) != 0,
                typo_corrected: (raw.flags & FLAG_TYPO_CORRECTED) != 0,
            });
        }
        Ok(())
    }

    /// Zero-allocation analysis using the internal bounded workspace pool.
    /// Yields [`TokenRef`] slices directly into the native buffer without allocating `String` or `Vec`.
    pub fn analyze_borrowed<F>(
        &self,
        text: &str,
        options: AnalyzeOptions,
        f: F,
    ) -> Result<(), BmoError>
    where
        F: FnMut(TokenRef<'_>),
    {
        if text.is_empty() {
            return Ok(());
        }
        let mut ws = self.borrow_workspace()?;
        let res = self.analyze_borrowed_with_workspace(&mut ws, text, options, f);
        self.return_workspace(ws);
        res
    }

    /// Zero-allocation analysis using a caller-owned reusable [`Workspace`].
    /// Achieves ~1.00x native C-ABI throughput with zero Rust heap allocations even on multi-MB documents.
    pub fn analyze_borrowed_with_workspace<F>(
        &self,
        ws: &mut Workspace,
        text: &str,
        options: AnalyzeOptions,
        mut f: F,
    ) -> Result<(), BmoError>
    where
        F: FnMut(TokenRef<'_>),
    {
        if !Arc::ptr_eq(&self.inner.backing.lib, &ws.lib) {
            return Err(BmoError::InvalidArgument(
                "Workspace was created from a different libbmo instance; use Analyzer::create_workspace".to_string(),
            ));
        }
        if text.is_empty() {
            return Ok(());
        }
        let lib = &self.inner.backing.lib;
        let mut raw_opt: BmoOptionsRaw = lib.default_options;
        raw_opt.decompound_mode = options.decompound as u8;
        raw_opt.typo_mode = options.typo.bits();

        let mut out_ptr: *const BmoTokenRaw = std::ptr::null();
        let mut out_count: usize = 0;

        // SAFETY: `active_raw` is immutable, `ws.raw` is exclusively borrowed,
        // and `text` outlives the callback loop below.
        let status = unsafe {
            (lib.analyze)(
                self.inner.active_raw,
                ws.raw,
                text.as_ptr() as *const c_char,
                text.len(),
                &raw_opt,
                &mut out_ptr,
                &mut out_count,
            )
        };
        if status != 0 {
            return Err(ffi::status_to_error(status));
        }
        if out_count == 0 || out_ptr.is_null() {
            return Ok(());
        }

        // SAFETY: `out_ptr` points to `out_count` valid `bmo_token_t` entries owned by `ws`.
        let raw_slice = unsafe { std::slice::from_raw_parts(out_ptr, out_count) };
        let pos_names = &lib.pos_names;
        for raw in raw_slice {
            let form_str = if raw.form_len == 0 || raw.form_ptr.is_null() {
                ""
            } else {
                let bytes = unsafe { std::slice::from_raw_parts(raw.form_ptr as *const u8, raw.form_len) };
                std::str::from_utf8(bytes).map_err(|_| BmoError::Native {
                    code: -10,
                    message: "invalid UTF-8 token returned by native library",
                })?
            };
            let pos = if (raw.pos as usize) < pos_names.len() {
                pos_names[raw.pos as usize]
            } else {
                "UNK"
            };
            f(TokenRef {
                form: form_str,
                pos,
                byte_start: raw.byte_start as usize,
                byte_end: raw.byte_end as usize,
                position_increment: raw.position_increment,
                position_length: raw.position_length,
                exact_offset: (raw.flags & FLAG_EXACT_OFFSET) != 0,
                typo_corrected: (raw.flags & FLAG_TYPO_CORRECTED) != 0,
            });
        }
        Ok(())
    }

    /// Analyzes a batch of texts sequentially while borrowing a single workspace from the pool once.
    pub fn analyze_batch<S: AsRef<str>>(
        &self,
        texts: &[S],
        options: AnalyzeOptions,
    ) -> Result<Vec<Vec<Token>>, BmoError> {
        let mut ws = self.borrow_workspace()?;
        let mut results = Vec::with_capacity(texts.len());
        let res = (|| -> Result<(), BmoError> {
            for t in texts {
                results.push(self.analyze_with_workspace(&mut ws, t.as_ref(), options)?);
            }
            Ok(())
        })();
        self.return_workspace(ws);
        res?;
        Ok(results)
    }

    /// Returns the current number of cached workspaces in the bounded pool.
    pub fn pooled_workspace_count(&self) -> usize {
        self.inner.ws_pool.lock().map(|p| p.len()).unwrap_or(0)
    }

    fn borrow_workspace(&self) -> Result<Workspace, BmoError> {
        if let Ok(mut pool) = self.inner.ws_pool.lock() {
            if let Some(ws) = pool.pop() {
                return Ok(ws);
            }
        }
        self.create_workspace()
    }

    fn return_workspace(&self, ws: Workspace) {
        if let Ok(mut pool) = self.inner.ws_pool.lock() {
            if pool.len() < self.inner.max_pool {
                pool.push(ws);
                return;
            }
        }
        drop(ws);
    }
}
