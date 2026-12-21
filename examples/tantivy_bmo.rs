//! Reference Apache Tantivy `Tokenizer` adapter for BMO-ko.
//!
//! Unlike Lucene (UTF-16 char offsets), Tantivy uses UTF-8 byte offsets natively — so BMO-ko's
//! `byte_start` / `byte_end`, `position_increment`, and `position_length` map directly with
//! zero offset conversion table overhead.

use bmo_ko::{AnalyzeOptions, Analyzer, DecompoundMode, TypoMode};
use std::collections::HashSet;
use std::sync::Arc;
use tantivy::collector::TopDocs;
use tantivy::query::{PhraseQuery, QueryParser, TermQuery};
use tantivy::schema::{IndexRecordOption, Schema, TextFieldIndexing, TextOptions, Value, STORED};
use tantivy::tokenizer::{Token, TokenStream, Tokenizer};
use tantivy::{doc, Index, Term};

/// Default Sejong-44 function/punctuation tags excluded from lexical search indexing.
const DEFAULT_STOP_TAGS: &[&str] = &[
    "JKS", "JKC", "JKG", "JKO", "JKB", "JKV", "JKQ", "JX", "JC",
    "EP", "EF", "EC", "ETN", "ETM",
    "SF", "SP", "SS", "SE", "SO", "SW",
];

/// Tantivy `Tokenizer` backed by a shared immutable `bmo_ko::Analyzer`.
#[derive(Clone)]
pub struct BmoTantivyTokenizer {
    analyzer: Analyzer,
    options: AnalyzeOptions,
    stop_tags: Arc<HashSet<&'static str>>,
}

impl BmoTantivyTokenizer {
    pub fn new(analyzer: Analyzer, decompound: DecompoundMode, typo: TypoMode) -> Self {
        let stop_tags = Arc::new(DEFAULT_STOP_TAGS.iter().copied().collect());
        Self {
            analyzer,
            options: AnalyzeOptions::new(decompound, typo),
            stop_tags,
        }
    }
}

pub struct BmoTokenStream {
    tokens: Vec<Token>,
    cursor: usize,
}

impl TokenStream for BmoTokenStream {
    fn advance(&mut self) -> bool {
        if self.cursor < self.tokens.len() {
            self.cursor += 1;
            true
        } else {
            false
        }
    }

    fn token(&self) -> &Token {
        &self.tokens[self.cursor - 1]
    }

    fn token_mut(&mut self) -> &mut Token {
        &mut self.tokens[self.cursor - 1]
    }
}

impl Tokenizer for BmoTantivyTokenizer {
    type TokenStream<'a> = BmoTokenStream;

    fn token_stream<'a>(&'a mut self, text: &'a str) -> Self::TokenStream<'a> {
        let raw_tokens = self
            .analyzer
            .analyze_with_options(text, self.options)
            .unwrap_or_default();

        let mut out = Vec::with_capacity(raw_tokens.len());
        let mut abs_pos: usize = 0;
        let mut has_emitted = false;
        let mut pending_inc: usize = 0;

        for tok in raw_tokens {
            let inc = tok.position_increment as usize;
            if self.stop_tags.contains(tok.pos.as_str()) {
                pending_inc += inc;
                continue;
            }

            let effective_inc = pending_inc + inc;
            pending_inc = 0;
            if !has_emitted {
                abs_pos = 0;
                has_emitted = true;
            } else {
                abs_pos += effective_inc;
            }

            let text_val = if tok.pos == "SL" {
                tok.form.to_ascii_lowercase()
            } else {
                tok.form
            };

            out.push(Token {
                offset_from: tok.byte_start,
                offset_to: tok.byte_end,
                position: abs_pos,
                text: text_val,
                position_length: (tok.position_length as usize).max(1),
            });
        }

        BmoTokenStream {
            tokens: out,
            cursor: 0,
        }
    }
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let model_dir = std::env::args()
        .nth(1)
        .unwrap_or_else(|| "./models".to_string());
    let bmo = Analyzer::open(&model_dir)?;

