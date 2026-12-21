"""LangChain BM25Retriever example with BMO-ko Korean morphological analysis.

Install dependencies:
    pip install bmo-ko langchain-community rank_bm25

Run:
    python examples/langchain_bm25_example.py
"""

from __future__ import annotations

from typing import Callable

from bmo import Analyzer
from langchain_community.retrievers import BM25Retriever
from langchain_core.documents import Document

# Content POS tags (Sejong-44) commonly kept for Korean lexical search / BM25.
CONTENT_POS: frozenset[str] = frozenset(
    {
        "NNG",  # 일반 명사
        "NNP",  # 고유 명사
        "NNB",  # 의존 명사
        "NP",   # 대명사
        "NR",   # 수사
        "VV",   # 동사
        "VA",   # 형용사
        "XR",   # 어근
        "MAG",  # 일반 부사
        "MM",   # 관형사
        "SL",   # 외국어
        "SH",   # 한자
        "SN",   # 숫자
    }
)


def make_bmo_preprocess(
    analyzer: Analyzer,
    *,
    decompound: str = "mixed",
    typo: str = "none",
    content_only: bool = True,
) -> Callable[[str], list[str]]:
    """Build a reusable preprocessing function for LangChain BM25Retriever."""

    def preprocess(text: str) -> list[str]:
        tokens = analyzer.analyze(text, decompound=decompound, typo=typo)
        out: list[str] = []
        for tok in tokens:
            if content_only and tok.pos not in CONTENT_POS:
                continue
            form = tok.form.lower() if tok.pos == "SL" else tok.form
            out.append(form)
        return out

    return preprocess


def main() -> None:
    docs = [
        Document(
            page_content="국민건강보험공단 홈페이지에서 건강보험료 환급금을 온라인으로 신청할 수 있습니다.",
            metadata={"id": "doc-1"},
        ),
        Document(
            page_content="어제 택배를 보냈는데 송장번호로 배송 조회가 되지 않아 고객센터에 문의했습니다.",
            metadata={"id": "doc-2"},
        ),
        Document(
            page_content="판교테크노밸리 인근 출근길 지하철이 혼잡하여 버스 노선이 증설되었습니다.",
            metadata={"id": "doc-3"},
        ),
    ]

    # Share a single immutable Analyzer instance across indexing and queries.
    with Analyzer() as az:
        # 1) Standard BM25Retriever with compound noun decompounding ("mixed")
        #    and opt-in typo recovery ("full") so user typos still match clean docs.
        preprocess = make_bmo_preprocess(az, decompound="mixed", typo="full")
        retriever = BM25Retriever.from_documents(
            docs,
            k=2,
            preprocess_func=preprocess,
        )

        queries = [
            ("건강 보험 환급 신청", "doc-1"),
            ("어제 택배 보냇는데 배송 조회 안돼용", "doc-2"),
            ("판교 출근길 지하철", "doc-3"),
        ]

        for query, expected_id in queries:
            q_tokens = preprocess(query)
            results = retriever.invoke(query)
            top_id = results[0].metadata["id"] if results else None
            print(f"Query : {query}")
            print(f"Tokens: {q_tokens}")
            print(f"Top-1 : [{top_id}] {results[0].page_content}\n")
            assert top_id == expected_id, f"Expected {expected_id}, got {top_id}"


if __name__ == "__main__":
    main()
