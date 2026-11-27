# 레슨 8 · ⑤ 후속: 한도 검사와 전표 기록의 자정 경계

- 범위: 이체에서 거래 시각(`Instant`)을 한 번만 만들어 한도 검사와 전표 기록에 같이 쓴다. `DailyTransferLimit`의 `Clock` 의존성 제거, 합계 `COALESCE`
- 상태: 커밋 전(⑤와 함께 아직 커밋 전)
- 요청: 사용자 검토. "`DailyTransferLimit`은 `LocalDate.now(clock.withZone(BANK_ZONE))`로 집계 날짜를 정하고 `AccountService`는 `Instant.now(clock)`으로 전표 시각을 따로 만든다. 두 호출 사이에 한국 자정을 지나면 한도 검사 날짜와 전표의 집계 날짜가 달라질 수 있다"
- 지킨 것: 락 획득 순서(계좌번호 순), 검사 순서(상태 → 금액 형식·잔액 → 한도), 한도 규칙
- 파일: 운영 2(`AccountService`, `DailyTransferLimit`), 테스트 2(`AccountServiceTest`, 새 `StepClock`)

---

## 문제

```java
// 전: 시계를 두 번 읽는다
dailyTransferLimit.check(sender.getId(), won);              // 안에서 LocalDate.now(clock.withZone(BANK_ZONE))
receiver.deposit(won);
journalEntryRepository.save(JournalEntryEntity.transfer(…, won, Instant.now(clock)));   // 다시 읽음
```

한국 11-17 23:59:59.999에 한도를 검사하고, 전표를 저장하는 순간에는 11-18 00:00이 되면 다음 일이 생긴다.

- 이 이체는 **11-17 한도**로 검사됐는데 전표는 **11-18**로 남는다.
- 그래서 11-18에 처음 보내는 이체가 이 금액까지 합쳐 "오늘 보낸 합계"를 센다. 하루 한도를 이틀에 걸쳐 쓰는 셈이다.

## 재현 (수정 전)

처리 도중 시간이 흐르게 하려고 테스트 시계 `StepClock`을 만들었다. 평소에는 고정 시각을 돌려주고, `thenReturn`으로 넣은 시각이 있으면 읽을 때마다 하나씩 꺼낸다. `AccountServiceTest`의 고정 시계(`Clock.fixed`)를 이것으로 바꿨다(같은 컨텍스트, 테스트마다 `@AfterEach`로 되돌림).

```java
clock.thenReturn(beforeMidnight /* 11-17 23:59:59.999 KST */, midnight /* 11-18 00:00 KST */);
accountService.transfer(from, to, new BigDecimal("5000000"));
```

| 확인 | 수정 전 결과 |
|---|---|
| 500만 원 이체의 전표 시각 | `expected: 2026-11-17T14:59:59.999Z but was: 2026-11-17T15:00:00Z` (검사는 11-17, 기록은 11-18) |
| 이어서 한국 11-18에 100만 원 이체(전표 시각 확인 줄을 잠시 빼고 실행) | `하루 이체 한도를 넘어 이체할 수 없습니다`. 11-17 한도로 검사한 500만 원이 11-18 합계에 들어가 잘못 거부됐다 |

## 수정

```java
// 후: 두 계좌를 잠그고 잔액 차감까지 한 뒤 시각을 한 번만 읽는다
BigDecimal won = sender.withdraw(amount);
Instant postedAt = Instant.now(clock);
dailyTransferLimit.check(sender.getId(), won, postedAt);
receiver.deposit(won);
journalEntryRepository.save(JournalEntryEntity.transfer(sender.getId(), receiver.getId(), won, postedAt));
```

```java
// DailyTransferLimit: Clock 을 받지 않고, 넘겨받은 거래 시각의 한국 날짜로 센다
void check(long senderAccountId, BigDecimal amount, Instant postedAt) {
    ZonedDateTime todayStart = LocalDate.ofInstant(postedAt, BANK_ZONE).atStartOfDay(BANK_ZONE);
    BigDecimal sentToday = queryFactory
            .select(line.amount.sumAggregate().coalesce(BigDecimal.ZERO))   // 줄이 없으면 0
            …
            .fetchOne();
    if (sentToday.add(amount).compareTo(dailyLimit) > 0) { … }               // null 삼항 연산자 제거
}
```

