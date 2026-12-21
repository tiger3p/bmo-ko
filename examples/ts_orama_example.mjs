/**
 * Orama (@orama/orama) Korean BM25 / Hybrid Search example using BMO-ko.
 *
 * Install dependencies:
 *   npm install bmo-ko @orama/orama
 *
 * Run:
 *   node examples/ts_orama_example.mjs
 */

import assert from "node:assert/strict";
import { create, insertMultiple, search } from "@orama/orama";
import { BmoAnalyzer } from "bmo-ko";

const CONTENT_POS = new Set([
  "NNG", "NNP", "NNB", "NP", "NR",
  "VV", "VA", "XR", "MAG", "MM",
  "SL", "SH", "SN",
]);

function createBmoOramaTokenizer(az, { decompound = "mixed", typo = "full" } = {}) {
  const normalizationCache = new Map();
  return {
    language: "korean",
    normalizationCache,
    tokenize(raw) {
      if (typeof raw !== "string" || raw.length === 0) return [];
      const toks = az.analyze(raw, { decompound, typo });
      const out = [];
      for (const t of toks) {
        if (!CONTENT_POS.has(t.pos)) continue;
        out.push(t.pos === "SL" ? t.form.toLowerCase() : t.form);
      }
      return out;
    },
  };
}

const az = BmoAnalyzer.open();
try {
  const db = create({
    schema: {
      id: "string",
      title: "string",
      body: "string",
    },
    components: {
      tokenizer: createBmoOramaTokenizer(az, { decompound: "mixed", typo: "full" }),
    },
  });

  await insertMultiple(db, [
    {
      id: "doc-1",
      title: "국민건강보험공단 환급 안내",
      body: "국민건강보험공단 홈페이지에서 건강보험료 환급금을 온라인으로 신청할 수 있습니다.",
    },
    {
      id: "doc-2",
      title: "택배 배송 조회 문의",
      body: "어제 택배를 보냈는데 송장번호로 배송 조회가 되지 않아 고객센터에 문의했습니다.",
    },
    {
      id: "doc-3",
      title: "판교 교통 안내",
      body: "판교테크노밸리 인근 출근길 지하철이 혼잡하여 버스 노선이 증설되었습니다.",
    },
  ]);

  const cases = [
    ["건강 보험 환급 신청", "doc-1"],
    ["어제 택배 보냇는데 배송 조회 안돼용", "doc-2"],
    ["판교 출근길 지하철", "doc-3"],
  ];

  for (const [term, expectedId] of cases) {
    const res = await search(db, { term, limit: 2 });
    const topId = res.hits[0]?.document?.id;
    console.log(`Query: "${term}" -> Top-1: [${topId}] ${res.hits[0]?.document?.title}`);
    assert.equal(topId, expectedId);
  }
} finally {
  az.close();
}
