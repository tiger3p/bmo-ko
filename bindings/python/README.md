# bmo-ko (Python SDK)

Fast native Korean morphological analyzer ([BMO-ko](https://github.com/tiger3p/bmo-ko)) with prebuilt `libbmo` binaries and bundled lexicon/model (`bmo-ko-models`). Zero third-party Python dependencies.

## Installation

```bash
pip install bmo-ko
```

Prebuilt wheels are provided for:
- macOS Apple Silicon (`arm64`)
- Linux `x86_64` (`manylinux_2_17_x86_64`) and `aarch64` (`manylinux_2_17_aarch64`)
- Windows `x86_64` (`win_amd64`)

## Quick Start

```python
from bmo import Analyzer

with Analyzer() as az:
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

Custom user dictionaries and explicit model/library paths are also supported:

```python
with Analyzer(model_dir="./models", lib_path="./lib/libbmo.dylib", user_dict="./user_dict.tsv") as az:
    tokens = az.analyze("판교테크노밸린 출근길이 붐빈다")
```

`Analyzer` is immutable and thread-safe; a single instance can be shared across worker threads with per-thread reusable `Workspace` buffers.

## License & Corpus Attribution

- Code, SDK, and binaries: Apache License 2.0 (`LICENSE`, `NOTICE`)
- Corpus attribution: `THIRD_PARTY.md` (includes the National Institute of Korean Language Modu Corpus, project `비모 형태소 분석기`)
