# API 및 CLI 레퍼런스 (`BMO-ko`)

## 1. CLI (`bmo`)

표준 입력(`stdin`) 또는 파일을 UTF-8 줄 단위로 스트리밍 분석합니다.

```bash
bmo [options] [input-file]
```

### 옵션 목록

| 옵션 | 기본값 | 설명 |
| :--- | :--- | :--- |
| `--model-dir <dir>` | `build/bmo_bins` | `bmo_lex.bin`과 `bmo_model.bin`이 위치한 디렉터리 경로 |
| `--user-dict <path>` | *(없음)* | UTF-8 TSV 형식의 런타임 사용자 사전 파일 경로 |
| `-i`, `--input <path>` | `stdin` | 입력 텍스트 파일 경로(위치 인자로도 지정 가능) |
| `-o`, `--output <path>` | `stdout` | 분석 결과를 기록할 출력 파일 경로 |
| `--format <fmt>` | `pos` | 출력 형식 지정 (`pos`, `morphs`, `tsv`, `json`) |
| `--decompound <mode>` | `none` | 복합명사 분해 모드 (`none`, `mixed`, `discard`) |
| `--typo <mode>` | `none` | 선택형 런타임 오타 복원 (`none`, `basic`, `colloquial`, `full` 또는 콤마 조합) |
| `--bench <N>` | `0` *(비활성)* | 입력 전체를 워밍업 1회 후 `N`회 반복 실행하고 평균 지연(`avg_us`)과 처리량(`tok_per_sec`) 출력 |
| `-V`, `--version` | — | 버전 출력 후 종료 |
| `-h`, `--help` | — | 도움말 출력 후 종료 |

### 출력 형식 (`--format`)

| 값 | 형식 | 예시 (`하늘을 나는`) |
| :--- | :--- | :--- |
| `pos` | 공백으로 구분된 `형태소/품사` 한 줄 | `하늘/NNG 을/JKO 날/VV 는/ETM` |
| `morphs` | 품사 없이 형태소 표면만 공백 구분 한 줄 | `하늘 을 날 는` |
| `tsv` | 토큰당 1줄(`형태소\t품사\tbyte_start\tbyte_end`), 문장 끝 `EOS` | `하늘\tNNG\t0\t6` … `EOS` |
| `json` | 문장당 1줄 JSON 배열 (`form`, `pos`, `start`, `end`) | `[{"form":"하늘","pos":"NNG","start":0,"end":6}, ...]` |

### 복합명사 분해 모드 (`--decompound`)

| 값 | 동작 | 예시 (`국민건강보험공단`) |
| :--- | :--- | :--- |
| `none` | 사전에 등재된 복합명사를 그대로 유지 | `국민건강보험공단/NNP` |
| `mixed` | 원본 복합명사와 분해된 구성 명사를 함께 출력 (검색 색인 권장) | `국민건강보험공단/NNP 국민/NNG 건강/NNG 보험/NNG 공단/NNG` |
| `discard` | 원본 복합명사를 제외하고 구성 명사만 출력 | `국민/NNG 건강/NNG 보험/NNG 공단/NNG` |

### 런타임 오타 복원 모드 (`--typo`)

기본값(`none`)에서는 비활성화되어 속도·정확도 오버헤드가 0%입니다. 댓글·채팅 등 비정형 구어 텍스트를 처리할 때만 선택적으로 활성화할 수 있습니다.

| 값 | 활성화 플래그 | 설명 |
| :--- | :--- | :--- |
| `none` | `0` *(기본)* | 오타 복원 비활성화 |
| `basic` | `basic` | 일반 자모·받침·모음 오타 (`죽겟다 → 죽겠다`, `괜찬아 → 괜찮아`, `남앗는데 → 남았는데`, `해야대는 → 해야되는` 등) |
| `colloquial` | `basic`, `colloquial` | `basic` + 어절 말미 구어 종성 `ㅇ`·`여→요` 변형 (`싶당 → 싶다`, `어용 → 어요`, `주세여 → 주세요` 등) |
| `full` | `basic`, `colloquial`, `continual`, `lengthening` | 위 항목 + 연철(`머것는데 → 먹었는데`, `가튼데 → 같은데`) 및 모음 장음 압축(`지인짜 → 진짜`, `너어무 → 너무`) |

콤마로 개별 플래그 조합도 가능합니다(예: `--typo basic,continual`).

---

## 2. 사용자 사전 규격 (`--user-dict` / `UserDict`)

