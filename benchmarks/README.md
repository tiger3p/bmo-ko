# 공개 평가셋 및 채점 도구 (`benchmarks/`)

본 디렉터리에는 한국어 형태소 분석기의 모호성 해소, 불규칙 활용, 받침 축약, 도메인 어휘, 구어·무공백 강건성을 검증하기 위해 자체 구축한 5종의 공개 평가셋(`3,700`문장, **Apache-2.0**)과 독립 채점 스크립트([`evaluate.py`](evaluate.py))가 포함되어 있습니다.

모든 문장은 BMO-ko의 사전 구축 및 모델 학습 코퍼스와 3중 정규화 키(`exact`, `no_space`, `no_punct`) 기준 중복 `0건`(`0.000%`)으로 분리되어 있습니다.

## 수록 평가셋 (`benchmarks/data/`)

| 파일 | 문장 수 | 구성 및 평가 목적 |
| :--- | :---: | :--- |
| `ko_hard_3000.jsonl` | `3,000` | 10대 형태소 난제 트랙 × 300문장 (`1,225` Minimal Pair 대조쌍 + OOV·구어 복합). 동일 표층형이 문맥에 따라 다른 분할·품사를 갖는 대조쌍 동시 정답률(`PairS44`) 및 무공백(`NS`) 강건성 측정 |
| `gauntlet_300.jsonl` | `300` | 6개 범주(동형이의어, 불규칙·축약, 신조어·기술어, 띄어쓰기 혼란, 밀집 통사, 인용·접사·복합어) × 50문장 전 구간 형태소·품사 골드 및 핵심 함정 구간 평가 |
| `wild_hell_200.jsonl` | `200` | 구어·SNS·커뮤니티 스타일 200문단 (`553`개 트랩: 자모 합침, 오탈자, 신조어, 방언·인용, 무공백 정원길 문장 등) 실질 형태소 복원율 측정 |
| `coda_generalization.jsonl` | `120` | 체언 종성 `ㄴ/ㄹ` 조사 축약(`는/를`) 일반화, 원형 보존(오분절 억제), 경계 판별 측정 |
| `domain_80.jsonl` | `80` | 8개 실무 도메인(이커머스, IT·특허, 의료·바이오, 금융, 법률·행정, SNS, 구어·방언, 문학) × 10문장 전 구간 골드 평가 |

> **외부 공개 평가셋 안내**: [`docs/BENCHMARKS.md`](../docs/BENCHMARKS.md)에 함께 보고된 `Kiwi-510` 모호성 평가셋은 [`bab2min/kiwipiepy` (`benchmark/disambiguate`, Apache-2.0)](https://github.com/bab2min/kiwipiepy/tree/main/benchmark/disambiguate) 원출처에서 받을 수 있습니다.

## 채점 실행 예시

`evaluate.py`는 표준 라이브러리만 사용하며, `bmo` CLI(또는 타 분석기가 출력한 JSONL 예측 파일)를 분석기 중립 정규화 규칙으로 채점합니다.
- 모음조화 및 오타 어미 표면 통일(`아/여→어`, `았/였/엇/앗/엿→었`, `어여/아여/어용→어요`), NFD↔호환자모 통일
- 축약·대명사·의존명사·합성용언 규약 통일(`ㄴ↔는/JX`, `ㄹ↔를/JKO`, `ㄴ↔은/ETM`, `ㄹ↔을/ETM`, `ㅁ↔음/ETN`, `내↔나/NP`, `거↔것/NNB`, `었었↔었+었`, `도와주↔돕+어+주` 등)
- 태그 매핑(`NNBC/NNM→NNB`, `MMA/MMD/MMN→MM`, `KO-HARD-3000` `oov_domain_josa` 트랙의 `NNP/NNG` 동등 처리)
- `WILD-HELL-200`·`DOMAIN-80` 트랩의 복합어 분할/결합 양방향 허용 및 구어 인용 축약 전개(`ㄴ다고+하+어서↔ㄴ대서` 등)

```bash
# 1. bmo CLI 바이너리로 전체 5종 공개 평가셋 채점
python3 benchmarks/evaluate.py --bmo-bin ./bmo --model-dir ./models

# 2. 외부 분석기 예측 결과(한 줄당 [["형태소", "품사"], ...] JSONL)로 KO-HARD-3000 채점
python3 benchmarks/evaluate.py --suite ko_hard_3000 --preds-sp my_preds_sp.jsonl --preds-ns my_preds_ns.jsonl
```
