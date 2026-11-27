# 레슨 8 · 전수 검토 개선 R6c-1 — 업무 오류 단언 하나로

- 범위: "이 호출이 `BusinessException`을 던지고 오류 코드가 X다"를 확인하는 코드를 공용 `BusinessErrorAssertions.assertRejected` 하나로 모았다
- 상태: 커밋 전
- 파일: 테스트만 5개(새 도우미 1, 바꾼 4). 운영 코드 변화 없음
- R6c를 둘로 나눴다: R6c-1(이번, 단언) → R6c-2(DB 조회 도우미와 커밋 데이터 정리 방식)

---

## 문제

같은 확인이 세 가지 모양으로 흩어져 있었다.

| 위치 | 모양 |
|---|---|
| `AccountEntityTest`, `AccountServiceTest` | 클래스마다 똑같은 `private static assertRejected` |
| `AccountServiceTest` 10곳, `TransactionHistoryQueryTest` 1곳 | 같은 파일에 도우미가 있는데도 `assertThatThrownBy(…).isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode()).isEqualTo(…))`를 직접 씀 |
| `CursorCodecTest.assertInvalid` | 같은 내용을 `INVALID_CURSOR`로 고정해 다시 씀 |

## 선택

| 방식 | 판단 |
|---|---|
| 공용 정적 메서드 `assertRejected(call, ErrorCode)` (선택) | 한 줄이고 "오류 코드를 본다"는 뜻이 이름에 드러난다. 상속 없이 정적 import 하나 |
| AssertJ를 매번 직접 쓰기 `assertThatExceptionOfType(…).isThrownBy(…).extracting(BusinessException::errorCode).isEqualTo(…)` | 도우미가 필요 없지만 매번 세 줄이고, 지금처럼 모양이 다시 갈라지기 쉽다. 도우미 안에서는 이 관용구를 쓴다 |
| AssertJ 사용자 정의 `Assert` 클래스(`assertThat(e).hasErrorCode(…)`) | 확인 하나에 클래스·제네릭이 과하다 |

- 도우미는 `BusinessException`·`ErrorCode`가 사는 `shared` 패키지(테스트 쪽)에 뒀다.
- 각 클래스의 업무 이름이 붙은 얇은 도우미(`CursorCodecTest.assertInvalid`, `AccountEntityTest.assertRejectedName`)는 남기고 안만 공용 도우미를 부르게 했다. 테스트 본문에서 "잘못된 커서", "잘못된 이름"이라는 뜻이 그대로 읽힌다.

```java
// 전 (AccountServiceTest)
assertThatThrownBy(() -> accountService.deposit(accountNumber, new BigDecimal("100.5")))
        .isInstanceOfSatisfying(
                BusinessException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_AMOUNT));
// 후
assertRejected(() -> accountService.deposit(accountNumber, new BigDecimal("100.5")), ErrorCode.INVALID_AMOUNT);
```

## 검증

- 정규식으로 바꾼 뒤 spotless로 정렬했다. 첫 시도는 정규식이 문장 여러 개에 걸쳐 맞아(`assertThatThrownBy(… IllegalStateException)`부터 다음 단언까지) 두 곳을 망가뜨려 컴파일 오류가 났다. 파일을 git에서 되돌리고 `;`를 넘지 않게 고쳐 다시 바꿨다.
- 실패 메시지 확인: 한 테스트의 기대 코드를 일부러 틀리게 바꿔 돌리면 `expected: INVALID_AMOUNT but was: INVALID_OWNER_NAME`로 실패한다(확인 뒤 되돌림).
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 223개 통과(수 변화 없음)
- `src/test`에 `BusinessException.class`를 직접 쓰는 곳은 이제 공용 도우미뿐이다.

**검토 결과** (서브 에이전트)

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 바꾼 12곳(인라인 11 + `assertInvalid`)의 호출과 오류 코드가 원본과 같고 빠지거나 합쳐진 문장이 없다 | — |
| SHOULD IMPROVE | 도우미 주석의 "각자 쓰던 것을 모았다"는 작업 이력이다 | 이유("클라이언트도 이 코드로 분기한다")만 남김 |
| KEEP | 남은 `assertThatThrownBy`는 모두 업무 오류가 아닌 예외(NPE·IAE·ISE) 확인이다. 쓰지 않는 import 없음 | — |

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `shared/BusinessErrorAssertions`(새 파일) | `assertRejected(ThrowingCallable, ErrorCode)` |
| `AccountEntityTest` | 자체 `assertRejected` 삭제, 공용 사용 |
| `AccountServiceTest` | 자체 `assertRejected` 삭제, 직접 쓰던 10곳을 공용으로 |
| `TransactionHistoryQueryTest` | 직접 쓰던 1곳을 공용으로 |
| `CursorCodecTest` | `assertInvalid`의 안을 공용으로 |

## 바뀐 파일

```
 M ROADMAP.md
 M src/test/java/com/pocketbank/account/domain/AccountEntityTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
 M src/test/java/com/pocketbank/account/domain/TransactionHistoryQueryTest.java
 M src/test/java/com/pocketbank/channel/api/CursorCodecTest.java
?? docs/changes/08-review-fixes-8.md
?? src/test/java/com/pocketbank/shared/BusinessErrorAssertions.java
```

## 남은 작업

R6c-2 DB 조회 도우미 통합과 커밋 데이터 정리 방식 통일 → R6d 파라미터화