UTF-8 텍스트 파일로, 빈 줄과 `#`으로 시작하는 주석 줄은 무시합니다. 탭(`\t`)으로 컬럼을 구분하며 두 가지 엔트리 형식을 지원합니다.

### 형식 A: 단일 형태소 등록

```tsv
표층형	품사	[가중치]	[불규칙클래스]
```

| 컬럼 | 필수 여부 | 기본값 | 설명 |
| :--- | :---: | :---: | :--- |
| `표층형` | 필수 | — | 등록할 형태소 문자열 (최대 128바이트). 체언 등록 시 받침 `ㄴ/ㄹ` 축약(`는/JX`, `를/JKO`) 자동 연동 |
| `품사` | 필수 | — | 세종 44품사 태그 (`NNG`, `NNP`, `VV`, `VA`, `MAG` 등) |
| `가중치` | 선택 | `6.0` | 사전 점수 가산치(생략 시 `6.0`이 적용되어 일반 동형 분절보다 우선 채택되며, 가산치를 끄려면 `0.0` 지정) |
| `불규칙클래스` | 선택 | `REG` | 용언(`VV`/`VA`) 활용 시 적용할 불규칙 유형 (아래 표 참조) |

#### 지원 불규칙 클래스 (대소문자 구분 없음)

| 코드 | 불규칙 유형 | 예시 어간 |
| :--- | :--- | :--- |
| `REG` *(또는 생략)* | 규칙 활용 | `먹`, `고프` |
| `B_IRR` | ㅂ 불규칙 (`ㅂ → 우/오`) | `눕` (`누워`, `누운`), `돕` |
| `D_IRR` | ㄷ 불규칙 (`ㄷ → ㄹ`) | `듣` (`들어`), `걷` |
| `S_IRR` | ㅅ 불규칙 (`ㅅ` 탈락) | `짓` (`지어`), `낫` |
| `H_IRR` | ㅎ 불규칙 (`ㅎ` 탈락·축약) | `파랗` (`파래`), `하얗` |
| `RU_IRR` | 르 불규칙 (`르 → ㄹ라/ㄹ러`) | `부르` (`불러`), `흐르` |
| `REO_IRR` | 러 불규칙 (`어 → 러`) | `이르` (`이르러`), `푸르` |
| `L_DROP` | ㄹ 탈락 | `살` (`사는`, `삽니다`), `알` |

### 형식 B: 기분석 강제 분할 등록

2번째 컬럼에 공백으로 구분된 `형태소/품사` 시퀀스를 적으면 해당 표층형을 지정된 형태소열로 분할합니다(최대 16개 형태소).

```tsv
표층형	형태소1/품사1 형태소2/품사2 ...	[가중치]
서울역광장	서울역/NNP 광장/NNG	2.5
```

---

## 3. Python SDK (`pip install bmo-ko` / `bindings/python/bmo`)

CPython 3.10+ Stable ABI(`abi3`) 네이티브 확장(`_bmo_py`, GIL 해제)을 기본으로 실행하며, `lib_path` 명시 시 `ctypes` 백엔드로도 동작합니다. 외부 서드파티 Python 의존성이 없으며, `pip install bmo-ko`로 설치하면 플랫폼별 네이티브 바이너리와 사전·모델 패키지(`bmo-ko-models`)가 함께 설치됩니다.

### `Analyzer(model_dir=None, *, lib_path=None, user_dict=None)`

| 인자 | 타입 | 기본값 | 설명 |
| :--- | :--- | :--- | :--- |
| `model_dir` | `str \| PathLike \| None` | `None` | `bmo_lex.bin`, `bmo_model.bin` 디렉터리 경로. 생략 시 `BMO_MODEL_DIR` → 번들 `bmo-ko-models` → `./models` 순으로 탐색 |
| `lib_path` | `str \| PathLike \| None` | `None` | 명시적 `libbmo` 공유 라이브러리 경로 지정(지정 시 `ctypes` 백엔드 강제 사용; 생략 시 기본 `abi3` 네이티브 확장 자동 로드) |
| `user_dict` | `str \| PathLike \| UserDict \| None` | `None` | TSV 파일 경로 또는 미리 컴파일한 `UserDict` 객체 |

