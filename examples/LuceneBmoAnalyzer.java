import io.github.tiger3p.bmo.BmoAnalyzer;
import io.github.tiger3p.bmo.BmoToken;
import io.github.tiger3p.bmo.DecompoundMode;
import io.github.tiger3p.bmo.TypoMode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.FilteringTokenFilter;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute;
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute;
import org.apache.lucene.analysis.tokenattributes.PositionLengthAttribute;
import org.apache.lucene.analysis.tokenattributes.TypeAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.PhraseQuery;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.ByteBuffersDirectory;

/**
 * Reference Apache Lucene (9.x / 10.x) {@link Analyzer} and {@link Tokenizer} adapter for BMO-ko.
 *
 * <p>Key details handled by this adapter:</p>
 * <ul>
 *   <li>Converts BMO-ko UTF-8 byte offsets ({@code byteStart}/{@code byteEnd}) into Lucene UTF-16
 *       {@code char} offsets, including supplementary characters / emojis (surrogate pairs).</li>
 *   <li>Preserves {@link PositionIncrementAttribute} and {@link PositionLengthAttribute} so
 *       {@link DecompoundMode#MIXED} compound-noun graphs work with {@link PhraseQuery}.</li>
 *   <li>Filters stop POS tags via Lucene's {@link FilteringTokenFilter} so skipped token position
 *       increments are accumulated safely.</li>
 *   <li>Shares a single immutable thread-safe {@link BmoAnalyzer} instance across all Lucene
 *       indexing and search threads without closing the caller-owned analyzer.</li>
 * </ul>
 */
public final class LuceneBmoAnalyzer extends Analyzer {

    /** Default Sejong-44 function/punctuation POS tags to filter out for search indexing. */
    public static final Set<String> DEFAULT_STOP_TAGS = Set.of(
            "JKS", "JKC", "JKG", "JKO", "JKB", "JKV", "JKQ", "JX", "JC",
            "EP", "EF", "EC", "ETN", "ETM",
            "SF", "SP", "SS", "SE", "SO", "SW"
    );

    private final BmoAnalyzer bmo;
    private final DecompoundMode decompoundMode;
    private final TypoMode typoMode;
    private final Set<String> stopTags;

    public LuceneBmoAnalyzer(BmoAnalyzer bmo) {
        this(bmo, DecompoundMode.MIXED, TypoMode.NONE, DEFAULT_STOP_TAGS);
    }

    public LuceneBmoAnalyzer(
            BmoAnalyzer bmo,
            DecompoundMode decompoundMode,
            TypoMode typoMode,
            Set<String> stopTags) {
        this.bmo = Objects.requireNonNull(bmo, "bmo");
        this.decompoundMode = Objects.requireNonNull(decompoundMode, "decompoundMode");
        this.typoMode = Objects.requireNonNull(typoMode, "typoMode");
        this.stopTags = (stopTags == null) ? Collections.emptySet() : Set.copyOf(stopTags);
    }

    @Override
    protected TokenStreamComponents createComponents(String fieldName) {
        BmoTokenizer tokenizer = new BmoTokenizer(bmo, decompoundMode, typoMode);
        if (stopTags.isEmpty()) {
            return new TokenStreamComponents(tokenizer);
        }
        return new TokenStreamComponents(tokenizer, new BmoPosStopFilter(tokenizer, stopTags));
    }

    /** Lucene {@link Tokenizer} backed by a shared {@link BmoAnalyzer}. */
    public static final class BmoTokenizer extends Tokenizer {
        private final BmoAnalyzer bmo;
        private final DecompoundMode decompoundMode;
        private final TypoMode typoMode;

        private final CharTermAttribute termAtt = addAttribute(CharTermAttribute.class);
        private final OffsetAttribute offsetAtt = addAttribute(OffsetAttribute.class);
        private final PositionIncrementAttribute posIncAtt = addAttribute(PositionIncrementAttribute.class);
        private final PositionLengthAttribute posLenAtt = addAttribute(PositionLengthAttribute.class);
        private final TypeAttribute typeAtt = addAttribute(TypeAttribute.class);

        private List<BmoToken> tokens = Collections.emptyList();
        private int[] byteToChar = new int[0];
        private int cursor = 0;
        private int finalOffset = 0;

