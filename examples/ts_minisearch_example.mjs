/**
 * MiniSearch Korean BM25+ full-text search example using BMO-ko.
 *
 * Install dependencies:
 *   npm install bmo-ko minisearch
 *
 * Run:
 *   node examples/ts_minisearch_example.mjs
 */

import assert from "node:assert/strict";
import MiniSearch from "minisearch";
import { BmoAnalyzer } from "bmo-ko";

const CONTENT_POS = new Set([
  "NNG", "NNP", "NNB", "NP", "NR",
  "VV", "VA", "XR", "MAG", "MM",
  "SL", "SH", "SN",
]);

function bmoTokenize(az, text, { decompound = "mixed", typo = "none" } = {}) {
  const toks = az.analyze(text, { decompound, typo });
  const out = [];
  for (const t of toks) {
    if (!CONTENT_POS.has(t.pos)) continue;
    out.push(t.pos === "SL" ? t.form.toLowerCase() : t.form);
  }
  return out;
}

const az = BmoAnalyzer.open();
try {
  const miniSearch = new MiniSearch({
    fields: ["title", "body"],
    storeFields: ["title", "body"],
    // Index clean docs with compound-noun decompounding ("mixed") and zero typo overhead
    tokenize: (text) => bmoTokenize(az, text, { decompound: "mixed", typo: "none" }),
    // Enable opt-in typo recovery ("full") at query time
    searchOptions: {
      tokenize: (text) => bmoTokenize(az, text, { decompound: "mixed", typo: "full" }),
      boost: { title: 2 },
    },
  });

  miniSearch.addAll([
    {
      id: "doc-1",
      title: "국민건강보험공단 환급 안내",
      body: "건강보험료 환급금을 온라인으로 신청할 수 있습니다.",
    },
    {
      id: "doc-2",
      title: "택배 배송 조회 문의",
      body: "어제 택배를 보냈는데 송장번호로 배송 조회가 되지 않습니다.",
    },
    {
      id: "doc-3",
      title: "판교 교통 안내",
      body: "판교테크노밸리 인근 출근길 지하철이 혼잡합니다.",
    },
  ]);

  const cases = [
    ["건강 보험 환급 신청", "doc-1"],
    ["택배 보냇는데 배송 조회 안돼용", "doc-2"],
    ["판교 출근길 지하철", "doc-3"],
  ];

  for (const [query, expectedId] of cases) {
    const hits = miniSearch.search(query);
    const topId = hits[0]?.id;
    console.log(`Query: "${query}" -> Top-1: [${topId}] ${hits[0]?.title}`);
    assert.equal(topId, expectedId);
  }
} finally {
  az.close();
}