- `with Analyzer(...) as az:` 컨텍스트 매니저를 지원하며, 종료 시 `az.close()`로 네이티브 핸들과 메모리 매핑을 해제합니다.
- 하나의 `Analyzer` 인스턴스는 불변이므로 여러 스레드에서 동시에 `analyze()`를 호출해도 안전합니다(내부 유한 워크스페이스 풀 자동 재사용 및 대형 문서 처리 후 메모리 자동 회수).

### `Analyzer` 분석 메서드

| 메서드 | 설명 |
| :--- | :--- |
| `analyze(text, *, decompound="none", typo="none") -> list[Token]` | 단건 UTF-8 문자열 분석 (내부 유한 워크스페이스 풀 자동 관리) |
| `analyze_batch(texts, *, decompound="none", typo="none", num_threads=1) -> list[list[Token]]` | 다건 일괄 분석. `num_threads >= 2` 또는 `0`(자동 코어 수) 지정 시 GIL 밖에서 병렬 실행 (`abi3` 네이티브 OS 스레드 / `ctypes` 스레드풀 모두 지원) |
| `analyze_streaming(text, callback, *, decompound="none", typo="none") -> None` | 대용량 문서를 ~256 KiB 개행 경계 청크로 분할해 O(1) 추가 메모리로 `callback(tok)` 스트리밍 호출 (`abi3`·`ctypes` 모두 지원) |

| 공통 옵션 | 타입 | 기본값 | 설명 |
| :--- | :--- | :--- | :--- |
| `decompound` | `"none" \| "mixed" \| "discard"` | `"none"` | 복합명사 분해 모드 |
| `typo` | `str \| int` | `"none"` | 런타임 오타 복원 프리셋(`"none"`, `"basic"`, `"colloquial"`, `"full"`), 콤마 조합, 또는 비트마스크 |

### `Token` 필드

| 필드 | 타입 | 설명 |
| :--- | :--- | :--- |
| `form` | `str` | 형태소 표층형 또는 복원된 원형 |
| `pos` | `str` | 세종 44품사 태그 (`NNG`, `VV`, `JKO` 등) |
| `byte_start` | `int` | 원문 UTF-8 바이트 기준 시작 오프셋 (포함) |
| `byte_end` | `int` | 원문 UTF-8 바이트 기준 끝 오프셋 (미포함) |
| `position_increment` | `int` | 검색엔진 토큰 그래프의 이전 토큰 대비 위치 증분 (`0`이면 같은 위치에 겹치는 토큰) |
| `position_length` | `int` | 해당 토큰이 덮는 그래프 위치 길이 (`mixed` 복합명사 원본은 하위 토큰 개수를 덮음) |
| `exact_offset` | `bool` | 원문 슬라이스 `text_bytes[byte_start:byte_end]`와 `form`이 정확히 일치하면 `True`, 원형 복원/축약 전개된 경우 `False` |
| `typo_corrected` | `bool` | 런타임 오타 복원(`typo != "none"`)을 거쳐 복원된 토큰이면 `True` (`BMO_TOKEN_FLAG_TYPO_CORRECTED`) |

### `UserDict(tsv, *, from_text=False, lib=None)`

- `from_text=False` (기본): `tsv`를 파일 경로로 읽어 컴파일
- `from_text=True` 또는 `bytes` 전달: 메모리 문자열/바이트를 직접 컴파일

---

## 4. Java / Kotlin SDK (Maven Central / `bindings/java`)

Java 11 이상(Java 11 / 17 / 21 / 25+ 및 Kotlin JVM 호환)에서 외부 의존성 없이 JNI 네이티브 엔진을 직접 호출합니다. `io.github.tiger3p:bmo-ko:0.1.8`은 4개 플랫폼(`macos-arm64`, `linux-x86_64`, `linux-arm64`, `windows-x86_64`) JNI 바이너리를 JAR 내부에 포함하고, `io.github.tiger3p:bmo-ko-models:0.1.7`을 전이 의존성으로 가져옵니다.

### `BmoAnalyzer`