        public BmoTokenizer(BmoAnalyzer bmo, DecompoundMode decompoundMode, TypoMode typoMode) {
            this.bmo = Objects.requireNonNull(bmo, "bmo");
            this.decompoundMode = Objects.requireNonNull(decompoundMode, "decompoundMode");
            this.typoMode = Objects.requireNonNull(typoMode, "typoMode");
        }

        @Override
        public boolean incrementToken() {
            clearAttributes();
            if (cursor >= tokens.size()) {
                return false;
            }

            BmoToken tok = tokens.get(cursor);
            String form = tok.form();
            if ("SL".equals(tok.pos())) {
                form = form.toLowerCase(java.util.Locale.ROOT);
            }
            termAtt.setEmpty().append(form);

            int startChar = mapByteOffset(tok.byteStart());
            int endChar = mapByteOffset(tok.byteEnd());
            if (endChar < startChar) {
                endChar = startChar;
            }
            offsetAtt.setOffset(correctOffset(startChar), correctOffset(endChar));

            int posInc = tok.positionIncrement();
            if (cursor == 0 && posInc <= 0) {
                posInc = 1;
            }
            posIncAtt.setPositionIncrement(posInc);
            posLenAtt.setPositionLength(Math.max(1, tok.positionLength()));
            typeAtt.setType(tok.pos());

            cursor++;
            return true;
        }

        @Override
        public void end() throws IOException {
            super.end();
            offsetAtt.setOffset(finalOffset, finalOffset);
        }

        @Override
        public void reset() throws IOException {
            super.reset();
            String text = readAll(input);
            this.finalOffset = correctOffset(text.length());
            this.cursor = 0;
            if (text.isEmpty()) {
                this.tokens = Collections.emptyList();
                this.byteToChar = new int[] {0};
                return;
            }
            this.byteToChar = buildUtf8ByteToCharMap(text);
            this.tokens = bmo.analyze(text, decompoundMode, typoMode);
        }

        private int mapByteOffset(int byteOffset) {
            if (byteToChar.length == 0) {
                return 0;
            }
            if (byteOffset <= 0) {
                return 0;
            }
            if (byteOffset >= byteToChar.length) {
                return byteToChar[byteToChar.length - 1];
            }
            return byteToChar[byteOffset];
        }

