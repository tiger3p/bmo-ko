# bmo-ko (Java / Kotlin SDK)

Fast native Korean morphological analyzer ([BMO-ko](https://github.com/tiger3p/bmo-ko)) for Java 11+ and Kotlin via JNI. Bundles standalone native libraries for macOS ARM64, Linux x86_64/ARM64, and Windows x86_64 with zero external runtime dependencies.

## Maven / Gradle

### Gradle (Kotlin DSL)
```kotlin
dependencies {
    implementation("io.github.tiger3p:bmo-ko:0.1.8")
}
```

### Maven
```xml
<dependency>
  <groupId>io.github.tiger3p</groupId>
  <artifactId>bmo-ko</artifactId>
  <version>0.1.8</version>
</dependency>
```

`bmo-ko` transitively pulls `io.github.tiger3p:bmo-ko-models:0.1.7` containing the lexicon (`bmo_lex.bin`) and model (`bmo_model.bin`).

## Quick Start

```java
import io.github.tiger3p.bmo.*;
import java.util.List;

public class Main {
    public static void main(String[] args) throws Exception {
        try (BmoAnalyzer az = BmoAnalyzer.open()) {
            // 1. Standard analysis
            List<BmoToken> tokens = az.analyze("하늘을 나는 새가 보인다");
            System.out.println(tokens);

            // 2. Compound noun decompounding (NONE | MIXED | DISCARD)
            List<BmoToken> mixed = az.analyze("국민건강보험공단", DecompoundMode.MIXED);
            System.out.println(mixed);

            // 3. Opt-in runtime typo recovery (NONE | BASIC | COLLOQUIAL | FULL)
            List<BmoToken> fixed = az.analyze("어제 택배 보냇는데 안왓어용", DecompoundMode.NONE, TypoMode.FULL);
            System.out.println(fixed);

            // 4. Single-JNI-trip batch & O(1)-memory streaming for large documents
            List<List<BmoToken>> batch = az.analyzeBatch(List.of("첫 번째 문장", "두 번째 문장"), DecompoundMode.NONE, TypoMode.NONE);
            az.analyzeStreaming("대용량 문서 텍스트...", DecompoundMode.NONE, TypoMode.NONE,
                (form, pos, start, end, posInc, posLen, exact, typo) -> { /* O(1) callback */ });
        }
    }
}
```

`BmoAnalyzer` is immutable and safe to share across platform threads and Java 21+ virtual threads. Native workspaces are reused via a bounded lock-free pool and freed deterministically on `close()`. Cache extraction uses process locks and SHA-256 verification under per-user `java.io.tmpdir`, and can be overridden with `-Dbmo.cache.dir` or `BMO_CACHE_DIR`.

## License & Corpus Attribution

- Code, JNI bindings, and binaries: Apache License 2.0 (`LICENSE`, `NOTICE`)
- Corpus attribution: `THIRD_PARTY.md` (National Institute of Korean Language Modu Corpus, project `비모 형태소 분석기`)