| 정적 팩토리 / 메서드 | 설명 |
| :--- | :--- |
| `BmoAnalyzer.open()` | 클래스패스의 `bmo-ko-models` 리소스를 캐시 디렉터리에 풀어 `mmap`으로 로드 |
| `BmoAnalyzer.open(BmoUserDict userDict)` | 번들 모델 + 런타임 사용자 사전 로드 |
| `BmoAnalyzer.open(Path modelDir)` | 명시적 모델 디렉터리(`bmo_lex.bin`, `bmo_model.bin`)에서 로드 |
| `BmoAnalyzer.open(Path modelDir, BmoUserDict userDict)` | 명시적 모델 디렉터리 + 런타임 사용자 사전 로드 |
| `analyze(String text)` | 기본 모드(`DecompoundMode.NONE`, `TypoMode.NONE`) 분석 → `List<BmoToken>` |
| `analyze(String text, DecompoundMode decompound)` | 복합명사 분해 모드 지정 분석 |
| `analyze(String text, DecompoundMode decompound, TypoMode typo)` | 복합명사 분해 + 오타 복원 프리셋(`NONE`, `BASIC`, `COLLOQUIAL`, `FULL`) 지정 분석 |
| `analyze(String text, DecompoundMode decompound, int typoMask)` | `TypoMode.FLAG_*` 비트마스크 조합 지정 분석 |
| `analyzeUtf8(byte[] utf8, DecompoundMode decompound, int typoMask)` | UTF-8 바이트 배열 직접 분석 (`String` 재인코딩 생략) |
| `analyzeBatch(List<String> texts, DecompoundMode decompound, TypoMode\|int typo)` | 중간 `byte[][]` 할당 없이 32 MiB 패킹 버퍼에 직접 UTF-8 인코딩해 단일 JNI 왕복 일괄 분석 |
| `analyzeStreaming(String text, DecompoundMode decompound, TypoMode\|int typo, TokenVisitor visitor)` | 대용량 문자열을 통째로 `byte[]` 변환하지 않고 ~256 KiB 청크 단위 인코딩으로 O(1) 추가 메모리 스트리밍 분석 |
| `analyzeStreaming(InputStream utf8In, DecompoundMode decompound, TypoMode\|int typo, TokenVisitor visitor)` | UTF-8 `InputStream`을 256 KiB 고정 버퍼로 직접 읽어 파일 전체를 메모리에 올리지 않는 O(1) 메모리 스트리밍 분석 |
| `close()` | 네이티브 분석기 핸들 및 풀링된 워크스페이스 즉시 해제 (`AutoCloseable`, `ReentrantReadWriteLock`으로 진행 중 분석과 경합 방지) |

- 하나의 `BmoAnalyzer` 인스턴스는 불변이며 플랫폼 스레드와 Java 21+ 가상 스레드(Virtual Thread)에서 안전하게 공유할 수 있습니다. 네이티브 워크스페이스는 유한 오브젝트 풀(`ConcurrentLinkedQueue`)로 재사용되며 `close()` 시 결정적으로 해제됩니다.
- 번들 바이너리·모델 추출 캐시 경로는 기본적으로 OS 계정별 임시 디렉터리(`java.io.tmpdir/bmo-ko-<version>-<user>`)로 격리되며, 추출 시 프로세스 락과 SHA-256 무결성 검증을 수행합니다. `-Dbmo.cache.dir` 시스템 프로퍼티 또는 `BMO_CACHE_DIR` 환경변수로 재지정할 수 있습니다.

### `BmoToken` 접근자

| 메서드 | 반환 타입 | 설명 |
| :--- | :---: | :--- |
| `form()` | `String` | 형태소 표층형 또는 복원된 원형 |
| `pos()` | `String` | 세종 44품사 태그 |
| `byteStart()` / `byteEnd()` | `int` | 원문 UTF-8 바이트 오프셋 (`[byteStart, byteEnd)`) |
| `positionIncrement()` / `positionLength()` | `int` | 검색 토큰 그래프 위치 증분·길이 |
| `isExactOffset()` | `boolean` | 원문 UTF-8 바이트 슬라이스와 `form()` 일치 여부 |
| `isTypoCorrected()` | `boolean` | 런타임 오타 복원을 거친 토큰 여부 |

### `BmoUserDict`

- `BmoUserDict.fromTsvFile(Path tsvPath)` / `BmoUserDict.fromTsvString(String tsvContent)`로 컴파일하며, 이를 참조하는 모든 `BmoAnalyzer`를 닫은 뒤 `close()`를 호출합니다.

---

## 5. Node.js / TypeScript SDK (`bindings/node`)

Node.js 18+, Bun, Deno에서 순수 N-API(v8) 네이티브 애드온과 OS `mmap`으로 동작하며, ESM/CJS 듀얼 모듈과 `.d.ts`/`.d.cts` 타입 정의를 제공합니다.

### `BmoAnalyzer`

