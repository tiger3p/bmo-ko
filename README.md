<p align="center">
  <img alt="BMO-ko" src="./assets/bmo-ko-banner-dark.png#gh-dark-mode-only" width="560">
  <img alt="BMO-ko" src="./assets/bmo-ko-banner-light.png#gh-light-mode-only" width="560">
</p>

# BMO-ko

BMO-ko는 한국어 텍스트 분석과 검색 색인을 위해 설계된 네이티브 형태소 분석기입니다. 세종 44품사 태그 체계를 기반으로 형태소 분절, 용언 원형 복원, 품사 태깅, 복합명사 분해를 수행하며, 외부 런타임 의존성 없는 단일 C ABI 공유 라이브러리(`libbmo`)와 CLI(`bmo`), 언어별 바인딩을 제공합니다.

사전과 문맥 모델 학습에는 국립국어원 [모두의 말뭉치](https://kli.korean.go.kr/corpus)(활용 사업명: `비모 형태소 분석기`)와 자체 구축 말뭉치 및 허용적 라이선스의 공개 텍스트를 사용했습니다. 활용 말뭉치 목록과 출처는 [`THIRD_PARTY.md`](THIRD_PARTY.md)에 기재되어 있습니다.

## 동작 구조

사전·품사 전이 행렬만으로 경로를 찾는 전통적 격자 분석기의 처리 속도와, 문맥 언어모델 기반 분석기의 동형이의어·불규칙 해소 정확도를 함께 얻기 위해 **다단계 신경망 래티스(Multi-Stage Neural Lattice)** 파이프라인으로 동작합니다.

```text
UTF-8 Text
  ├── 문자 정규화 및 격자(Lattice) 구축
  │     (Double-Array Trie 사전 + 런타임 사용자 사전 + 음운·받침 축약 + 미등록어 후보)
  ▼
문자 단위 합성곱 인코딩 및 1차 격자 탐색
  │     (구간 경계·어간 특징 추출, 품사 전이 결합 Viterbi 탐색 및 저확률 간선 가지치기)
  ▼
양방향 문맥 디코딩 및 국소 모호 구간(Island) 재순위화
  │     (문장 내 어휘 호응 및 주변 형태소 문맥 점수 반영, 경합 후보 구간 정밀 재정렬)
  ▼
토큰 시퀀스 / 검색 토큰 그래프 출력
        (표층형·원형, 세종 44품사, UTF-8 바이트 오프셋, position_increment / position_length)
```

1. **통합 후보 격자 구축**: 압축 Double-Array Trie 사전과 런타임 사용자 사전(`UserDict`)을 스캔하면서, 한국어 7대 불규칙 활용, 체언 종성 `ㄴ/ㄹ` 축약(`는/JX`, `를/JKO`, 서술격 `이/VCP` 결합), 어절 말미 자모 합침(`영홬ㅋㅋ → 영화 + ㅋㅋ`), 미등록어(`NNG`/`NNP`) 후보를 단일 방향성 비순환 그래프(DAG) 위에 함께 올립니다.
2. **다단계 문맥 디코딩**: 경량 합성곱 기반 문자 인코더로 고유 구간(Unique Span)별 경계·어간 표현을 계산해 1차 최적 경로와 유망 후보군을 추린 뒤, 문장 전역의 양방향 어휘 호응과 주변 형태소 문맥 모델을 결합해 동형이의어(`사과`, `강도`, `나는` 등)와 동사·형용사(`VV`/`VA`) 경계를 판별합니다. 이후 점수 마진이 좁은 국소 모호 구간만 분리해 다중 통사·어휘 특징으로 최종 후보를 결정합니다.
3. **INT8 양자화 실행 및 스레드 분리**: 추론 경로의 행렬·내적 연산은 대칭 INT8 양자화 SIMD(ARM64 NEON, x86-64 AVX2/SSE2)로 실행됩니다. 읽기 전용 불변 모델 객체(`Analyzer`, `mmap` 제로카피 로드 지원)와 스레드별 작업 버퍼(`Workspace`)가 분리되어 있어, 멀티스레드 환경에서 락이나 반복적인 힙 할당 없이 공유 실행할 수 있습니다.

## 주요 기능

- **세종 44품사 형태소 분석**: 표준 문어뿐 아니라 띄어쓰기 오류·무공백 문장, 구어 축약형, 신조어·미등록어를 일관된 세종 품사 체계로 분석합니다.
- **선택형 런타임 오타 복원 (`--typo`)**: 기본 모드(`none`)에서는 추가 비용 `0%`로 동작하며, 댓글·채팅 등 비정형 텍스트에 대해 자모·받침·모음 오타(`basic`), 어말 구어 종성 `ㅇ`/`여→요`(`colloquial`), 연철(`continual`), 모음 장음 압축(`lengthening`)을 선택적으로 활성화할 수 있습니다.
- **검색엔진 토큰 그래프 지원**: 복합명사 분해 옵션(`none` / `mixed` / `discard`)과 함께 UTF-8 바이트 오프셋(`byte_start`, `byte_end`), 토큰 위치 증분·길이(`position_increment`, `position_length`)를 반환해 역색인 엔진(Lucene, Tantivy, 자체 검색엔진 등)의 구문 검색(Phrase Query) 그래프에 바로 연결할 수 있습니다.
- **런타임 사용자 사전**: 사전 재빌드 없이 UTF-8 TSV 파일로 도메인 고유명사, 기분석 강제 분할(`서울역광장 → 서울역/NNP + 광장/NNG`), 불규칙 용언 어간, 우선순위 가중치를 즉시 적용할 수 있으며 등록 체언의 받침 축약형까지 자동 인식합니다.

## 설치 및 사용법

[GitHub Releases](https://github.com/tiger3p/bmo-ko/releases)에서 플랫폼별 실행 바이너리(`bmo`, `libbmo`)와 모델 파일(`bmo_lex.bin`, `bmo_model.bin`)을 내려받습니다. 전체 옵션·구조체·에러 코드 명세는 [`docs/API.md`](docs/API.md)를 참고하세요.

### 1. CLI (`bmo`)

표준 입력 또는 파일을 줄 단위로 스트리밍 분석합니다.

```bash
# 1. 기본 분석 (형태소/품사)
printf '하늘을 나는 새가 보인다\n' | ./bmo --model-dir ./models
# 하늘/NNG 을/JKO 날/VV 는/ETM 새/NNG 가/JKS 보이/VV ㄴ다/EF

# 2. 복합명사 분해 (--decompound none | mixed | discard)
printf '국민건강보험공단\n' | ./bmo --model-dir ./models --decompound mixed
# 국민건강보험공단/NNP 국민/NNG 건강/NNG 보험/NNG 공단/NNG

# 3. 사용자 사전 적용 (--user-dict)
printf '판교테크노밸린 출근길이 붐빈다\n' | ./bmo --model-dir ./models --user-dict examples/sample_user_dict.tsv
# 판교테크노밸리/NNP 는/JX 출근길/NNG 이/JKS 붐비/VV ㄴ다/EF

# 4. 선택형 런타임 오타 복원 (--typo none | basic | colloquial | full)
printf '어제 택배 보냇는데 아직도 안왓어용 너어무 늦당\n' | ./bmo --model-dir ./models --typo full
# 어제/NNG 택배/NNG 보내/VV 었/EP 는데/EC 아직/MAG 도/JX 안/MAG 오/VV 았/EP 어요/EF 너무/MAG 늦/VA 다/EF
```

| 주요 옵션 | 기본값 | 설명 |
| :--- | :--- | :--- |
| `--model-dir <dir>` | `build/bmo_bins` | `bmo_lex.bin`, `bmo_model.bin` 디렉터리 경로 |
| `--user-dict <path>` | *(없음)* | UTF-8 TSV 사용자 사전 파일 경로 |
| `-i`, `--input <path>` | `stdin` | 입력 파일 경로 (위치 인자로도 지정 가능) |
| `-o`, `--output <path>` | `stdout` | 출력 파일 경로 |
| `--format <fmt>` | `pos` | 출력 형식: `pos`(형태소/품사), `morphs`(형태소만), `tsv`(오프셋 포함), `json`(줄당 JSON 배열) |
| `--decompound <mode>` | `none` | 복합명사 분해: `none`(유지), `mixed`(원본+하위명사), `discard`(하위명사만) |
| `--typo <mode>` | `none` | 선택형 오타 복원: `none`(비활성), `basic`, `colloquial`, `full` 또는 콤마 조합 |
| `--bench <N>` | `0` | 입력 전체를 `N`회 반복 측정해 평균 지연(`avg_us`)과 처리량(`tok_per_sec`) 출력 |

### 2. Python (`pip install bmo-ko`)

PyPI 패키지에 CPython 3.10+ Stable ABI(`abi3`) 네이티브 확장(GIL 완전 해제)과 `libbmo` 및 사전·모델(`bmo-ko-models`)이 포함되어 있어 바로 설치해 사용할 수 있습니다(서드파티 Python 의존성 0개, Python `>= 3.10`). `Analyzer` 인스턴스 하나는 불변이므로 여러 스레드에서 공유할 수 있으며, `analyze_batch(..., num_threads=...)`로 네이티브 멀티스레드 일괄 분석과 `analyze_streaming(...)`으로 대용량 O(1) 메모리 스트리밍 분석을 지원합니다.

```bash
pip install bmo-ko
```

```python
from bmo import Analyzer

with Analyzer() as az:
    for tok in az.analyze("하늘을 나는 새가 보인다"):
        print(f"{tok.form}/{tok.pos} [{tok.byte_start}:{tok.byte_end}]")

    # 복합명사 분해 (decompound="none" | "mixed" | "discard")
    for tok in az.analyze("국민건강보험공단", decompound="mixed"):
        print(tok.form, tok.pos, tok.position_increment, tok.position_length)

    # 선택형 오타 복원 (typo="none" | "basic" | "colloquial" | "full")
    for tok in az.analyze("너어무 좋당 안됀다", typo="full"):
        print(tok.form, tok.pos, tok.typo_corrected)
```

사용자 사전이나 별도 모델 경로를 지정하려면 `Analyzer(model_dir="./models", user_dict="examples/sample_user_dict.tsv")`처럼 전달합니다.

- 주요 메서드: `analyze(text, decompound="none", typo="none")`, `analyze_batch(texts, decompound="none", typo="none", num_threads=1)`, `analyze_streaming(text, callback, decompound="none", typo="none")`, `UserDict(tsv, from_text=False)`
- `Token` 필드: `form`, `pos`, `byte_start`, `byte_end`, `position_increment`, `position_length`, `exact_offset`, `typo_corrected` ([상세 명세](docs/API.md#3-python-sdk-pip-install-bmo-ko--bindingspythonbmo))

### 3. Java / Kotlin (Maven Central, Java 11+)

Maven Central(`io.github.tiger3p:bmo-ko:0.1.3`)에 4개 플랫폼 JNI 네이티브 라이브러리(`macos-arm64`, `linux-x86_64`, `linux-arm64`, `windows-x86_64`)와 사전·모델(`io.github.tiger3p:bmo-ko-models:0.1.2`)이 포함되어 있어 의존성 1줄로 바로 사용할 수 있습니다. `BmoAnalyzer` 인스턴스 하나는 불변이므로 플랫폼 스레드와 Java 21+ 가상 스레드(Virtual Thread) 환경에서 안전하게 공유할 수 있으며, 내부적으로 유한 오브젝트 풀로 네이티브 워크스페이스를 재사용합니다.

```kotlin
// Gradle (Kotlin DSL)
dependencies {
    implementation("io.github.tiger3p:bmo-ko:0.1.3")
}
```

```xml
<!-- Maven -->
<dependency>
  <groupId>io.github.tiger3p</groupId>
  <artifactId>bmo-ko</artifactId>
  <version>0.1.3</version>
</dependency>
```

```java
import io.github.tiger3p.bmo.*;

try (BmoAnalyzer az = BmoAnalyzer.open()) {
    for (BmoToken tok : az.analyze("하늘을 나는 새가 보인다")) {
        System.out.printf("%s/%s [%d:%d]%n", tok.form(), tok.pos(), tok.byteStart(), tok.byteEnd());
    }

    // 복합명사 분해 (NONE | MIXED | DISCARD)
    az.analyze("국민건강보험공단", DecompoundMode.MIXED);

    // 선택형 오타 복원 (NONE | BASIC | COLLOQUIAL | FULL)
    az.analyze("너어무 좋당 안됀다", DecompoundMode.NONE, TypoMode.FULL);
}
```

- 주요 클래스·메서드: `BmoAnalyzer` (`analyze`, `analyzeUtf8`, `analyzeBatch`, `analyzeStreaming`), `BmoToken`, `BmoUserDict`, `DecompoundMode`, `TypoMode`, `BmoException` ([상세 명세](docs/API.md#4-java--kotlin-sdk-maven-central--bindingsjava))

### 4. Node.js / TypeScript (`npm install bmo-ko`)

Node.js 18+, Bun, Deno에서 `node-gyp` 컴파일 없이 순수 N-API(v8) 네이티브 애드온과 `mmap` 제로카피로 동작하며, ESM·CJS 듀얼 모듈과 TypeScript 타입 정의를 제공합니다.

```bash
npm install bmo-ko
```

```ts
import { BmoAnalyzer } from "bmo-ko";

using az = BmoAnalyzer.open(); // 또는 종료 시 az.close()
az.analyze("하늘을 나는 새가 보인다");
az.analyze("국민건강보험공단", { decompound: "mixed" });
az.analyze("너어무 좋당 안됀다", { typo: "full" });
```

- 주요 메서드: `analyze`, `analyzeBatch` (단일 N-API 왕복), `analyzeAsync` (libuv 워커풀 논블로킹), `analyzeStreaming` (O(1) 메모리 스트리밍) · 상세 명세: [`docs/API.md`](docs/API.md#5-nodejs--typescript-sdk-bindingsnode) · 검색 예제: Orama([`examples/ts_orama_example.mjs`](examples/ts_orama_example.mjs)), MiniSearch([`examples/ts_minisearch_example.mjs`](examples/ts_minisearch_example.mjs))

### 5. Rust (`cargo add bmo-ko`)

`libbmo` C ABI를 안전하게 감싼 제로카피 `mmap` 바인딩입니다. `Analyzer`는 `Send + Sync + Clone`이며 내부 유한 워크스페이스 풀로 비동기(Tokio)·멀티스레드 환경에서 안전하게 공유할 수 있습니다.

```bash
cargo add bmo-ko
```

```rust
use bmo_ko::{AnalyzeOptions, Analyzer, DecompoundMode, TypoMode};

let az = Analyzer::open("./models")?;
let toks = az.analyze("하늘을 나는 새가 보인다")?;
let fixed = az.analyze_with_options(
    "너어무 좋당 안됀다",
    AnalyzeOptions::new(DecompoundMode::None, TypoMode::FULL),
)?;
```

- 주요 메서드: `analyze`, `analyze_borrowed` (제로-할당 `TokenRef`), `analyze_into`, `analyze_batch` · 상세 명세: [`docs/API.md`](docs/API.md#6-rust-sdk-bindingsrust) · Tantivy 어댑터 예제: [`examples/tantivy_bmo.rs`](examples/tantivy_bmo.rs)
- 전체 검색·RAG 통합 가이드: LangChain BM25 · Apache Lucene · Orama · MiniSearch · Tantivy ([`docs/INTEGRATIONS.md`](docs/INTEGRATIONS.md))

### 6. C ABI (`include/bmo.h`) 및 Zig (`bindings/zig/bmo_c.zig`)

64바이트 정렬된(`mmap` 또는 `aligned_alloc(64, ...)`) 사전·모델 버퍼를 제로카피로 넘겨 초기화합니다. `bmo_analyzer_t`와 `bmo_user_dict_t`는 멀티스레드 공유가 가능하며, `bmo_workspace_t`는 스레드별로 분리해 재사용합니다. 전체 실행 예제는 [`examples/c_example.c`](examples/c_example.c), Zig 래퍼는 [`bindings/zig/bmo_c.zig`](bindings/zig/bmo_c.zig), 상태 코드와 `bmo_options_t` 전체 필드는 [`docs/API.md`](docs/API.md#7-c-abi-includebmoh-bmo_abi_version--1)에 정리되어 있습니다.

```c
#include "bmo.h"

bmo_analyzer_t *az = NULL;
bmo_workspace_t *ws = NULL;
bmo_analyzer_open_bytes(lex_ptr, lex_len, model_ptr, model_len, &az);
bmo_workspace_create(&ws);

bmo_options_t opt = bmo_options_default();
opt.decompound_mode = BMO_DECOMPOUND_MIXED; /* NONE=0, MIXED=1, DISCARD=2 */

const bmo_token_t *toks = NULL;
size_t count = 0;
bmo_analyze(az, ws, text, text_len, &opt, &toks, &count);
/* toks[i]: form_ptr, form_len, byte_start, byte_end, position_increment, position_length, pos, flags */

bmo_workspace_destroy(ws);
bmo_analyzer_destroy(az);
```

## 사용자 사전 규격 (`--user-dict`)

UTF-8 TSV 형식(`표층형<TAB>품사[<TAB>가중치[<TAB>불규칙클래스]]`)을 사용합니다. 빈 줄과 `#` 주석 줄은 무시하며, 생략된 가중치는 `0.0`, 불규칙 클래스는 `REG`(규칙 활용)로 처리됩니다([`examples/sample_user_dict.tsv`](examples/sample_user_dict.tsv)).

```tsv
# 1. 단일 체언·고유명사 (받침 ㄴ/ㄹ 조사 축약 자동 연동: '판교테크노밸린' -> '판교테크노밸리/NNP + 는/JX')
판교테크노밸리	NNP	2.0

# 2. 기분석 강제 분할 (2번째 컬럼에 공백으로 '형태소/품사' 나열, 최대 16개)
서울역광장	서울역/NNP 광장/NNG	2.5

# 3. 용언 어간 및 불규칙 활용 (B_IRR, D_IRR, S_IRR, H_IRR, RU_IRR, REO_IRR, L_DROP)
고프	VA	1.5
눕	VV	1.5	B_IRR
```

| 불규칙 코드 | 유형 | 불규칙 코드 | 유형 |
| :--- | :--- | :--- | :--- |
| `B_IRR` | ㅂ 불규칙 (`눕 → 누워`) | `RU_IRR` | 르 불규칙 (`부르 → 불러`) |
| `D_IRR` | ㄷ 불규칙 (`듣 → 들어`) | `REO_IRR` | 러 불규칙 (`이르 → 이르러`) |
| `S_IRR` | ㅅ 불규칙 (`짓 → 지어`) | `L_DROP` | ㄹ 탈락 (`살 → 사는`) |
| `H_IRR` | ㅎ 불규칙 (`파랗 → 파래`) | `REG` *(생략)* | 규칙 활용 |

## 평가셋 및 벤치마크

본 저장소의 [`benchmarks/`](benchmarks/) 디렉터리에는 학습 데이터와 100% 분리(`0 / 4,710` 중복 검증)된 자체 제작 공개 평가셋 5종(`3,700`문장, Apache-2.0)과 독립 채점 스크립트([`benchmarks/evaluate.py`](benchmarks/evaluate.py))가 수록되어 있어 직접 결과를 재현하거나 타 분석기 출력을 동일 기준으로 채점할 수 있습니다.

14종 한국어 형태소 분석기 전체 지표, 카테고리별 세부 분석, 채점 정규화 규칙 및 열세 항목은 [`docs/BENCHMARKS.md`](docs/BENCHMARKS.md)에 정리되어 있습니다.

### 외부 공개 평가셋 (`EXT500` 문어 500문장 · `Kiwi-510` 모호성 510문장)

| 분석기 | EXT500 SP Form | SP Content | NS Form | NS Content | Kiwi-510 전체 | EXT500 지연 | Peak RSS |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **BMO-ko** | **`96.14%`** | **`94.18%`** | `94.91%` | **`91.80%`** | **`93.33%`** (`476/510`) | `55.44 µs` | `49.2 MiB` |
| Kiwi-cong-global *(v0.26.0, C++ native)* | `96.06%` | `93.65%` | **`94.92%`** | `91.73%` | `90.59%` (`462/510`) | `825.3 µs` | `549.9 MiB` |
| Kiwi-cong *(v0.26.0, C++ native)* | `95.81%` | `93.27%` | `94.48%` | `91.01%` | `87.06%` (`444/510`) | `301.6 µs` | `529.7 MiB` |
| madi-precise *(Rust native)* | `95.21%` | `92.63%` | `90.41%` | `85.38%` | `81.18%` (`414/510`) | `10,698.0 µs` | `441.8 MiB` |
| madi-default *(Rust native)* | `95.26%` | `92.61%` | `91.46%` | `86.70%` | `75.88%` (`387/510`) | `272.0 µs` | `390.2 MiB` |
| MeCab-ko *(C++ native)* | `94.75%` | `91.78%` | `93.50%` | `89.65%` | `57.25%` (`292/510`) | `20.95 µs` | `60.1 MiB` |
| Lucene-Nori *(Java 21 JIT)* | `94.31%` | `90.81%` | `92.70%` | `88.25%` | `56.27%` (`287/510`) | `25.20 µs` | `126.5 MiB` |

### 수록 공개 평가셋 (`benchmarks/data/`)

| 평가셋 | 지표 | **BMO-ko** | Kiwi `cong-global` *(v0.26.0)* | madi `precise` | MeCab-ko |
| :--- | :--- | :---: | :---: | :---: | :---: |
| `ko_hard_3000` (3,000문장·1,225쌍) | SP S44 / PairS44 / NS S44 / NS Pair | **`91.70%`** / **`84.57%`** / **`87.40%`** / **`76.98%`** | `87.03%` / `78.94%` / `82.70%` / `75.43%` | `78.67%` / `62.37%` / `63.30%` / `37.88%` | `60.67%` / `32.16%` / `56.07%` / `28.16%` |
| `gauntlet_300` (300문장) | Form / Content / S44 / 트랩 | **`97.70%`** / **`97.08%`** / **`96.87%`** / **`86.0%`** | `97.27%` / `96.57%` / `96.34%` / `82.7%` | `96.17%` / `95.09%` / `94.73%` / `79.3%` | `94.66%` / `92.27%` / `91.77%` / `66.0%` |
| `wild_hell_200` (200문단·553트랩) | Content F1 / 트랩 | **`86.19%`** / **`66.0%`** *(오타 복원 `full`: **`87.43%`** / **`75.8%`**)* | `82.96%` / `59.0%` *(typos: `82.85%` / `60.4%`)* | `79.36%` / `44.7%` | `74.47%` / `34.9%` |
| `coda_generalization` (120문장) | 오분절 / 원형보존 / 경계 / 사전체언 | `0/85` / `100.0%` / **`100.0%`** / `90.0%` | `0/85` / `100.0%` / `73.3%` / **`100.0%`** | `0/85` / `100.0%` / `100.0%` / `90.0%` | `0/85` / `95.7%` / `100.0%` / `20.0%` |

*측정 기준: 단일 코어 네이티브 실행(Apple M1 8GB, `/usr/bin/time -l`), 모음조화·자모·받침 축약 중립 정규화 동일 적용([`docs/BENCHMARKS.md`](docs/BENCHMARKS.md)).*

## 저장소 구조 및 라이선스

```text
.
├── include/bmo.h             # C ABI 헤더
├── bindings/
│   ├── python/               # Python CPython 3.10+ abi3 네이티브 확장 & ctypes 바인딩 (PyPI: bmo-ko)
│   ├── java/                 # Java 11+ / Kotlin JNI 바인딩 (Maven Central)
│   ├── node/                 # Node.js 18+ / TypeScript N-API 바인딩 (ESM/CJS)
│   ├── rust/                 # Rust C ABI 바인딩 (mmap + bounded workspace pool)
│   └── zig/                  # Zig C ABI 래퍼
├── examples/                 # C · Python · LangChain · Lucene · Orama · MiniSearch · Tantivy 예제
├── benchmarks/               # 공개 평가셋 5종(3,700문장) 및 채점기
├── docs/
│   ├── API.md                # CLI · Python · Java · Node · Rust · C ABI · Zig 상세 레퍼런스
│   ├── BENCHMARKS.md         # 14종 분석기 상세 벤치마크 보고서
│   └── INTEGRATIONS.md       # LangChain · Lucene · Orama · MiniSearch · Tantivy 통합 가이드
├── LICENSE                   # Apache License 2.0
├── NOTICE                    # 저작권 및 말뭉치 활용 고지
└── THIRD_PARTY.md            # 학습 말뭉치(모두의 말뭉치 등) 및 데이터 출처 고지
```

본 저장소의 SDK·언어 바인딩·헤더·예제·공개 평가셋은 **[Apache License 2.0](LICENSE)** 오픈소스로 공개됩니다. Releases 및 패키지 레지스트리(PyPI, Maven Central, npm)로 배포되는 사전 빌드 추론 바이너리와 사전·모델 역시 **[Apache License 2.0](LICENSE)** 및 [`NOTICE`](NOTICE)·[`THIRD_PARTY.md`](THIRD_PARTY.md) 조건에 따라 상업적 이용과 재배포가 허용됩니다(코어 엔진 소스는 비공개로 유지됩니다).
