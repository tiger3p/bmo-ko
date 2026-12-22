# bmo-ko (Node.js / TypeScript SDK)

Fast native Korean morphological analyzer ([BMO-ko](https://github.com/tiger3p/bmo-ko)) for Node.js 18+, Bun, and Deno via N-API (v8). Ships prebuilt zero-dependency native addons via `optionalDependencies` (`darwin-arm64`, `linux-x64`, `linux-arm64`, `win32-x64`) with zero-copy `mmap` model loading and dual ESM/CJS TypeScript types.

## Install

```bash
npm install bmo-ko
```

`bmo-ko` automatically installs the matching platform native addon and `bmo-ko-models` (`bmo_lex.bin`, `bmo_model.bin`).

## Quick Start

```ts
import { BmoAnalyzer } from "bmo-ko";

using az = BmoAnalyzer.open(); // or call az.close() manually

// 1. Standard morphological analysis
console.log(az.analyze("하늘을 나는 새가 보인다"));

// 2. Compound noun decompounding ("none" | "mixed" | "discard")
console.log(az.analyze("국민건강보험공단", { decompound: "mixed" }));

// 3. Opt-in runtime typo recovery ("none" | "basic" | "colloquial" | "full")
console.log(az.analyze("어제 택배 보냇는데 안왓어용", { typo: "full" }));

// 4. Single-trip batch, non-blocking async (libuv worker pool), and O(1) streaming
const batch = az.analyzeBatch(["첫 번째 문장", "두 번째 문장"]);
const asyncTokens = await az.analyzeAsync("대용량 문서를 이벤트 루프 블로킹 없이 분석");
az.analyzeStreaming("대용량 스트리밍 텍스트...", (tok) => {
  /* handle token with O(1) memory */
});
```

### Runtime User Dictionary

```ts
const az = BmoAnalyzer.open({
  userDictTsv: "판교테크노밸리\tNNP\t2.0\n서울역광장\t서울역/NNP 광장/NNG\t2.5\n",
});
```

## License & Corpus Attribution

- Code, N-API bindings, and binaries: Apache License 2.0 (`LICENSE`, `NOTICE`)
- Corpus attribution: `THIRD_PARTY.md` (National Institute of Korean Language Modu Corpus, project `비모 형태소 분석기`)