| 메서드 / 옵션 | 설명 |
| :--- | :--- |
| `BmoAnalyzer.open(options?)` | `modelDir`, `userDictPath`, `userDictTsv`, `addonPath` 옵션으로 분석기 초기화 (생략 시 `bmo-ko-models` 및 플랫폼별 N-API 패키지 자동 로드) |
| `analyze(text, options?)` | `string \| Buffer` 분석 → `BmoToken[]` (`options`: `{ decompound?: "none" \| "mixed" \| "discard", typo?: "none" \| "basic" \| "colloquial" \| "full" \| string \| number }`) |
| `analyzeBatch(texts, options?)` | 단일 N-API 왕복 일괄 분석 (`Iterable<string \| Buffer>`) → `BmoToken[][]` |
| `analyzeAsync(text, options?)` | libuv 워커풀 논블로킹 비동기 분석 → `Promise<BmoToken[]>` (이벤트 루프 블로킹 없음) |
| `analyzeStreaming(text, [options], visitor)` | 대용량 문서를 256 KiB 청크로 O(1) 메모리 콜백 스트리밍 분석 |
| `close()` / `[Symbol.dispose]()` | 네이티브 워크스페이스·사용자 사전·`mmap` 즉시 해제 (진행 중 `analyzeAsync` 완료 후 지연 해제, 멱등) |

### `BmoToken` 필드

- `form`, `pos`, `byteStart`, `byteEnd`, `positionIncrement`, `positionLength`, `exactOffset`, `typoCorrected`

---

## 6. Rust SDK (`bindings/rust`)

`libbmo` C ABI를 `libloading`으로 동적 로드하고 `memmap2`로 읽기 전용 제로카피 매핑합니다. (`rust-version = "1.75"`, 의존성 2개: `libloading`, `memmap2`)

### 주요 타입 및 메서드

| 타입 / 메서드 | 설명 |
| :--- | :--- |
| `Analyzer::open(model_dir)` | `BMO_LIB_PATH` / OS 사용자 캐시(`default_cache_dir()`) / 표준 경로에서 `libbmo`를 로드하고 모델 `mmap` |
| `Analyzer::open_with_lib_path(model_dir, lib_path)` | 명시적 `libbmo` 경로로 초기화 |
| `Analyzer::compile_user_dict(tsv)` / `with_user_dict(&dict)` | 런타임 사용자 사전 컴파일 및 파생 분석기 생성 (`Arc` 수명 공유) |
| `Analyzer::analyze(text)` / `analyze_with_options(text, opt)` | 유한 워크스페이스 풀(`max(8, 4 * cpus)`)을 사용한 스레드/비동기(Tokio) 안전 분석 |
| `Analyzer::create_workspace()` / `analyze_with_workspace(&mut ws, text, opt)` | 단일 스레드 고성능 루프용 명시적 워크스페이스 재사용 |
| `Analyzer::analyze_borrowed(text, opt, f)` / `analyze_borrowed_with_workspace(&mut ws, text, opt, f)` | 토큰별 `String` 힙 할당 없이 `&str` 대여(`TokenRef<'_>`)로 콜백 전달 (제로-할당 핫패스) |
| `Analyzer::analyze_into(&mut ws, text, opt, &mut out)` | 호출자 `Vec<Token>` 버퍼를 재사용해 결과 채우기 |
| `Analyzer::analyze_batch(texts, opt)` | 단일 워크스페이스 대여로 다건 텍스트 일괄 분석 |
| `default_cache_dir()` | OS 사용자별 격리 캐시 경로(`BMO_CACHE_DIR` → XDG/OS 캐시 경로) 반환 |

---

## 7. C ABI (`include/bmo.h`, `BMO_ABI_VERSION = 1`)

### 핸들 소유권 및 스레드 안전성

| 핸들 | 불변성 / 스레드 안전 | 소유권 및 수명 규칙 |
| :--- | :--- | :--- |
| `bmo_analyzer_t` | 불변 · 멀티스레드 공유 안전 | 호출자가 넘긴 64바이트 정렬 `lex_ptr`, `model_ptr` 버퍼를 제로카피 대여. 파괴(`bmo_analyzer_destroy`) 전까지 버퍼를 유지해야 함 |
| `bmo_user_dict_t` | 불변 · 멀티스레드 공유 안전 | `bmo_user_dict_open_tsv` 호출 직후 원본 TSV 버퍼는 해제 가능. 이를 참조하는 `bmo_analyzer_t`가 모두 파괴된 뒤 `bmo_user_dict_destroy` 호출 |
| `bmo_workspace_t` | 가변 · **스레드별 분리 필수** | 요청/스레드마다 1개 생성해 재사용. `bmo_analyze`가 반환한 `*out_tokens`는 같은 `ws`의 다음 `bmo_analyze` 호출 또는 `bmo_workspace_destroy` 시 무효화 |

