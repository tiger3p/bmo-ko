<p align="center">
  <img alt="BMO-ko" src="./assets/bmo-ko-banner-dark.png#gh-dark-mode-only" width="520">
  <img alt="BMO-ko" src="./assets/bmo-ko-banner-light.png#gh-light-mode-only" width="520">
</p>

<p align="center">
  <a href="https://github.com/tiger3p/bmo-ko/releases"><img alt="GitHub Release" src="https://img.shields.io/github/v/release/tiger3p/bmo-ko"></a>
  <a href="https://pypi.org/project/bmo-ko/"><img alt="PyPI" src="https://img.shields.io/pypi/v/bmo-ko"></a>
  <a href="https://www.npmjs.com/package/bmo-ko"><img alt="npm" src="https://img.shields.io/npm/v/bmo-ko"></a>
  <a href="https://central.sonatype.com/artifact/io.github.tiger3p/bmo-ko"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/io.github.tiger3p/bmo-ko"></a>
  <a href="https://crates.io/crates/bmo-ko"><img alt="crates.io" src="https://img.shields.io/crates/v/bmo-ko"></a>
  <a href="LICENSE"><img alt="License" src="https://img.shields.io/badge/license-Apache--2.0-blue"></a>
</p>

# BMO-ko

세종 44품사 태그 체계 기반의 한국어 형태소 분석기입니다.

사전 기반 분석기의 빠른 속도와 적은 메모리(~52 MiB)를 유지하면서, 동형이의어나 띄어쓰기 오류·불규칙 활용 같은 문맥 모호성을 잘 풀어내는 것을 목표로 만들었습니다. 외부 런타임 의존성 없는 단일 네이티브 라이브러리(`libbmo`)로 빌드되어 Python, Node.js, Java/Kotlin, Rust, C/Zig, CLI에서 바로 쓸 수 있습니다.

## 빠른 시작

```bash
pip install bmo-ko
```

```python
from bmo import Analyzer

with Analyzer() as az:
    for tok in az.analyze("하늘을 나는 새가 보인다"):
        print(f"{tok.form}/{tok.pos}", end=" ")
# 하늘/NNG 을/JKO 날/VV 는/ETM 새/NNG 가/JKS 보이/VV ㄴ다/EF
```

모델과 네이티브 바이너리가 패키지에 함께 들어 있어 별도 다운로드나 컴파일 없이 바로 실행됩니다.

## 벤치마크

Apple M1 단일 코어 네이티브 환경에서 14종 한국어 형태소 분석기를 같은 채점 기준으로 측정한 결과입니다. 평가셋 4,710문장은 학습 코퍼스와 중복이 없습니다.

<p align="center">
  <img alt="속도 · 모호성 해소 · 메모리 비교" src="./assets/bench-overview-dark.svg#gh-dark-mode-only" width="840">
  <img alt="속도 · 모호성 해소 · 메모리 비교" src="./assets/bench-overview-light.svg#gh-light-mode-only" width="840">
</p>

<p align="center">
  <img alt="4대 벤치마크 정확도 비교" src="./assets/bench-accuracy-dark.svg#gh-dark-mode-only" width="840">
  <img alt="4대 벤치마크 정확도 비교" src="./assets/bench-accuracy-light.svg#gh-light-mode-only" width="840">
</p>

- MeCab-ko·Lucene-Nori 같은 사전 기반 분석기보다 문장당 약 1.6~2.7배 느리지만(`51.9 µs` vs `19~33 µs`), 문맥 모호성(`Kiwi-510`: `92.94%` vs `56~57%`)과 대조쌍 난제에서 큰 차이가 납니다.
- 문맥 언어모델 기반 분석기(`Kiwi-cong-global`, `madi-precise`)와 비교하면 표준 문어(`EXT500`)는 동급, 문맥 모호성·난제 대조쌍에서는 우위이면서 속도는 16~200배 빠르고 최대 메모리는 약 1/10 수준(`51.6 MiB` vs `442~551 MiB`)입니다.
- 15종 분석기 전체 수치, 중립 채점 기준, 뒤처지는 항목은 [`docs/BENCHMARKS.md`](docs/BENCHMARKS.md)에 정리해 두었습니다.
- 자체 제작 공개 평가셋 5종(`3,700`문장)과 채점 스크립트는 [`benchmarks/`](benchmarks/)에 포함되어 있어 직접 재현할 수 있습니다.

## 언어별 설치 및 바인딩

