# 레슨 8 · 전수 검토 개선 R6d — 테스트 파라미터화와 남은 테스트 정리 (전수 검토 마무리)

- 범위: 전수 검토에서 남은 테스트 정리를 한 묶음으로 끝냈다(사용자 요청: "테스트쪽은 한번에 몰아서 커밋"). 파라미터화, 컨트롤러 테스트 도우미, 동시 실행 도우미 일반화, 몇 가지 단언 정리
- 상태: 커밋 전
- 파일: 테스트만 9개(새 파일 1). 운영 코드 변화 없음
- 테스트 수 223 → 246: 반복문 안의 값들이 각각 별도 테스트 케이스가 됐다(확인 대상은 같거나 늘었다)

---

## 파일별 변경

### `AccountControllerTest`

| 전 | 후 | 이유 |
|---|---|---|
| 테스트 안 `for` 반복 3곳(이름 3개, 숨은 문자 이름 3개, 이체 요청 4개) | `@ParameterizedTest` (`"가".repeat(51)`은 애너테이션 상수가 될 수 없어 `@MethodSource`, 이체 요청은 `%s` 자리에 받는 계좌를 넣는 JSON 템플릿) | 어느 값에서 실패했는지 보인다. 하나가 실패해도 나머지 값이 계속 검사된다 |
| `"{\"amount\": 0}\|INVALID_REQUEST"`를 `split("\\|")`로 나눔 | `@CsvSource(delimiter = '\|')` + `(String body, String code)` | 문자열을 쪼개는 코드 없이 JUnit이 인자로 나눠 준다. CSV 기본 인용 문자가 `'`라 JSON의 `"`와 겹치지 않는다 |
| `expectDeposit`·`expectWithdrawal`·`expectTransfer`·`expectTransactions`·`expectInvalidRequest`가 "요청 → 상태 → code → 본문" 코드를 각자 반복 | 핵심을 `expectResponse` 하나로, 각 이름은 한 줄 래퍼로 남김 | 테스트 본문은 "입금·이체"라는 이름으로 읽히고, 응답 확인 방식은 한 곳에서 바뀐다 |
| 준비 입금 `expectDeposit(acc, "{\"amount\": 1000}", 200, "SUCCESS")` 13곳 | `deposit(acc, "1000")` | 준비 단계와 검사 대상이 구분된다 |
| `openAccount`가 단언 콜백 안에서 목록에 넣고 `getLast()`로 꺼냄 | 응답에서 계좌번호를 읽어 등록하고 돌려줌 | 돌아가는 코드 정리 |

- 검사가 늘어난 곳: 개설 성공에 `code` 확인, "이름이 없으면 400"·"금액이 없거나 0 이하"가 상태만 보던 것을 `INVALID_REQUEST` 코드까지, 잘못된 입금 뒤 잔액 0 확인.
- 확인한 것: `jsonPath(...)` 체인과 `JsonPath.read` 두 방식이 섞여 있다는 지적은 통일하지 않았다(KEEP). 체인은 응답 하나의 여러 필드를 이어서 볼 때, `read`는 꺼낸 값을 다른 단언에 쓸 때로 쓰임이 다르다.

### `AccountEntityTest`

- 금액 거부 반복 3곳 → `@ParameterizedTest` + `@NullSource` + `@ValueSource`. JUnit이 문자열을 `BigDecimal`로 바꿔 넘긴다(null 금액은 `@NullSource`).
- 계좌 준비 `AccountEntity.open("100-0000000001", "홍길동", NOW)` 약 20곳 → `newAccount()`. 개설 규칙 자체를 보는 테스트(이름 검증 등)는 `open`을 그대로 부른다.

### `CursorCodecTest`

- 형식이 틀린 커서·잘못된 키 반복 → `@ParameterizedTest`. 계산하던 값(0바이트 10개의 Base64URL, `"sixteen-byte-key"`의 Base64)은 상수로 적고, 같은 값인지 jshell로 확인했다(`AAAAAAAAAAAAAA`, `c2l4dGVlbi1ieXRlLWtleQ==`).
- 올바른 키로 코덱이 뜨는 경우를 별도 테스트(`키가_올바르면_코덱이_뜬다`)로 나눴다. 전에는 실패 케이스 반복 뒤에 붙어 있었다.

### `JournalEntryRepositoryTest`, `JournalEntryEntityTest`, `JournalCommitTest`

- 같은 `extracting(계정과목, 차대, 계좌 id, 금액)` 체인 3곳 → `lines(entry)`가 `List<Tuple>`을 돌려준다.
- 단언 없는 반복("모든 전표 종류를 DB가 받는다") → `@EnumSource` + `executeUpdate() == 1` 확인. 종류마다 따로 실패한다.
- `JournalEntryEntityTest`의 필드 하나씩 단언 → 같은 파일의 다른 테스트처럼 `extracting` + `tuple`.
- `JournalCommitTest`의 `(SQLException)` 강제 형변환 → `isInstanceOfSatisfying(SQLException.class, …)`. 다른 예외가 오면 `ClassCastException` 대신 읽히는 단언 실패가 된다.