- **한 번만, 락 뒤에 읽는 이유:** 락을 기다리는 시간이 길 수 있다. 락 전에 읽으면 기다리는 사이 자정이 지나도 어제 시각으로 기록된다. 락 뒤 한 번 읽은 값이 "이 거래가 처리된 시각"이다.
- **`Clock` 의존성 제거:** 한도 검사가 스스로 "지금"을 정하지 않는다. 시각을 정하는 곳은 서비스 한 곳이다. 한도 검사는 넘겨받은 시각으로만 날짜를 정해 단위 테스트에서도 시계를 흉내 낼 필요가 없다.
- **`coalesce`:** OpenFeign QueryDSL 7.7에 `NumberExpression.coalesce(T)`가 있고 `NumberExpression<T>`를 돌려준다(javap 확인). 실제 DB에서 동작하는지 확인하려고 `.coalesce(BigDecimal.ZERO)`를 잠시 빼고 돌리니, 이체 이력이 없는 첫 이체마다 `sentToday.add` NPE로 **9개 테스트가 실패**했다(확인 뒤 되돌림). 그래서 Java의 `sentToday == null ? ZERO : sentToday`를 지웠다. 생성된 SQL 문은 로그로 보지 않았다(확인 안 함).

## 수정 후 검증

| 테스트 | 결과 |
|---|---|
| `처리_도중_한국_자정을_넘긴_이체는_한도를_검사한_날짜로_기록된다` | 전표 시각이 11-17 23:59:59.999(한국), 이어지는 11-18 100만 원 이체 성공 |
| `처리_도중_한국_자정을_넘겨도_시작한_날의_한도로_검사한다`(검증에서 추가) | 11-17에 이미 400만 원을 보낸 계좌가 자정 직전에 200만 원을 보내면 11-17 한도로 거부 |

**두 방향 모두 잡는지 확인(일부러 망가뜨려 봄, 확인 뒤 되돌림)**

| 망가뜨린 모양 | 실패한 테스트 |
|---|---|
| 한도 검사가 먼저 시계를 읽고, 전표가 다시 읽는다(수정 전 코드) | 첫째: `expected: …14:59:59.999Z but was: …15:00:00Z` |
| 전표 시각을 먼저 읽고, 한도 검사가 다시 읽는다 | 둘째: 거부돼야 하는 이체가 통과(`Expecting code to raise a throwable`) |

처음에는 첫째 테스트만 있었다. 서브 에이전트가 "순서를 바꿔 두 번 읽는 구현(전표 먼저)은 이 테스트를 통과한다"고 지적해 둘째를 더했다.

- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 274개 통과(⑤ 272 + 2), Spring 컨텍스트 6개 그대로

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 두 락과 잔액 차감 뒤 시각을 한 번만 읽고 한도·전표에 같이 쓴다. 락 순서·검사 순서 그대로. `DailyTransferLimit`에 `Clock`이 없다 | — |
| SHOULD IMPROVE | 첫째 테스트는 "검사 먼저 읽기"만 잡고 "전표 먼저 읽기"는 못 잡는다 | 반대 방향 테스트 추가 |
| SHOULD IMPROVE | 시계 큐의 두 번째 값이 하는 일이 숨어 있다 | 테스트에 한 줄 주석 |
| SHOULD IMPROVE | "Clock이 고정이라 다른 날 이체를 만들 수 없다" 주석, `FixedClockConfig` 이름이 이제 맞지 않다 | 주석 고침, `StepClockConfig`로 |
| ALTERNATIVE | `StepClock.withZone`은 이제 운영 코드가 부르지 않는다 | `Clock`의 추상 메서드라 구현은 필요하다. 주석으로 이유를 적음 |
| KEEP | 이체 안에서 시계를 읽는 곳이 한 곳뿐이다. 입금·출금은 원래 한 번 읽어 전표에 쓴다. `StepClock`은 `AccountServiceTest` 컨텍스트에만 있다 | — |

## 바뀐 파일 (이 후속분)

```
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java   (⑤에서 새로 만든 파일)
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
?? src/test/java/com/pocketbank/account/domain/StepClock.java
?? docs/changes/08-account-status-6.md
```