    let mut schema_builder = Schema::builder();
    let id_field = schema_builder.add_text_field("id", tantivy::schema::STRING | STORED);
    let body_indexing = TextFieldIndexing::default()
        .set_tokenizer("bmo_index")
        .set_index_option(IndexRecordOption::WithFreqsAndPositions);
    let body_field = schema_builder.add_text_field(
        "body",
        TextOptions::default()
            .set_indexing_options(body_indexing)
            .set_stored(),
    );
    let schema = schema_builder.build();

    let index = Index::create_in_ram(schema);
    index.tokenizers().register(
        "bmo_index",
        BmoTantivyTokenizer::new(bmo.clone(), DecompoundMode::Mixed, TypoMode::NONE),
    );
    let mut query_tok = BmoTantivyTokenizer::new(bmo.clone(), DecompoundMode::Mixed, TypoMode::FULL);

    // 1. Verify exact UTF-8 byte offsets even with a 4-byte emoji prefix
    let sample = "🚀 국민건강보험공단 안내";
    let mut ts = query_tok.token_stream(sample);
    println!("Tokens for: {sample}");
    while ts.advance() {
        let t = ts.token();
        let slice = &sample[t.offset_from..t.offset_to];
        println!(
            "  {:<12} pos={} len={} bytes=[{}..{}] slice={:?}",
            t.text, t.position, t.position_length, t.offset_from, t.offset_to, slice
        );
        if t.text == "안내" {
            assert_eq!(slice, "안내");
        }
    }

    // 2. Index documents
    let mut writer = index.writer(15_000_000)?;
    writer.add_document(doc!(
        id_field => "doc-1",
        body_field => "🚀 국민건강보험공단에서 건강보험 환급금을 안내합니다.",
    ))?;
    writer.add_document(doc!(
        id_field => "doc-2",
        body_field => "어제 택배를 보냈는데 아직 도착하지 않았습니다.",
    ))?;
    writer.commit()?;

    let reader = index.reader()?;
    let searcher = reader.searcher();

    // 3. PhraseQuery over decompounded sub-nouns: "건강" + "보험"
    let phrase = PhraseQuery::new(vec![
        Term::from_field_text(body_field, "건강"),
        Term::from_field_text(body_field, "보험"),
    ]);
    let hits = searcher.search(&phrase, &TopDocs::with_limit(5))?;
    assert!(!hits.is_empty(), "Expected PhraseQuery match for '건강 보험'");
    let top_doc: tantivy::TantivyDocument = searcher.doc(hits[0].1)?;
    let top_id = top_doc.get_first(id_field).and_then(|v| v.as_str()).unwrap();
    assert_eq!(top_id, "doc-1");
    println!("PhraseQuery('건강 보험') matched: {top_id}");

    // 4. Query-time typo recovery ("택배 보냇는데" -> "보내")
    let mut recovered = None;
    let mut qts = query_tok.token_stream("택배 보냇는데");
    while qts.advance() {
        if qts.token().text == "보내" {
            recovered = Some(qts.token().text.clone());
        }
    }
    let stem = recovered.expect("Expected typo-recovered stem '보내'");
    let tq = TermQuery::new(
        Term::from_field_text(body_field, &stem),
        IndexRecordOption::Basic,
    );
    let typo_hits = searcher.search(&tq, &TopDocs::with_limit(5))?;
    assert!(!typo_hits.is_empty());
    let typo_doc: tantivy::TantivyDocument = searcher.doc(typo_hits[0].1)?;
    let typo_id = typo_doc.get_first(id_field).and_then(|v| v.as_str()).unwrap();
    assert_eq!(typo_id, "doc-2");
    println!("Typo-recovered TermQuery('보내') matched: {typo_id}");

    // 5. Standard QueryParser smoke check
    let qp = QueryParser::for_index(&index, vec![body_field]);
    let q = qp.parse_query("국민건강보험공단 환급금")?;
    let qhits = searcher.search(&q, &TopDocs::with_limit(5))?;
    assert!(!qhits.is_empty());
    println!("QueryParser matched {} doc(s)", qhits.len());

    Ok(())
}
