# 검색엔진 · RAG 통합 가이드 (`BMO-ko`)

BMO-ko는 복합명사 분해(`decompound="mixed"`), 검색 토큰 그래프 메타데이터(`position_increment`, `position_length`), 선택형 런타임 오타 복원(`typo="full"`)을 기본 API로 제공하므로 LangChain BM25/Hybrid RAG와 Apache Lucene 검색 파이프라인에 바로 연결할 수 있습니다.

---

## 1. LangChain `BM25Retriever` (Python)

실행 가능한 전체 예제: [`examples/langchain_bm25_example.py`](../examples/langchain_bm25_example.py)

### 설치

```bash
pip install bmo-ko langchain-community rank_bm25
```

### 핵심 패턴

```python
from bmo import Analyzer
from langchain_community.retrievers import BM25Retriever
from langchain_core.documents import Document

CONTENT_POS = frozenset({
    "NNG", "NNP", "NNB", "NP", "NR",
    "VV", "VA", "XR", "MAG", "MM",
    "SL", "SH", "SN",
})

az = Analyzer()  # 불변 객체 — 애플리케이션 전역에서 1개만 생성해 공유

def bmo_preprocess(text: str) -> list[str]:
    return [
        t.form.lower() if t.pos == "SL" else t.form
        for t in az.analyze(text, decompound="mixed", typo="full")
        if t.pos in CONTENT_POS
    ]

retriever = BM25Retriever.from_documents(
    docs,
    k=4,
    preprocess_func=bmo_preprocess,
)
results = retriever.invoke("어제 택배 보냇는데 배송 조회 안돼용")
```

### 실전 팁

- **색인/질의 속도 vs 오타 복원**: 정제된 문서를 대량 색인할 때는 `typo="none"`(기본값, 오버헤드 0%)을 쓰고, 사용자 검색 질의에만 `typo="full"`을 적용하거나(별도 `rank_bm25` 구성 시), 소·중규모 RAG에서는 `BM25Retriever` 단일 `preprocess_func`에 `typo="full"`을 넣어 구어·오타 문서와 질의를 함께 매칭할 수 있습니다.
- **인스턴스 재사용**: `Analyzer()`는 사전·모델을 `mmap`으로 로드하는 불변 객체이므로 요청마다 새로 열지 말고 싱글턴으로 공유하세요(스레드별 `Workspace` 자동 재사용).
- **하이브리드 검색**: `BM25Retriever`와 벡터 리트리버를 LangChain의 `EnsembleRetriever`(또는 RRF 결합)로 묶으면 고유명사·제품코드·복합명사 정확 일치와 의미 검색을 동시에 확보할 수 있습니다.

---

## 2. Apache Lucene `Analyzer` / `Tokenizer` 어댑터 (Java 11+ / Kotlin)

실행 가능한 전체 어댑터 및 테스트 예제: [`examples/LuceneBmoAnalyzer.java`](../examples/LuceneBmoAnalyzer.java)

### 의존성 (`io.github.tiger3p:bmo-ko:0.1.1`)

```kotlin
dependencies {
    implementation("io.github.tiger3p:bmo-ko:0.1.1")
    implementation("org.apache.lucene:lucene-core:9.12.0") // 프로젝트의 Lucene 9.x / 10.x 버전 사용
}
```

### 사용 예시

```java
try (BmoAnalyzer bmo = BmoAnalyzer.open();
     LuceneBmoAnalyzer indexAnalyzer = new LuceneBmoAnalyzer(
         bmo, DecompoundMode.MIXED, TypoMode.NONE, LuceneBmoAnalyzer.DEFAULT_STOP_TAGS);
     LuceneBmoAnalyzer queryAnalyzer = new LuceneBmoAnalyzer(
         bmo, DecompoundMode.MIXED, TypoMode.FULL, LuceneBmoAnalyzer.DEFAULT_STOP_TAGS)) {
    // IndexWriterConfig(indexAnalyzer), QueryParser("body", queryAnalyzer)
}
```

### 어댑터 설계 시 주의사항 (예제에 반영됨)