| 환경 | 설치 | 문서 및 예제 |
| :--- | :--- | :--- |
| **Python** *(3.10+)* | `pip install bmo-ko` | [Python README](bindings/python/README.md) · [LangChain BM25](examples/langchain_bm25_example.py) |
| **Node.js / TS** *(18+, Bun, Deno)* | `npm install bmo-ko` | [Node README](bindings/node/README.md) · [Orama](examples/ts_orama_example.mjs) · [MiniSearch](examples/ts_minisearch_example.mjs) |
| **Java / Kotlin** *(11+)* | `io.github.tiger3p:bmo-ko:0.1.8` | [Java README](bindings/java/README.md) · [Lucene 어댑터](examples/LuceneBmoAnalyzer.java) |
| **Rust** | `cargo add bmo-ko` | [Rust README](bindings/rust/README.md) · [Tantivy 어댑터](examples/tantivy_bmo.rs) |
| **Zig** *(0.15+)* | `zig fetch --save git+https://github.com/tiger3p/bmo-ko` | [Zig README](bindings/zig/README.md) · [Zig 래퍼](bindings/zig/bmo_c.zig) |
| **CLI / C** | [GitHub Releases](https://github.com/tiger3p/bmo-ko/releases) | [`include/bmo.h`](include/bmo.h) · [C 예제](examples/c_example.c) |

검색엔진·RAG 통합 가이드는 [`docs/INTEGRATIONS.md`](docs/INTEGRATIONS.md), 언어별 전체 API와 CLI 옵션은 [`docs/API.md`](docs/API.md)를 참고하세요.

## 주요 기능

- **복합명사 분해 (`decompound`)**: `none`(유지), `mixed`(원본 + 하위명사), `discard`(하위명사만) 모드를 지원합니다. 모든 토큰에 UTF-8 바이트 오프셋과 `position_increment`, `position_length`를 함께 반환하므로 검색엔진 구문 검색 그래프에 그대로 연결할 수 있습니다.
- **선택형 오타 복원 (`typo`)**: 기본값은 `none`(추가 비용 0)이며, 댓글·채팅 같은 비정형 구어 텍스트를 다룰 때 `basic`, `colloquial`, `full` 모드를 선택해 켤 수 있습니다.
- **런타임 사용자 사전 (`user_dict`)**: 사전을 다시 빌드하지 않고 UTF-8 TSV 파일로 고유명사, 기분석 강제 분할(`서울역광장 → 서울역/NNP 광장/NNG`), 불규칙 용언 어간을 추가할 수 있습니다. 등록한 체언의 받침 축약(`판교테크노밸린 → 판교테크노밸리/NNP + 는/JX`)도 자동 처리됩니다.

```python
with Analyzer(user_dict="examples/sample_user_dict.tsv") as az:
    # 복합명사 분해 (검색 색인용)
    az.analyze("국민건강보험공단", decompound="mixed")
    # -> 국민건강보험공단/NNP 국민/NNG 건강/NNG 보험/NNG 공단/NNG

    # 구어·오타 텍스트 복원
    az.analyze("어제 택배 보냇는데 아직도 안왓어용", typo="full")
    # -> 어제/NNG 택배/NNG 보내/VV 었/EP 는데/EC 아직/MAG 도/JX 안/MAG 오/VV 았/EP 어요/EF

    # 대량 문서 멀티스레드 일괄 분석 / 대용량 O(1) 메모리 스트리밍
    az.analyze_batch(docs, num_threads=4)
    az.analyze_streaming(huge_text, on_token)
```

사용자 사전 TSV 형식과 CLI(`bmo`) 실행 옵션은 [`examples/sample_user_dict.tsv`](examples/sample_user_dict.tsv)와 [`docs/API.md`](docs/API.md)에서 확인할 수 있습니다.

## 알아둘 점

- `typo="full"`은 구어·채팅 텍스트용 옵트인 모드입니다. 뉴스나 기술 문서 같은 표준 문어체에서는 기본값(`none`)을 쓰는 편이 안전합니다.
- `Analyzer` 인스턴스는 불변이며 스레드 안전합니다. 서버 환경에서는 요청마다 새로 열지 말고 프로세스당 하나만 열어 공유해 주세요.
- 오분석 사례나 개선 의견이 있다면 문장과 기대 결과를 적어 [Issues](https://github.com/tiger3p/bmo-ko/issues)에 올려주시면 참고해 반영하겠습니다.

## 라이선스 및 데이터 출처

- 이 저장소의 SDK, 언어 바인딩, 헤더, 예제, 공개 평가셋은 **[Apache License 2.0](LICENSE)** 오픈소스입니다.
- GitHub Releases와 패키지 레지스트리(PyPI, npm, Maven Central)로 배포되는 프리빌트 추론 바이너리와 모델 역시 **[Apache License 2.0](LICENSE)** 및 [`NOTICE`](NOTICE) 조건에 따라 상업적 이용과 재배포가 가능합니다(코어 엔진 소스는 비공개입니다).
- 사전과 모델 학습에는 국립국어원 [모두의 말뭉치](https://kli.korean.go.kr/corpus)(활용 사업명: `비모 형태소 분석기`)와 허용적 라이선스의 공개 텍스트를 사용했으며, 원문 데이터는 배포물에 포함하지 않습니다. 상세 출처와 고지는 [`THIRD_PARTY.md`](THIRD_PARTY.md)를 확인하세요.
