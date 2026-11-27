# 레슨 8 · 전수 검토 개선 R5 — 테스트 공용 컨텍스트 설정

- 범위: 계정계 `@DataJpaTest` 6개 클래스가 공용 구성 `AccountDomainTestConfig` 하나를 쓴다. 내용이 같은 `ClockConfig` 4벌을 지웠다
- 상태: 커밋 전
- 파일: 테스트만 7개(새 구성 1, `@Import` 한 줄과 중첩 Clock 설정을 바꾼 6). 한도를 넘은 이유: 같은 구성을 쓰는 클래스가 모두 같이 바뀌어야 컨텍스트가 하나로 합쳐진다. 운영 코드 변화 없음

---

## 문제

Spring 테스트는 구성(`@Import` 한 설정 클래스, 빈 교체 등)이 같은 클래스끼리만 컨텍스트를 재사용한다. 계정계 테스트 4개가 **내용은 같지만 클래스가 다른** `ClockConfig`(`Clock.systemUTC()`)를 각자 두고 있어, 클래스마다 컨텍스트가 새로 떴다.

## 선택

| 방식 | 판단 |
|---|---|
| 공용 `@TestConfiguration` + 각 클래스 `@Import` 한 줄 (선택) | 상속 없이 구성만 공유한다. 각 클래스의 `@Transactional(NOT_SUPPORTED)`·`@Timeout` 같은 개별 설정이 그대로 보인다 |
| 합성 애너테이션 `@AccountDomainTest` | 클래스당 두 줄을 한 줄로 줄이지만 무엇이 뜨는지 한 번 더 따라가야 한다. 이득이 작아 만들지 않았다(사용자 기준: 과한 테스트 추상화 금지) |
| 공용 부모 클래스(상속) | 사용자 기준에 어긋난다. 필드·`@BeforeEach`까지 물려받아 테스트 사이 결합이 생긴다 |
| `AccountServiceTest`까지 합치기 | 고정 시각 Clock과 `@MockitoSpyBean`이 필요하다. 빈 교체도 캐시 키에 들어가 합쳐도 따로 뜬다. 그대로 둔다 |

- 저장소 테스트 2개(`AccountRepositoryTest`, `JournalEntryRepositoryTest`)도 이 구성을 써서 서비스 빈이 같이 뜬다. 서비스 배선이 깨지면 저장소 테스트도 함께 실패한다. 컨텍스트 하나를 아끼는 대가로 받아들였다(주석에 적음).
- 공유되는 빈은 모두 상태 없는 서비스다. DB는 전부터 static 컨테이너 하나를 모든 클래스가 같이 썼으므로 데이터 간섭 조건은 바뀌지 않는다. 병렬 실행 설정은 없다(서브 에이전트 확인).

## 측정 (`./gradlew test --rerun-tasks`, 각 3회)

| | 전 | 후 |
|---|---|---|
| Spring 컨텍스트 수("Started … in" 로그) | 10 | **6** |
| 전체 시간(벽시계) | 26s / 22s / 22s | 20s / 21s / 20s |
| 테스트 스위트 시간 합 | 18.0s | 16.8s |
| 테스트 | 223 통과 | 223 통과 |

- **컨텍스트 수 감소는 확실하다.** 계정계 컨텍스트 5개(고유 4 + 저장소 둘이 공유하던 1)가 1개가 됐다.
- **시간 감소는 소폭이다.** 첫 컨텍스트만 컨테이너 기동을 포함해 약 4.8초이고, 나머지는 하나에 0.2~0.4초 걸린다. 4개를 줄여 1~2초 정도가 기대값이고 측정과 맞는다. 첫 측정 26초는 워밍업 이상치로 보이며, 그것을 빼면 차이는 실행 간 편차와 비슷하다.
- 그래서 이 묶음의 주된 이득은 속도보다 **같은 설정 4벌 제거**와, 앞으로 계정계 테스트를 더할 때 컨텍스트가 늘지 않는다는 점이다.

남은 6개: `@SpringBootTest` 1(Health·AccountController 공유), `@WebMvcTest` 2, `@JdbcTest` 1(테이블 제약 테스트 2개 공유), 계정계 공용 1, `AccountServiceTest` 1.

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountDomainTestConfig`(새 파일) | Testcontainers, `AccountApi`, `AccountService`, `TransactionHistoryQuery`, `LedgerReconciliation`, `Clock.systemUTC()` |
| `AccountApiTest`, `AccountConcurrencyTest`, `TransactionHistoryQueryTest`, `LedgerReconciliationTest` | `@Import` 목록 → `@Import(AccountDomainTestConfig.class)`, 중첩 `ClockConfig` 삭제 |
| `AccountRepositoryTest`, `JournalEntryRepositoryTest` | `@Import(TestcontainersConfiguration.class)` → `@Import(AccountDomainTestConfig.class)` |

## 검증

- **`./gradlew check`:** 종료 코드 0, 테스트 223개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 공유 빈은 상태가 없고, DB 공유 조건은 전과 같다 | — |
| SHOULD IMPROVE | 주석의 "(10개 → 6개)"는 측정값이라 시간이 지나면 틀린다 | 문서로 옮김 |
| SHOULD IMPROVE | "@Import 목록이 같아야 재사용"은 캐시 키를 좁게 설명한다(빈 교체 등도 포함) | 주석 고침 |
| SHOULD IMPROVE | 저장소 테스트가 서비스 배선에 함께 묶인다는 점을 적을 것 | 주석에 적음 |
| ALTERNATIVE | 더 합칠 곳: `@JdbcTest` 2개는 이미 공유, `AccountServiceTest`는 합쳐도 따로 뜬다 | 없음 |
| KEEP | 합성 애너테이션을 만들지 않은 것 | — |

## 바뀐 파일

```
 M ROADMAP.md
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountRepositoryTest.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryRepositoryTest.java
 M src/test/java/com/pocketbank/account/domain/LedgerReconciliationTest.java
 M src/test/java/com/pocketbank/account/domain/TransactionHistoryQueryTest.java
?? docs/changes/08-review-fixes-5.md
?? src/test/java/com/pocketbank/account/domain/AccountDomainTestConfig.java
```

## 남은 작업

R6 테스트 헬퍼·정리 방식 통합, 호출 횟수 검사 → DB 결과, 파라미터화, auto-commit에 기대 우연히 통과하는 테스트
