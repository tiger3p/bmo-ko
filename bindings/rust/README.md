# bmo-ko (Rust SDK)

Safe, zero-copy `mmap` Rust bindings for the [BMO-ko](https://github.com/tiger3p/bmo-ko) native Korean morphological analyzer.

## Setup

1. Add `bmo-ko` to `Cargo.toml`:
   ```toml
   [dependencies]
   bmo-ko = "0.1"
   ```
2. Download the platform `libbmo` shared library (`libbmo.dylib` / `libbmo.so` / `bmo.dll`) and model files (`bmo_lex.bin`, `bmo_model.bin`) from [GitHub Releases](https://github.com/tiger3p/bmo-ko/releases), then set `BMO_LIB_PATH` (or place `libbmo` in your library search path / user cache directory).

## Quick Start

```rust
use bmo_ko::{AnalyzeOptions, Analyzer, DecompoundMode, TypoMode};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let az = Analyzer::open("./models")?;

    // 1. Standard analysis
    for tok in az.analyze("하늘을 나는 새가 보인다")? {
        println!("{}/{} [{}..{}]", tok.form, tok.pos, tok.byte_start, tok.byte_end);
    }

    // 2. Compound noun decompounding (None | Mixed | Discard)
    let mixed = az.analyze_with_options(
        "국민건강보험공단",
        AnalyzeOptions::new(DecompoundMode::Mixed, TypoMode::NONE),
    )?;
    println!("mixed tokens: {}", mixed.len());

    // 3. Opt-in runtime typo recovery
    let fixed = az.analyze_with_options(
        "어제 택배 보냇는데 안왓어용",
        AnalyzeOptions::new(DecompoundMode::None, TypoMode::FULL),
    )?;
    println!("fixed tokens: {}", fixed.len());
    Ok(())
}
```

## Concurrency & Ownership

- `Analyzer` is `Send + Sync + Clone` and shares zero-copy `mmap` backing buffers safely across threads and async runtimes (Tokio).
- Built-in workspace pooling caps off-heap workspace memory to `max(8, 4 * cpus)` and deterministically releases all workspaces on drop.
- For zero-allocation hot paths, use `az.analyze_borrowed(text, opt, |tok_ref| ...)` or `az.analyze_borrowed_with_workspace(&mut ws, ...)` (`TokenRef<'_>` borrows `&str` directly from the native workspace without per-token `String` allocation).
- For buffer reuse and batch processing, use `az.analyze_into(&mut ws, text, opt, &mut out)` and `az.analyze_batch(&texts, opt)`.
- See `examples/tantivy_bmo.rs` in the [BMO-ko repository](https://github.com/tiger3p/bmo-ko) for a zero-conversion UTF-8 byte-offset Tantivy `Tokenizer` adapter.

## License & Corpus Attribution

- Code and binaries: Apache License 2.0 (`LICENSE`, `NOTICE`)
- Corpus attribution: `THIRD_PARTY.md` (National Institute of Korean Language Modu Corpus, project `비모 형태소 분석기`)
