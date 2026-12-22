#ifndef BMO_H
#define BMO_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define BMO_ABI_VERSION 1u

#define BMO_TOKEN_FLAG_EXACT_OFFSET    ((uint8_t)1u)
#define BMO_TOKEN_FLAG_TYPO_CORRECTED  ((uint8_t)2u)

typedef enum bmo_status_t {
    BMO_OK = 0,
    BMO_ERR_INVALID_ARG = -1,
    BMO_ERR_OUT_OF_MEMORY = -2,
    BMO_ERR_INVALID_MAGIC = -3,
    BMO_ERR_UNSUPPORTED_VERSION = -4,
    BMO_ERR_TRUNCATED_DATA = -5,
    BMO_ERR_UNALIGNED_BUFFER = -6,
    BMO_ERR_INVALID_FORMAT = -7,
    BMO_ERR_INVALID_USER_DICT = -8,
    BMO_ERR_INPUT_TOO_LARGE = -9,
    BMO_ERR_INTERNAL = -10
} bmo_status_t;

typedef enum bmo_decompound_mode_t {
    BMO_DECOMPOUND_NONE = 0,
    BMO_DECOMPOUND_MIXED = 1,
    BMO_DECOMPOUND_DISCARD = 2
} bmo_decompound_mode_t;

typedef enum bmo_typo_flag_t {
    BMO_TYPO_NONE              = 0,
    BMO_TYPO_BASIC             = 1 << 0,
    BMO_TYPO_COLLOQUIAL        = 1 << 1,
    BMO_TYPO_CONTINUAL         = 1 << 2,
    BMO_TYPO_LENGTHENING       = 1 << 3,
    BMO_TYPO_PRESET_COLLOQUIAL = (1 << 0) | (1 << 1),
    BMO_TYPO_PRESET_FULL       = (1 << 0) | (1 << 1) | (1 << 2) | (1 << 3)
} bmo_typo_flag_t;

/* Opaque handles:
 * - `bmo_analyzer_t`: immutable and thread-safe for concurrent `bmo_analyze` calls.
 * - `bmo_user_dict_t`: immutable and thread-safe; must outlive any analyzer referencing it.
 * - `bmo_workspace_t`: mutable reusable per-thread / per-request scratch state (NOT thread-safe).
 */
typedef struct bmo_analyzer_t bmo_analyzer_t;
typedef struct bmo_user_dict_t bmo_user_dict_t;
typedef struct bmo_workspace_t bmo_workspace_t;

typedef struct bmo_options_t {
    uint8_t  decompound_mode;         /* bmo_decompound_mode_t */
    uint8_t  max_depth;               /* default: 4 */
    uint8_t  typo_mode;               /* bmo_typo_flag_t bitmask (default: BMO_TYPO_NONE) */
    uint8_t  _reserved;
    uint32_t min_parent_len;          /* default: 4 (in codepoints) */
    float    max_score_drop;          /* default: 10.0f */
    float    min_avg_edge_score;      /* default: -4.5f */
    float    min_1char_nng_log_prior; /* default: -1.0f */
} bmo_options_t;

/* Single morpheme token returned by `bmo_analyze`.
 * - `form_ptr` is NOT NUL-terminated; its byte length is `form_len` (always valid UTF-8).
 * - `byte_start` / `byte_end` are UTF-8 byte offsets `[byte_start, byte_end)` into the input text.
 * - `position_increment` / `position_length` encode exact token-graph positions for search engines
 *   (Wimble, Lucene, Tantivy, etc.), including multi-level `BMO_DECOMPOUND_MIXED` compounds.
 * - `flags & BMO_TOKEN_FLAG_EXACT_OFFSET` is set iff `form == input[byte_start..byte_end]`.
 */
typedef struct bmo_token_t {
    const char *form_ptr;
    size_t      form_len;
    uint32_t    byte_start;
    uint32_t    byte_end;
    uint16_t    position_increment;
    uint16_t    position_length;
    uint8_t     pos;
    uint8_t     flags;
    uint8_t     _reserved[2];
} bmo_token_t;

