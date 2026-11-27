# 레슨 8 · 전수 검토 개선 R6b — 원장 저장 호출 횟수 검사를 DB 결과로

- 범위: `AccountServiceTest`의 `verify(journalEntryRepository, never()/times(1)).save(any())` 11곳을 원장에 실제로 남은 줄 수 확인으로 바꿨다
- 상태: 커밋 전
- 파일: 테스트 1개. 운영 코드 변화 없음

---

## 판단 기준 (사용자 지정: 호출 자체가 업무 규칙인 검증은 유지)

| 검사 | 판단 | 이유 |
|---|---|---|
| `verify(…, never()).save(any())` / `times(1)` 11곳 | **DB 결과로** | 지켜야 할 규칙은 "거부되면 원장이 남지 않는다"이지 "save 를 부르지 않는다"가 아니다. 호출 횟수를 세면 저장 방식(저장소 메서드 이름, 한 번에 여러 건 저장 등)만 바뀌어도 깨지고, 반대로 다른 경로로 원장이 써지면 놓친다 |
| `verify(…).save(argThat(scale == 0 && "1000"))` 1곳 | **유지** | DB `NUMERIC(19,0)`은 `1E+3`도 1000으로 저장해 DB 값으로는 구분할 수 없다. 원장 엔티티에 **넘긴 값**이 규칙이다 |
| `@MockitoSpyBean` + `doThrow` 3곳 | **유지** | 원장 저장 실패를 일부러 만드는 도구다(검사가 아니라 실패 주입) |

## 바꾼 방식

- `ledgerLinesOf(accountNumber)`: `entityManager.flush()` 뒤 그 계좌를 가리키는 원장 줄 수를 센다. 고객예금 줄만 계좌를 가리켜 입금·출금 한 건은 계좌당 1줄, 이체는 두 계좌에 1줄씩이다.
  - flush를 하는 이유: 지금은 IDENTITY라 save 때 INSERT가 바로 나가지만, id 전략이 바뀌어 쓰기가 미뤄져도 세도록 한다(처음 주석은 "아직 안 나간 저장을 내보낸다"고 적어 사실과 달랐다. 서브 에이전트 지적으로 고침).
- `allLedgerLines()`: 없는 계좌로 입금·출금하는 테스트는 계좌로 셀 수 없어, 전체 원장 줄 수를 앞뒤로 비교한다. 공유 컨테이너에 다른 클래스가 커밋한 줄이 있어도 앞뒤 차이는 정확하다(테스트는 병렬로 돌지 않는다).

| 전 | 후 |
|---|---|
| `verify(journalEntryRepository, never()).save(any());` | `assertThat(ledgerLinesOf(accountNumber)).isZero();` |
| `verify(journalEntryRepository, times(1)).save(any()); // 입금분만` | `assertThat(ledgerLinesOf(from)).isEqualTo(1L); // 입금분만` + `assertThat(ledgerLinesOf(to)).isZero();` |
| (없는 계좌) `verify(…, never()).save(any());` | `long linesBefore = allLedgerLines();` … `assertThat(allLedgerLines()).isEqualTo(linesBefore);` |

이체 테스트는 받는 계좌에 원장이 없다는 확인도 더했다(전에는 저장 횟수 하나로 둘을 함께 봤다).

## 바꾼 검사가 실제로 잡는지 확인 (일부러 운영 코드를 망가뜨려 봄, 확인 뒤 되돌림)

`AccountService.deposit`을 임시로 "금액 검사보다 먼저 원장을 저장"하게 바꿨다.

| 테스트 | 결과 |
|---|---|
| `거부된_금액이면_원장을_쓰지_않는다` | 실패: expected 0, but was 1 |
| `잔액_한도를_넘는_입금이면_원장을_쓰지_않는다` | 실패: expected 1, but was 2 |
| `해지_계좌로_입금하면_ACCOUNT_CLOSED이고_원장을_쓰지_않는다` | 실패: expected 0, but was 1 |

새 검사가 "거부됐는데 원장이 남는" 버그를 잡는 것을 확인했다. 운영 코드는 원래대로 되돌렸다(diff 없음).

## 검증

- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 223개 통과(수 변화 없음)

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | flush 주석이 IDENTITY의 즉시 INSERT와 맞지 않는다 | 고침 |
| SHOULD IMPROVE | 한 테스트에 `entityManager.flush()`가 도우미와 겹친다 | 지움 |
| ALTERNATIVE | 전체 줄 수를 앞뒤로 보는 이유를 주석으로 | 추가 |
| KEEP | 기대 개수(고객예금 줄만 계좌를 가리킨다), rollback-only 상태의 flush(바꾼 테스트들은 모두 잔액을 바꾸기 전에 예외가 난다), 남긴 `argThat` 검증 | — |

- 함정(서브 에이전트 메모): 보내는 계좌 출금 뒤 받는 계좌 입금에서 실패하는 경로를 **테스트 트랜잭션 안에서** flush하면 줄어든 잔액이 DB에 보인다. 그 경로는 커밋 경로 테스트(`NOT_SUPPORTED`)로만 확인하고 있어 해당하지 않는다.

## 바뀐 파일

```
 M ROADMAP.md
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
?? docs/changes/08-review-fixes-7.md
```

## 남은 작업

R6c 헬퍼·정리 방식 통합 → R6d 파라미터화