### 주요 옵션 (`bmo_options_t`)

`bmo_options_default()`로 초기화한 뒤 필요한 필드만 수정해 `bmo_analyze`에 넘깁니다(`opt == NULL`이면 `BMO_DECOMPOUND_NONE` 기본값 사용).

| 필드 | 타입 | 기본값 | 설명 |
| :--- | :--- | :---: | :--- |
| `decompound_mode` | `uint8_t` | `BMO_DECOMPOUND_NONE` (`0`) | `0`: 유지, `1`: `BMO_DECOMPOUND_MIXED`, `2`: `BMO_DECOMPOUND_DISCARD` |
| `max_depth` | `uint8_t` | `4` | 복합명사 재귀 분해 최대 깊이 |
| `typo_mode` | `uint8_t` | `BMO_TYPO_NONE` (`0`) | `bmo_typo_flag_t` 비트마스크 (`BASIC=1`, `COLLOQUIAL=2`, `CONTINUAL=4`, `LENGTHENING=8`) |
| `min_parent_len` | `uint32_t` | `4` | 분해를 시도할 최소 복합명사 음절 길이 (코드포인트 기준) |
| `max_score_drop` | `float` | `10.0f` | 복합명사 분해 허용 최대 점수 하락폭 |
| `min_avg_edge_score` | `float` | `-4.5f` | 분해된 하위 명사 간선의 최소 평균 점수 |
| `min_1char_nng_log_prior` | `float` | `-1.0f` | 1음절 하위 일반명사(`NNG`) 분해 허용 하한 |

### 상태 코드 (`bmo_status_t`)

| 코드 | 값 | 의미 |
| :--- | :---: | :--- |
| `BMO_OK` | `0` | 성공 |
| `BMO_ERR_INVALID_ARG` | `-1` | `NULL` 포인터 또는 잘못된 옵션 값 |
| `BMO_ERR_OUT_OF_MEMORY` | `-2` | 메모리 할당 실패 |
| `BMO_ERR_INVALID_MAGIC` | `-3` | 사전/모델 파일 매직 바이트 불일치 |
| `BMO_ERR_UNSUPPORTED_VERSION` | `-4` | 지원하지 않는 바이너리 포맷 버전 |
| `BMO_ERR_TRUNCATED_DATA` | `-5` | 손상되거나 잘린 바이너리 버퍼 |
| `BMO_ERR_UNALIGNED_BUFFER` | `-6` | `lex_ptr` 또는 `model_ptr`가 64바이트 정렬되지 않음 |
| `BMO_ERR_INVALID_FORMAT` | `-7` | 바이너리 내부 구조 검증 실패 |
| `BMO_ERR_INVALID_USER_DICT` | `-8` | 사용자 사전 TSV 구문·품사·불규칙 클래스 오류 |
| `BMO_ERR_INPUT_TOO_LARGE` | `-9` | 단일 호출 입력 길이 한도 초과 |
| `BMO_ERR_INTERNAL` | `-10` | 내부 처리 오류 |

---

## 8. Zig C ABI 래퍼 (`bindings/zig/bmo_c.zig`)

`-lbmo`와 `include/` 경로를 링크해 사용하며, C 상태 코드를 Zig 에러셋(`bmo_c.Error`)으로 변환합니다.

- `Analyzer.initFromBytes(lex_bytes: []align(64) const u8, model_bytes: []align(64) const u8) Error!Analyzer`
- `Analyzer.withUserDict(ud: ?*const UserDict) Error!Analyzer`
- `Analyzer.analyze(ws: *Workspace, text: []const u8, mode: DecompoundMode) Error![]const RawToken`
- `Analyzer.analyzeWithTypo(ws: *Workspace, text: []const u8, mode: DecompoundMode, typo_mode: u8) Error![]const RawToken` (`TypoFlag.none` / `basic` / `preset_colloquial` / `preset_full`)
- `RawToken.isTypoCorrected() bool` (`token_flag_typo_corrected`)
- `UserDict.initFromTsv(tsv: []const u8) Error!UserDict`
- `Workspace.init() Error!Workspace`