/* Returns `BMO_ABI_VERSION` (`1`). */
uint32_t bmo_abi_version(void);

/* Returns the NUL-terminated static name of the active runtime SIMD backend
 * (e.g. `"arm64-sdot"`, `"x86_64-avx512vnni"`, `"x86_64-avx2"`, `"x86_64-sse42"`).
 */
const char *bmo_simd_backend(void);

/* Returns default `bmo_options_t` (`BMO_DECOMPOUND_NONE`). */
bmo_options_t bmo_options_default(void);

/* Returns the NUL-terminated static Sejong POS tag name for `pos_id` (0..45), or NULL if out of range.
 * If `out_len` is non-NULL, writes the tag byte length (excluding NUL).
 */
const char *bmo_pos_name(uint8_t pos_id, size_t *out_len);

/* Initializes an immutable analyzer over caller-owned zero-copy `bmo_lex.bin` and `bmo_model.bin` buffers.
 * Requirements:
 * - Both `lex_ptr` and `model_ptr` must be 64-byte aligned (e.g. `mmap` or `aligned_alloc(64, ...)`).
 * - Both buffers must remain valid and immutable until all analyzers derived from them are destroyed.
 */
bmo_status_t bmo_analyzer_open_bytes(
    const uint8_t   *lex_ptr,
    size_t           lex_len,
    const uint8_t   *model_ptr,
    size_t           model_len,
    bmo_analyzer_t **out_analyzer
);

/* Creates a shallow analyzer copy borrowing `dict` (pass `dict == NULL` to detach any user dictionary).
 * Ownership: caller retains ownership of `base`, the backing `lex`/`model` buffers, and `dict`;
 * all of them must outlive the returned analyzer. Destroy the returned handle via `bmo_analyzer_destroy`.
 */
bmo_status_t bmo_analyzer_with_user_dict(
    const bmo_analyzer_t  *base,
    const bmo_user_dict_t *dict,
    bmo_analyzer_t       **out_analyzer
);

/* Destroys an analyzer handle (`NULL` is a safe no-op). Does not free caller-owned model/lexicon/dict buffers. */
void bmo_analyzer_destroy(bmo_analyzer_t *analyzer);

/* Compiles a UTF-8 TSV runtime user dictionary into an immutable `bmo_user_dict_t`.
 * The input `tsv_ptr` buffer is only read during this call and may be freed immediately after return.
 */
bmo_status_t bmo_user_dict_open_tsv(
    const uint8_t    *tsv_ptr,
    size_t            tsv_len,
    bmo_user_dict_t **out_dict
);

/* Destroys a user dictionary (`NULL` is a safe no-op). Must only be called after all analyzers using it are destroyed. */
void bmo_user_dict_destroy(bmo_user_dict_t *dict);

/* Creates a reusable per-thread analysis workspace. */
bmo_status_t bmo_workspace_create(bmo_workspace_t **out_ws);

/* Destroys a workspace (`NULL` is a safe no-op). Invalidates any token slice previously returned from `ws`. */
void bmo_workspace_destroy(bmo_workspace_t *ws);

/* Analyzes UTF-8 `text_ptr[0..text_len)` using `analyzer` and `ws`.
 * - Pass `opt == NULL` for default options (`BMO_DECOMPOUND_NONE`).
 * - If `text_len == 0`, `text_ptr` may be NULL; sets `*out_tokens = NULL`, `*out_count = 0`, returns `BMO_OK`.
 * - Returned `*out_tokens` array and `form_ptr` slices borrow from `ws`, `analyzer`, and `text_ptr`;
 *   they remain valid until the next `bmo_analyze` call on `ws`, `bmo_workspace_destroy(ws)`, or freeing `text_ptr`.
 */
bmo_status_t bmo_analyze(
    const bmo_analyzer_t *analyzer,
    bmo_workspace_t      *ws,
    const char           *text_ptr,
    size_t                text_len,
    const bmo_options_t  *opt,
    const bmo_token_t   **out_tokens,
    size_t               *out_count
);

#ifdef __cplusplus
}
#endif

#endif /* BMO_H */