        private static String readAll(java.io.Reader reader) throws IOException {
            StringBuilder sb = new StringBuilder(256);
            char[] buf = new char[1024];
            int n;
            while ((n = reader.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
            return sb.toString();
        }

        /**
         * Builds an exact lookup table from UTF-8 byte offset to UTF-16 {@code char} offset,
         * handling ASCII (1B), BMP Korean (3B -> 1 char), and supplementary code points / emojis
         * (4B -> 2 chars).
         */
        static int[] buildUtf8ByteToCharMap(String text) {
            int utf8Len = text.getBytes(StandardCharsets.UTF_8).length;
            int[] map = new int[utf8Len + 1];
            int bytePos = 0;
            int charPos = 0;
            final int len = text.length();
            while (charPos < len) {
                int cp = text.codePointAt(charPos);
                int charCount = Character.charCount(cp);
                int byteCount;
                if (cp <= 0x7F) {
                    byteCount = 1;
                } else if (cp <= 0x7FF) {
                    byteCount = 2;
                } else if (cp <= 0xFFFF) {
                    byteCount = 3;
                } else {
                    byteCount = 4;
                }
                for (int b = 0; b < byteCount && bytePos + b <= utf8Len; b++) {
                    map[bytePos + b] = charPos;
                }
                bytePos += byteCount;
                charPos += charCount;
            }
            map[utf8Len] = len;
            return map;
        }
    }

    /** Stops tokens whose {@link TypeAttribute} matches a configured Sejong-44 POS tag set. */
    public static final class BmoPosStopFilter extends FilteringTokenFilter {
        private final TypeAttribute typeAtt = addAttribute(TypeAttribute.class);
        private final Set<String> stopTags;

        public BmoPosStopFilter(TokenStream in, Set<String> stopTags) {
            super(in);
            this.stopTags = stopTags;
        }

        @Override
        protected boolean accept() {
            return !stopTags.contains(typeAtt.type());
        }
    }

    /** Self-contained smoke test: UTF-16 offsets (with emoji), compound-noun PhraseQuery, and typo query. */
    public static void main(String[] args) throws Exception {
        try (BmoAnalyzer bmo = BmoAnalyzer.open();
             LuceneBmoAnalyzer indexAnalyzer = new LuceneBmoAnalyzer(
                     bmo, DecompoundMode.MIXED, TypoMode.NONE, DEFAULT_STOP_TAGS);
             LuceneBmoAnalyzer queryAnalyzer = new LuceneBmoAnalyzer(
                     bmo, DecompoundMode.MIXED, TypoMode.FULL, DEFAULT_STOP_TAGS);
             ByteBuffersDirectory dir = new ByteBuffersDirectory()) {

            // 1. Verify UTF-8 -> UTF-16 offset mapping with a 4-byte emoji (2 UTF-16 chars)
            String sample = "🚀 국민건강보험공단 안내";
            System.out.println("Tokens for: " + sample);
            try (TokenStream ts = indexAnalyzer.tokenStream("body", sample)) {
                CharTermAttribute term = ts.addAttribute(CharTermAttribute.class);
                OffsetAttribute off = ts.addAttribute(OffsetAttribute.class);
                PositionIncrementAttribute inc = ts.addAttribute(PositionIncrementAttribute.class);
                PositionLengthAttribute len = ts.addAttribute(PositionLengthAttribute.class);
                TypeAttribute type = ts.addAttribute(TypeAttribute.class);
                ts.reset();
                while (ts.incrementToken()) {
                    String slice = sample.substring(off.startOffset(), off.endOffset());
                    System.out.printf(
                            "  %-10s pos=%-3s inc=%d len=%d char=[%d:%d] slice=\"%s\"%n",
                            term.toString(), type.type(), inc.getPositionIncrement(),
                            len.getPositionLength(), off.startOffset(), off.endOffset(), slice);
                    if ("안내".equals(term.toString()) && !"안내".equals(slice)) {
                        throw new AssertionError("UTF-16 offset mismatch: expected '안내', got '" + slice + "'");
                    }
                }
                ts.end();
            }

            // 2. Index documents into an in-memory Lucene index
            try (IndexWriter writer = new IndexWriter(dir, new IndexWriterConfig(indexAnalyzer))) {
                addDoc(writer, "doc-1", "🚀 국민건강보험공단에서 건강보험 환급금을 안내합니다.");
                addDoc(writer, "doc-2", "어제 택배를 보냈는데 아직 도착하지 않았습니다.");
            }

            // 3. Query with TermQuery & PhraseQuery over decompounded tokens
            try (DirectoryReader reader = DirectoryReader.open(dir)) {
                IndexSearcher searcher = new IndexSearcher(reader);

                // Decompounded sub-noun phrase: "건강" + "보험" inside "국민건강보험공단"
                PhraseQuery phrase = new PhraseQuery("body", "건강", "보험");
                TopDocs hits = searcher.search(phrase, 5);
                if (hits.totalHits.value < 1) {
                    throw new AssertionError("Expected PhraseQuery hit for decompounded '건강 보험'");
                }
                System.out.println("PhraseQuery('건강 보험') matched: "
                        + searcher.storedFields().document(hits.scoreDocs[0].doc).get("id"));

                // Query with typo recovery ("보냇는데" -> "보내")
                String recoveredTerm = null;
                try (TokenStream qts = queryAnalyzer.tokenStream("body", "택배 보냇는데")) {
                    CharTermAttribute term = qts.addAttribute(CharTermAttribute.class);
                    qts.reset();
                    while (qts.incrementToken()) {
                        if ("보내".equals(term.toString())) {
                            recoveredTerm = term.toString();
                        }
                    }
                    qts.end();
                }
                if (recoveredTerm == null) {
                    throw new AssertionError("Expected typo-recovered stem '보내'");
                }
                TopDocs typoHits = searcher.search(new TermQuery(new Term("body", recoveredTerm)), 5);
                if (typoHits.totalHits.value < 1) {
                    throw new AssertionError("Expected TermQuery hit for typo-recovered '보내'");
                }
                System.out.println("Typo-recovered TermQuery('보내') matched: "
                        + searcher.storedFields().document(typoHits.scoreDocs[0].doc).get("id"));
            }
        }
    }

    private static void addDoc(IndexWriter writer, String id, String body) throws IOException {
        Document doc = new Document();
        doc.add(new Field("id", id, TextField.TYPE_STORED));
        doc.add(new TextField("body", body, Field.Store.YES));
        writer.addDocument(doc);
    }
}