### `GlobalExceptionHandlerTest` → `BusinessExceptionTest`

`BusinessException` 생성자 규칙(5xx 코드로 만들 수 없다) 단위 테스트가 `@WebMvcTest` 클래스 안에 있었다. 웹 컨텍스트가 필요 없어 순수 단위 테스트 클래스로 옮겼다.

### `AccountConcurrencyTest`

양방향 이체 100건 테스트가 `runConcurrently`의 스레드 풀·래치 코드를 다시 짜고 있었다. `runConcurrently(작업 수, 제한 시간, IntConsumer)`로 넓혀 함께 쓴다. 작업이 스레드(8개)보다 많으면 먼저 잡힌 스레드 수만큼만 준비를 기다린다(`min(tasks, REQUESTS)`. 작업 수로 기다리면 나머지 작업이 줄에서 기다려 영영 준비되지 않는다). 제한 시간은 메서드·클래스 `@Timeout`보다 짧다(90초 < 120초, 30초 < 60초).

## 전수 검토의 판단 정정

- `HealthControllerTest`의 `endsWith("Z")`는 "`Instant.parse`가 성공하면 거의 중복"이라는 지적이 있었다. jshell로 확인하니 `Instant.parse("2026-11-27T12:00:00+09:00")`도 성공한다(UTC로 바꿔 읽는다). 그래서 `endsWith("Z")`가 "응답 시각이 UTC"를 확인하는 유일한 줄이다. **그대로 둔다(KEEP).**

## 검증

- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 246개 통과, Spring 컨텍스트 6개 그대로

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 원래 값이 모두 남았다(이름 3·숨은 문자 3·출금 7·이체 5·이체 요청 4, 엔티티 입금 0·-1000·null, 지수 2, 출금 5, 커서 5, 키 3 + 정상 키 1) | — |
| SHOULD IMPROVE | "null 금액은 Map.of로 못 만든다" 주석이 금액이 없는 `expectOpen` 위에 있다 | `expectPost`로 옮김 |
| SHOULD IMPROVE | `runConcurrently` 주석 끝줄이 시그니처를 말로 옮겼다 | 삭제(`min(tasks, REQUESTS)` 이유는 남김) |
| ALTERNATIVE | 상태 전이 테스트 일부가 `newAccount()` 대신 `open`을 직접 부른다 | `newAccount()`로 맞춤 |
| ALTERNATIVE | NUL·줄바꿈이 든 값이 테스트 표시 이름에 그대로 들어간다(보고서 표시 확인 안 함) | 그대로. 불편하면 `name = "[{index}]"` |
| KEEP | `@CsvSource` 인용·공백 처리, 동시 실행 일반화(교착 없음, 시간 제한 안쪽), `"1E+1000000000"`의 `BigDecimal` 변환 비용, 도우미 3단(이름 래퍼 → `expectPost` → `expectResponse`)의 깊이 | — |

## 테스트 변경 요약

```
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountEntityTest.java
 M src/test/java/com/pocketbank/account/domain/JournalCommitTest.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryEntityTest.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryRepositoryTest.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
 M src/test/java/com/pocketbank/channel/api/CursorCodecTest.java
 M src/test/java/com/pocketbank/shared/GlobalExceptionHandlerTest.java
?? src/test/java/com/pocketbank/shared/BusinessExceptionTest.java
```

## 전수 검토 결과 정리 (R1 ~ R7)

| 묶음 | 내용 | 보고서 |
|---|---|---|
| R1 | 계정계 운영 코드: `requireText` 일반화 제거, `lockAccount` 재사용, 계좌번호 서식, `GROUP BY a.id` | `08-review-fixes-1.md` |
| R2 | 채널계·공통: `json` 오버로드, 커서 버전 변수·키 사본 주석(제안을 따져 보고 코드 유지) | `-2` |
| R3 | 계정계 enum과 채널계 응답 enum 분리(명시적 switch, JSON 값 유지) | `-3` |
| R4 | 설정·빌드 정리, `@AutoConfigureTestDatabase` 제거와 Testcontainers 연결 확인 | `-4` |
| R5 | 테스트 공용 컨텍스트(10 → 6) | `-5` |
| R6a | auto-commit에 기대 우연히 통과하던 커밋 경로 테스트 분리 | `-6` |
| R6b | 원장 저장 호출 횟수 검사 → DB 결과 | `-7` |
| R6c | 업무 오류 단언·DB 조회 도우미·커밋 데이터 정리 방식 통합 | `-8`, `-9`, `-10` |
| R6d | 파라미터화와 남은 테스트 정리 | `-11`(이 문서) |
| R7 | 원장 append-only를 레슨 8a로(ROADMAP) | `-1` |

## 남은 작업

레슨 8 ③ 상태 변경 서비스(비관적 락 조회) + 해지·입금 동시 요청 테스트로 돌아간다