1. **UTF-8 바이트 → UTF-16 `char` 오프셋 변환**: BMO-ko는 UTF-8 바이트 오프셋(`byteStart`, `byteEnd`)을 반환하지만 Lucene `OffsetAttribute`는 Java UTF-16 `char` 인덱스를 요구합니다. [`LuceneBmoAnalyzer.java`](../examples/LuceneBmoAnalyzer.java)의 `buildUtf8ByteToCharMap`은 한글(3B → 1 char)과 이모지·서로게이트 페어(4B → 2 chars)까지 정확히 매핑해 `Highlighter` 오프셋 밀림을 방지합니다.
2. **복합명사 토큰 그래프 보존**: `PositionIncrementAttribute`와 `PositionLengthAttribute`를 그대로 전달하고, 조사·어미·기호 제거는 Lucene의 `FilteringTokenFilter`를 사용해 `DecompoundMode.MIXED` 상태에서도 `PhraseQuery`가 정상 동작합니다.
3. **인스턴스 소유권 및 멀티스레드(가상 스레드 포함)**: `BmoAnalyzer` 1개를 Spring 빈 등 싱글턴으로 공유해 `LuceneBmoAnalyzer`에 주입하세요. `BmoAnalyzer` 내부는 유한 오브젝트 풀(`ConcurrentLinkedQueue`)로 네이티브 워크스페이스를 관리하므로 Java 21+ Virtual Threads 환경에서도 안전합니다.
4. **리눅스 공용 서버 캐시 경로**: 기본 추출 경로는 OS 계정별로 격리되며(`java.io.tmpdir/bmo-ko-<version>-<user>`), `/tmp`가 `noexec`로 마운트된 컨테이너·서버에서는 `-Dbmo.cache.dir=/var/cache/bmo-ko` 또는 `BMO_CACHE_DIR` 환경변수로 변경할 수 있습니다.

---

## 3. Orama · MiniSearch · DB 풀텍스트 전처리 (Node.js / TypeScript)

실행 가능한 전체 예제:
- Orama BM25/하이브리드 토크나이저: [`examples/ts_orama_example.mjs`](../examples/ts_orama_example.mjs)
- MiniSearch BM25+ 토크나이저: [`examples/ts_minisearch_example.mjs`](../examples/ts_minisearch_example.mjs)

### PostgreSQL `tsvector` / SQLite FTS5 전처리 스니펫

별도 DB 플러그인을 설치할 수 없는 매니지드 환경(RDS, Supabase, Neon, 로컬 SQLite)에서는 BMO-ko로 형태소 토큰 문자열을 미리 만들어 `simple` 설정 인덱스에 넣는 패턴이 가장 안정적입니다.

```ts
import { BmoAnalyzer } from "bmo-ko";

const CONTENT_POS = new Set(["NNG", "NNP", "NNB", "NP", "NR", "VV", "VA", "XR", "SL", "SN"]);
const az = BmoAnalyzer.open(); // 서버 기동 시 1회 초기화, SIGTERM 시 az.close()

export function toSearchTokens(text: string, isQuery = false): string {
  return az
    .analyze(text, { decompound: "mixed", typo: isQuery ? "full" : "none" })
    .filter((t) => CONTENT_POS.has(t.pos))
    .map((t) => (t.pos === "SL" ? t.form.toLowerCase() : t.form))
    .join(" ");
}
// PostgreSQL: to_tsvector('simple', $searchTokens) / plainto_tsquery('simple', $queryTokens)
// SQLite FTS5: CREATE VIRTUAL TABLE docs_fts USING fts5(tokens, tokenize='unicode61');
```

---

## 4. Apache Tantivy `Tokenizer` 어댑터 (Rust)

실행 가능한 전체 어댑터 및 테스트 예제: [`examples/tantivy_bmo.rs`](../examples/tantivy_bmo.rs)

- **UTF-8 바이트 오프셋 0-cost 직결**: Lucene(UTF-16 `char` 오프셋)과 달리 Tantivy는 UTF-8 바이트 오프셋을 네이티브로 사용하므로, BMO-ko의 `byte_start` / `byte_end`, `position_increment`, `position_length`를 변환 테이블 없이 그대로 `tantivy::tokenizer::Token`에 연결할 수 있습니다.
- **멀티스레드·비동기 안전**: `bmo_ko::Analyzer`는 `Send + Sync + Clone`이므로 인덱싱 스레드와 검색 스레드 간에 `clone()`으로 가볍게 공유할 수 있습니다.

