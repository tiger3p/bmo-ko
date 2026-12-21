# 라이선스 및 학습 데이터 출처 고지 (BMO-ko)

## 1. 라이선스 및 공개 범위

- **소스 공개 (Apache License 2.0)**: 본 저장소의 SDK·언어 바인딩·C ABI 헤더·예제·공개 평가셋(`include/`, `bindings/`, `examples/`, `benchmarks/`)
- **바이너리·모델 배포 (코어 소스 비공개, Apache License 2.0 조건 이용·재배포)**: GitHub Releases 및 패키지 레지스트리(PyPI, Maven Central, npm)로 배포되는 사전 빌드 추론 바이너리(`bmo`, `libbmo.*`, `libbmo_jni.*`, `bmo_napi.node`)와 사전·모델 파일(`bmo_lex.bin`, `bmo_model.bin`)은 **[Apache License 2.0](LICENSE)** 및 [`NOTICE`](NOTICE) 조건에 따라 상업적 이용·수정·재배포가 허용됩니다(코어 추론 엔진 및 학습 파이프라인 소스는 비공개로 유지됩니다).
- 외부 형태소 분석기(MeCab, Kiwi 등)의 코드·사전·모델이나 `GPL`/`LGPL`/`CC-BY-SA`/`NC`/`ND` 라이선스 자료(위키백과, 나무위키, 우리말샘 등)는 포함하지 않습니다.

## 2. 국립국어원 모두의 말뭉치 활용 및 공개 승인 고지

사전(`bmo_lex.bin`) 및 모델(`bmo_model.bin`) 학습에는 국립국어원 [모두의 말뭉치](https://kli.korean.go.kr/corpus)를 **국립국어원 말뭉치 이용 약정**(활용 사업명: `비모 형태소 분석기`)에 따라 활용했으며, 국립국어원 모두의 말뭉치 포털을 통해 **결과물 공개 신청(공개 범위: 외부 전체, 원문 불포함) 정식 승인**을 받아 배포합니다.

- 문어 말뭉치 2025 (`NIKL_WRITTEN_2025_v1.0`)
- 신문 말뭉치 2025 (`NIKL_NEWSPAPER_2025_v1.1`)
- 온라인 게시 자료 말뭉치 2025 (`NIKL_Online_Posting_Materials_Corpus_2025_v1.0`)
- 일상 대화 말뭉치 2025 (`NIKL_DIALOGUE_2025_v1.0`)
- 메신저 말뭉치 (`NIKL_MESSENGER_v2.0`)
- 지역어(방언) 말뭉치 2021 (`NIKL_Korean_Dialect_2021`)
- 형태 분석 말뭉치 2025 (`NIKL_MP_2025_v1.0`) 및 형태 분석 말뭉치 v1.1 (`NIKL_MP_v1.1`)
- 어휘 의미 분석 말뭉치 2020 v2.0 (`NIKL_LS_2020_v2.0`)
- 구문 분석 말뭉치 2024 (`NIKL_DP_2024_v1.0`)
- 맞춤법 교정 말뭉치 2021·2022 (`NIKL_EC_2021_v1.0`, `NIKL_EC_2022_v1.0`)

> 모두의 말뭉치 원문 데이터와 원문 문장은 본 저장소와 배포 패키지에 일절 포함하지 않습니다. `bmo_lex.bin`에는 개별 형태소 표제어·품사·통계 가중치만 수록되어 있습니다.

## 3. 함께 활용된 허용적 공개 데이터 출처

| 구분 | 데이터셋 / 제공처 | 라이선스 |
| :--- | :--- | :--- |
| 공공 어휘 | [공공데이터포털](https://www.data.go.kr/) 전국 학교 기본정보 / 지명 / 국가기술표준원(KATS) 인증제품 / 농촌진흥청 식품명 | 공공누리 제1유형 |
| 법령 텍스트 | [`chaannwooff/Korean_law`](https://huggingface.co/datasets/chaannwooff/Korean_law), [`Wookhyeon/korean-law-articles`](https://huggingface.co/datasets/Wookhyeon/korean-law-articles) (법제처 OpenAPI) | CC-BY-4.0 / CC0-1.0 |
| 일반 텍스트 | [`maywell/korean_textbooks`](https://huggingface.co/datasets/maywell/korean_textbooks) (위키 제외 서브셋) | Apache-2.0 |
| 문학·서사 텍스트 | [`werty1248/Korean-1930-Novel-Scene-Summarize`](https://huggingface.co/datasets/werty1248/Korean-1930-Novel-Scene-Summarize), [`g0ster/TinyStories-Korean`](https://huggingface.co/datasets/g0ster/TinyStories-Korean) | MIT |
| 대화·리뷰 텍스트 | [`songys/Chatbot_data`](https://github.com/songys/Chatbot_data), [`e9t/nsmc`](https://github.com/e9t/nsmc) | MIT / CC0-1.0 |

## 4. 평가셋 무오염 검증

벤치마크에 사용된 전 7종 평가셋(`EXT500`, `KO-GAUNTLET-300`, `WILD-HELL-200`, `CODA-GEN-120`, `DOMAIN-80`, `Kiwi-510`, `KO-HARD-3000`, 총 `4,710`문장)은 학습 데이터와 3중 키(`exact` / `no_space` / `no_punct`) 기준 중복 **`0 / 4,710` (`0.000%`)**으로 완전 분리되어 있습니다([`docs/BENCHMARKS.md`](docs/BENCHMARKS.md)).

## 5. 사전 빌드 바이너리에 포함된 오픈소스 런타임 고지

배포되는 네이티브 바이너리(`bmo`, `libbmo.*`, `libbmo_jni.*`, `bmo_napi.node`)는 Zig 툴체인으로 빌드되며, Zig 표준 라이브러리(`std`) 및 `compiler_rt` 런타임 코드가 정적으로 포함되어 있습니다(Linux 바이너리는 시스템 `glibc 2.17`에 동적 링크되며 `musl`을 포함하지 않습니다).

```text
The Zig Standard Library and compiler_rt
Copyright (c) Zig contributors

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
```
