# bmo-ko (Python SDK)

Python `ctypes` bindings for the [BMO-ko](https://github.com/tiger3p/bmo-ko) native Korean morphological analyzer (`libbmo`, Apache-2.0). Zero third-party Python dependencies.

## Requirements

- Python `>= 3.10`
- Prebuilt `libbmo` shared library (`libbmo.dylib` / `libbmo.so` / `bmo.dll`) and model files (`bmo_lex.bin`, `bmo_model.bin`) from [BMO-ko Releases](https://github.com/tiger3p/bmo-ko/releases)

## Quick Start

```python
from bmo import Analyzer

with Analyzer(
    model_dir="./models",
    lib_path="./lib/libbmo.dylib",  # or set BMO_LIB_PATH
    user_dict="./sample_user_dict.tsv",
) as az:
    # Standard morphological analysis
    for tok in az.analyze("하늘을 나는 새가 보인다"):
        print(f"{tok.form}/{tok.pos} [{tok.byte_start}:{tok.byte_end}]")

    # Compound noun decompounding ("none" | "mixed" | "discard")
    for tok in az.analyze("국민건강보험공단", decompound="mixed"):
        print(tok.form, tok.pos, tok.position_increment, tok.position_length)

    # Opt-in runtime typo recovery ("none" | "basic" | "colloquial" | "full")
    for tok in az.analyze("어제 택배 보냇는데 아직도 안왓어용", typo="full"):
        print(tok.form, tok.pos, tok.typo_corrected)
```

`Analyzer` is immutable and thread-safe; a single instance can be shared across worker threads with per-thread reusable `Workspace` buffers.

## License

Apache License 2.0. See `LICENSE`, `NOTICE`, and `THIRD_PARTY.md` in the repository root.
