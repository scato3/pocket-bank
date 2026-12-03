# 레슨 10 · 덜어내기 ⓔ 테스트 반복 정리

- 범위: 반복 코드 전수조사(`10-repetition-survey.md`)의 테스트 항목 1~7. 운영 코드는 바꾸지 않는다
- 상태: 커밋 전
- 사용자 결정: 덜어내기를 끝낸 뒤 테스트 정리를 한 묶음, 한 커밋으로 한다(파일 수 제한의 예외)
- 규모: 테스트 파일 18개 수정, 새 파일 2개. 18 files changed, 417 insertions(+), 609 deletions(-)
- 테스트 코드 diff는 보고서 규칙대로 싣지 않고 표로만 적는다

---

## 공용 helper

| helper | 위치 | 대신하는 것 |
|---|---|---|
| `lastTransactionOf`, `statusOf` | `TestAccounts` | 3개·2개 클래스에 복사돼 있던 같은 SQL |
| `assertViolates(constraint, call)` | `DbConstraintAssertions`(새 파일) | DB 제약 위반 단언 체인 약 25번. 유니크 위반(`DuplicateKeyException`) 3곳과 SQLState 23514 검사는 타입이 더 엄격해 그대로 뒀다 |
| `rejectedWith(ErrorCode...)` | `BusinessErrorAssertions` | 동시 요청 결과의 업무 오류 체인 5번. SQLState 설명(`.as(...)`)은 유지 |
| `open`·`openWith`·`deposit`·`lines` | `AccountFixtures`(새 파일) | 준비 단계의 개설·입금 반복, 동작이 달랐던 `openWith` 두 벌, 두 클래스에 있던 원장 줄 펼치기 |

## 파일별 변경

| 파일 | 변경 |
|---|---|
| `AccountControllerTest` | `assertTransactionResult`가 입금·출금·이체 성공 응답 체인을 대신한다. `transfer(...)` overload가 이체 본문 `Map.of` 14번을 대신한다. `typesOf`·`cancelUri`를 추가했고, 없는 계좌 입금은 `expectDeposit`으로 바꿨다. 잘못된 금액 목록은 `invalidAmounts`/`invalidAmountBodies` 하나로 모았다. 입금 테스트 둘은 하나로 합쳐 `잘못된_입금_금액은_400이고_잔액은_그대로다`로 이름을 바꿨다(케이스 7건은 그대로) |
| `account/domain` 13개 | 복사된 helper를 공용으로 교체했다. 준비 코드는 fixture로, 커밋하는 클래스에는 `openCommitted()`를 뒀다. `saveAndReload`, 기존 `insertDepositEntry`·`setBalance`·`balanceOf`를 재사용했다. `REQUEST` 상수를 쓰고, 로컬 `newKey()`는 `trackedKey()`로 이름을 바꿨다 |
| `JournalTableConstraintTest`, `AccountTableConstraintTest`, `IdempotencyTableTest` | `assertViolates`로 바꿨다. `assertAppendOnly`는 그 위의 한 줄이 됐다. `setStatus(id, status)`가 상태 UPDATE 5번을 대신한다 |

## 검증

- **테스트 수:** 정리 전과 같은 467개, 모두 통과한다
- **`./gradlew check`:** 종료 코드 0
- **서브 에이전트 검증:** 바꾼 곳을 한 덩어리씩 옛 코드와 비교했다.

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 바꾼 체인은 모두 같은 검사였다. 잘못된 금액은 엔드포인트별 (금액 → 코드) 쌍이 하나도 빠지지 않았다. 거래번호는 계좌별 최신으로 바뀌었지만 전역 최신에 기대던 테스트는 없었다 | — |
| SHOULD IMPROVE | `DbTimeoutTest` 준비에서 입금이 실패하면 계좌가 정리 목록에 오르지 않는다 | 개설 → 등록 → 입금 순서로 되돌렸다 |
| SHOULD IMPROVE | `lines()`를 다른 테스트 클래스에서 static import해 테스트끼리 의존한다 | `AccountFixtures`로 옮겼다 |
| SHOULD IMPROVE | `openWith`의 조건(`!= 0`)과 주석이 어긋난다 | `> 0`으로 고쳤다 |
| SHOULD IMPROVE | `AccountFixtures.`/`TestAccounts.`를 붙여 부르는 곳과 static import를 쓰는 곳이 섞여 있다 | 이름이 겹치는 곳이 있어 그대로 둔다 |
| KEEP | 한 번만 쓰이는 helper는 없다. 새 주석은 helper 한 줄 설명과 함정뿐이다 | — |

## 남은 작업

- 레슨 11 전 보완 ③: 동시성 테스트에서 `Thread.sleep(500)`을 제거하고 `pg_stat_activity`·`pg_blocking_pids`로 바꾼다
