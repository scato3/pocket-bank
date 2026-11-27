# 07. 거래 내역 조회 — 오프셋과 커서 페이징

- 진행: ① 계정계 거래 내역 조회, ② 인덱스 비교·조회 성능 실험 완료(커밋 전). ③ HTTP API가 남았다
- 검증: `./gradlew check` 종료 코드 0, 테스트 172개 통과(② V8 적용 후 기준)
- 테스트 코드는 이 문서에 싣지 않는다. 무엇을 확인하는지만 적는다
- 묶음별 diff는 `07-transaction-history-1.md`부터 있다

---

## 1. 한눈에 보기

| 단계 | 변경 | 이유 (한 줄) |
|---|---|---|
| ① | `TransactionHistoryQuery`(QueryDSL): 계좌의 고객예금 원장 줄을 최근 것부터, 줄 id 커서로 한 쪽씩 | 쪽을 넘기는 사이 새 거래가 들어와도 같은 거래가 두 번 보이거나 빠지지 않는다 |
| ② | 인덱스 후보 6개를 줄 300만 건에서 측정 → V8 `(account_id, id DESC) WHERE account_id IS NOT NULL`, 기존 `(account_id)` 삭제 | 몰린 계좌의 거래 내역이 일반 계획에서 437 ms(전부 읽고 정렬) → 0.06 ms. 인덱스는 21 MB → 52 MB로 커진다(같은 속도의 후보 중에서는 가장 작다) |

---

## 2. 파일별 변경

### 2-1. `TransactionPage` — 계정계가 돌려주는 거래 내역 (①)

```java
public record TransactionPage(List<Item> items, Long nextCursor) {
    public record Item(Type type, BigDecimal amount, Instant postedAt) {}
    public enum Type { DEPOSIT, WITHDRAWAL, TRANSFER_IN, TRANSFER_OUT }
}
```

- 원장에서 계좌의 **고객예금 줄 하나가 거래 한 건**이다. 입금은 대변 줄, 출금은 차변 줄, 이체는 보낸 계좌에 차변 줄(`TRANSFER_OUT`)·받은 계좌에 대변 줄(`TRANSFER_IN`)이 하나씩 있다.
- 금액은 원장처럼 항상 양수이고, 들어왔는지 나갔는지는 종류로 나타낸다.
- 원장 엔티티와 내부 id를 싣지 않는다(`AccountResult`와 같은 이유). 다음 쪽 커서(`nextCursor`)는 지금은 줄 id 숫자다. HTTP로 어떤 모양으로 내보낼지는 ③에서 정한다.

### 2-2. `TransactionHistoryQuery` — 오프셋에서 커서로 (①)

**실제 상황:** 고객이 앱에서 거래 내역 첫 쪽(최근 2건: 300원, 200원)을 보는 사이 400원이 입금된다. 그리고 "더 보기"를 누른다.

**오프셋 페이징이면 (재현)**

```sql
... ORDER BY l.id DESC OFFSET 2 LIMIT 2   -- "앞의 2건을 건너뛰고 2건"
```

| 시점 | 최근 순 목록 | 읽은 쪽 |
|---|---|---|
| 첫 쪽 | 300, 200, 100 | 300, 200 |
| 400원 입금 | **400**, 300, 200, 100 | |
| 둘째 쪽(앞 2건 건너뜀) | 400, 300, \|200, 100 | **200**, 100 |

새 거래가 맨 앞에 끼면서 목록이 한 칸씩 밀려, 200원이 두 번 보였다(테스트: `["300", "200", "200", "100"]`). 거래가 지워지는 경우라면 반대로 한 건이 빠진다.

**커서 페이징이면** (QueryDSL)

```java
queryFactory
        .select(line.id, entry.entryType, line.side, line.amount, entry.postedAt)
        .from(line)
        .join(line.journalEntry, entry)
        .where(
                line.accountId.eq(accountId),
                line.ledgerAccount.eq(LedgerAccount.CUSTOMER_DEPOSIT),
                cursor == null ? null : line.id.lt(cursor))   // "첫 쪽 마지막 거래보다 오래된 것부터"
        .orderBy(line.id.desc())
        .limit(size + 1)
        .fetch();
```

실제로 나간 SQL(테스트 로그):

```sql
-- 첫 쪽
... where jle1_0.account_id=? and jle1_0.ledger_account=? order by jle1_0.id desc fetch first ? rows only
-- 다음 쪽
... where jle1_0.account_id=? and jle1_0.ledger_account=? and jle1_0.id<? order by jle1_0.id desc fetch first ? rows only
```

- 몇 건 건너뛸지가 아니라 "어디까지 봤는지(마지막 줄 id)"를 기억한다. 앞에 새 거래가 끼어도 기준이 그대로라 300·200 다음에 100이 나온다.
- **동적 조건:** QueryDSL의 `where`는 `null` 조건을 빼고 SQL을 만든다. 그래서 첫 쪽(커서 없음)은 커서 조건 자체가 없는 SQL이 나간다. 처음 JdbcClient로 쓸 때는 SQL 한 문장으로 두 경우를 다 처리하려고 `:cursor IS NULL OR …`, 그다음 `COALESCE(:cursor, 최댓값)`을 썼는데, 이런 우회가 필요 없어졌다.
- 한 건 더(`size + 1`) 읽어 다음 쪽이 있는지 안다. 그래서 남은 거래가 쪽 크기와 딱 같을 때 빈 쪽을 한 번 더 부르지 않는다.
- 오프셋은 뒤쪽으로 갈수록 건너뛸 행을 모두 읽어야 해서 느려진다. 커서는 인덱스에서 그 위치부터 바로 읽는다(②에서 인덱스를 맞춘다).

**줄 id 순서 = 커밋 순서라는 전제**
- 커서는 "커서보다 작은 id는 이미 다 커밋돼 있다"를 믿는다. 만약 id 99가 id 100보다 늦게 커밋되면, 100까지 읽은 고객은 99를 영영 못 본다.
- 이 프로젝트에서는 같은 계좌의 원장 줄을 넣는 트랜잭션(입금·출금·이체)이 모두 그 계좌 행을 잠근 채로 넣는다(레슨 5·6). 그래서 앞 거래가 커밋해 락을 놓은 뒤에야 다음 거래가 줄을 넣고 id를 받는다. 계좌 하나 안에서는 id 순서가 커밋 순서와 같다.
- 이 전제는 DB가 강제하지 않는다. 계좌 락 없이 원장 줄을 넣는 새 경로(이자 배치, 정정 전표)가 생기거나, id를 미리 블록으로 받아 두는 SEQUENCE 할당으로 바꾸면 깨지고 거래가 조용히 빠진다. 주석에 적어 두었다. 테스트로는 누락을 만들 수 없어서(원장은 추가만 한다) 이 논리로 막는다.
- 화면 시각(`postedAt`)은 서버 `Clock` 값이고 정렬은 id라, 여러 서버의 시계가 어긋나면 화면에서 시각이 살짝 역순으로 보일 수 있다. 순서 자체는 id라 틀리지 않는다.

**없는 계좌:** 먼저 계좌를 찾아 없으면 `ACCOUNT_NOT_FOUND`다. 거래가 없는 계좌는 빈 쪽이다(둘을 구분한다).

**쪽 크기:** 1~100. 0이면 빈 쪽에서 마지막 줄을 꺼내다 실패하고, 음수면 DB가 `LIMIT`을 거부한다. 고객 입력은 ③ 채널계가 먼저 검증하고, 계정계는 서버 불변식으로 한 번 더 막는다(`IllegalArgumentException`).

**종류 변환:** 전표 종류 → 내역 종류를 `default` 없는 enum switch로 바꿔, 전표 종류가 늘면 컴파일 오류로 드러나게 했다.


### 2-3. QueryDSL 도입 (①, 사용자 결정)

처음엔 대사(`LedgerReconciliation`)처럼 `JdbcClient`로 SQL을 직접 썼다. 사용자가 "복잡한 조회는 QueryDSL로"라고 정해 CLAUDE.md 기술 결정에 넣고 바꿨다. 단순 조회는 Spring Data 저장소(쿼리 메서드)로 둔다. 이번에도 계좌 찾기는 `accountRepository.findByAccountNumber`(락 없음), 줄·전표 조인과 커서 조건은 QueryDSL이다.

```kotlin
val querydslVersion = "7.7"
implementation("io.github.openfeign.querydsl:querydsl-jpa:$querydslVersion") {
    exclude(group = "io.projectreactor")
}
annotationProcessor("io.github.openfeign.querydsl:querydsl-apt:$querydslVersion:jpa")
```

- **왜 OpenFeign 포크인가:** 원조 `com.querydsl`은 새 릴리스가 끊겼다고 알려져 있고(확인 안 함), 같은 패키지(`com.querydsl.*`)를 이어서 관리하는 포크가 `io.github.openfeign.querydsl`이다.
- **왜 7.7인가(직접 확인):** Maven Central 기준 7.7은 2026-09-23에 나왔고 Hibernate 7.4.10으로 빌드됐다(우리는 7.4.13, 같은 7.4 줄). 7.8·7.8.2는 2026-11-26에 나와 아직 2주가 안 됐고, 8.0은 알파라 쓰지 않았다.
- **Q 클래스:** 컴파일할 때 엔티티마다 `QAccountEntity`, `QJournalEntryEntity`, `QJournalLineEntity`가 `build/generated/...`에 생긴다. 컬럼을 문자열이 아니라 필드(`line.accountId`)로 써서 이름이 틀리면 컴파일 오류가 난다. 만든 코드라 커버리지 측정에서 뺐다.
- **`JPAQueryFactory`:** 주입받은 `EntityManager`(트랜잭션마다 실제 대상을 찾아 주는 공유 프록시)로 빈마다 하나 만든다.
- **딸려 온 의존성 정리(직접 확인):** `querydsl-core`가 리액티브 조회용으로 `reactor-core`를 운영 클래스패스에 끌고 왔다(`dependencyInsight`). JPA 조회는 쓰지 않아 빼고 테스트가 그대로 통과하는 것을 확인했다. `jakarta.persistence-api`는 `querydsl-apt`가 함께 가져와 따로 적지 않는다.
- **Hibernate 버전 충돌 없음:** `querydsl-jpa`의 Hibernate 의존성은 optional이라 실행은 Boot가 고른 7.4.13을 쓴다.
- **SQL로 남긴 것:** 원장 대사(`LedgerReconciliation`)는 그대로 SQL이다. 계정과목표는 엔티티가 없고, 정상 잔액 방향에 따른 부호 집계(`CASE`·`HAVING`)는 SQL 한 문장이 더 읽기 쉽다. 새 규칙대로 그 이유를 클래스 주석에 적었다.


### 2-4. 인덱스 비교와 조회 성능 실험 (②)

**원칙:** 측정 없이 고르지 않는다. 폐기용 PostgreSQL 18.7(`SELECT version()`으로 확인) 컨테이너에 V1~V7을 그대로 적용하고 데이터를 넣어 측정했고, 끝나고 컨테이너를 지웠다. 데이터 스크립트(`docs/experiments/07-index-seed.sql`)와 조회 측정 스크립트(`07-index-queries.sql`)를 남겼다. 후보 인덱스 DDL, 크기·INSERT 비용, auto 모드, 외래 키·대사·OFFSET 비교 쿼리는 이 절에 적었다.

**데이터** (`07-index-seed.sql`)

| | 수 |
|---|---|
| 계좌 | 10,000 |
| 전표 | 1,500,000 (입금 50%, 출금 40%, 이체 10%) |
| 원장 줄 | 3,000,000 (테이블 234 MB, `pg_relation_size`) |
| 몰린 계좌(계좌 1) | 300,000 줄 |
| 보통 계좌 | 약 135 줄 |
| 현금 줄(`account_id` 없음) | 1,350,000 |

한 계좌의 줄은 전표 순서대로 테이블 전체에 흩어져 있다(실제처럼).

**측정 방법**
- QueryDSL이 실제로 내는 SQL과 바인딩 타입을 Hibernate bind 로그로 확인했다. 첫 쪽 `(account_id BIGINT, ledger_account VARCHAR 'CUSTOMER_DEPOSIT', limit INTEGER)`, 다음 쪽은 여기에 `cursor BIGINT`. 이 모양 그대로 `PREPARE`해 측정했다. **`'CUSTOMER_DEPOSIT'`가 리터럴이 아니라 바인딩 파라미터**라는 점이 부분 인덱스에서 중요하다.
- 쪽 크기 20(`LIMIT 21`). 몰린 계좌·보통 계좌 × 첫 쪽·깊은 쪽(몰린 계좌는 최근 200,000번째 줄 뒤) × custom plan·generic plan(`plan_cache_mode`로 강제).
- `EXPLAIN (ANALYZE, BUFFERS)`: 실행 시간, 버린 행 수(`Rows Removed by Filter`), 정렬 여부, 버퍼 접근량. 한 번 실행해 캐시를 데운 뒤 측정했다.
- 인덱스 크기(`pg_relation_size`, 아래 표의 MB는 10진수), 만드는 시간, INSERT 비용(현금·고객예금 반씩 200,000줄을 트리거를 끈 채 넣고 되돌리기, 5번 중앙값). 노트북 Docker라 시간에는 잡음이 크다(INSERT는 같은 후보도 실행마다 최대 50% 가까이 흔들렸다). 후보 DDL은 `CREATE INDEX exp_idx ON journal_lines …`(표의 정의 그대로)

**후보와 결과** (시간은 ms, 일반 계획(generic) 기준. 사용자 지정 계획(custom) 결과는 아래에 따로)

| 후보 | 크기 | 만들기 | INSERT 20만 줄 | 몰린 계좌 첫 쪽 | 몰린 계좌 깊은 쪽 | 보통 계좌 첫 쪽 |
|---|---|---|---|---|---|---|
| 없음(비교용) | — | — | 747 | | | |
| base `(account_id)` (기존 V3) | 21 MB | 0.8 s | 973 | **437, Sort**, 30만 행 읽음 | **192, Sort** | 0.40, Sort |
| a `(account_id, id DESC)` | 95 MB | 1.2 s | 1,134 | 0.06 | 0.07 | 0.07 |
| b `(account_id, ledger_account, id DESC)` | 152 MB | 2.1 s | 1,278 | 0.06 | 0.06 | 0.07 |
| c 부분 `… WHERE ledger_account = 'CUSTOMER_DEPOSIT'` | 52 MB | 0.6 s | 1,033 | **10**, PK 역순 병렬, 약 6,400행 버림 | 5.3 | **212**, PK 역순 병렬, 약 300만 행 버림(테이블 전체) |
| d 커버링 `(account_id, id DESC) INCLUDE (journal_entry_id, side, amount)` | 176 MB | 1.1 s | 1,423 | 0.06 | 0.06 | 0.07 |
| d2 커버링 + `ledger_account`도 INCLUDE | 233 MB | 2.0 s | 1,346 | 0.06, Index Only | 0.12 | 0.06, Index Only |
| **e 부분 `(account_id, id DESC) WHERE account_id IS NOT NULL`** | **52 MB** | 0.7 s | 997 | **0.06** | **0.07** | **0.07** |

사용자 지정 계획(custom)에서는 c가 0.06~0.08 ms였다(몰린 계좌 깊은 쪽만 PK 역순 + 190행 버림, 나머지는 c 인덱스). base는 custom에서 몰린 계좌를 PK 역순 + 필터(180행 버림)로 읽어 0.07~2 ms, 보통 계좌는 비트맵 + 정렬로 0.2~0.4 ms였다. c의 "버린 행"은 병렬 워커 3개(`loops=3`)에 나온 평균에 3을 곱한 값이다.

**읽는 법**
- **base(기존):** 계좌의 줄을 모두 찾은 뒤 정렬해서 앞 21개를 자른다. 보통 계좌(135줄)는 괜찮지만, 몰린 계좌는 일반 계획에서 30만 줄을 읽고 정렬해 **437 ms**였다. 사용자 지정 계획은 "이 계좌가 전체의 10%"라는 통계를 보고 PK를 역순으로 훑으며 거르는 방법을 골라 빨랐다. 같은 쿼리가 계획에 따라 첫 쪽은 약 200배(437 vs 2.1 ms), 깊은 쪽은 약 2,600배(192 vs 0.07 ms) 차이 났다.
- **a·b·d·e(`account_id` 다음에 `id`):** 인덱스가 이미 계좌별 최근 순이라 21개만 읽고 멈춘다. 정렬이 없고 깊은 쪽도 첫 쪽과 같다(커서 `id < ?`가 인덱스 범위 조건이 된다).
- **b가 a보다 나을 게 없다:** V3 CHECK 때문에 `account_id`가 있는 줄은 모두 `CUSTOMER_DEPOSIT`다. 그래서 a에서 `ledger_account` 필터가 버리는 행이 0이었다. 열 하나를 더 넣어 크기(152 MB)와 INSERT 비용만 늘었다.
- **c(`ledger_account` 부분 인덱스)의 함정:** 쿼리의 `ledger_account = $2`가 바인딩 파라미터라 일반 계획은 "이 쿼리가 늘 `CUSTOMER_DEPOSIT`을 찾는다"를 증명하지 못해 부분 인덱스를 못 쓴다. 그래서 PK를 역순으로 훑으며 걸렀고, 보통 계좌는 테이블 거의 전체(약 300만 행)를 버리며 **212 ms**가 걸렸다.
- **실제로 일반 계획이 쓰이나:** 기본값 `plan_cache_mode = auto`로 같은 준비된 쿼리를 7번 실행해 보니 base·c 모두 사용자 지정 계획을 유지했다(`generic_plans = 0`). pgjdbc는 같은 쿼리를 다섯 번째 실행부터 서버 쪽 준비된 문장으로 쓰고, PostgreSQL은 그 문장에서 사용자 지정 계획을 다섯 번 만든 뒤부터 일반 계획과 비용을 비교한다(연결마다 따로 센다. 이 부분은 측정 안 함). 이번 데이터에서는 바뀌지 않았지만 데이터 분포가 바뀌면 바뀔 수 있다. 그래서 **어느 계획이 골라져도 빠른 인덱스**를 기준으로 했다.
- **커버링(d·d2):** d는 `ledger_account`가 인덱스에 없어 결국 테이블을 읽었다(Index Only가 안 됨). d2는 Index Only Scan(테이블 읽기 0)이 됐다. 버퍼는 몰린 계좌 90 → 88, 보통 계좌 108 → 88(줄 쪽만 보면 24 → 4)로 줄었다. 쪽마다 `journal_entries`에서 21건(전표 종류·시각)을 읽는 조인이 버퍼의 대부분(84)이라 전체로는 아낄 게 적다. 모두 캐시가 따뜻할 때(shared hit) 측정했고, 디스크에서 읽을 때는 측정 안 했다. 그런데 크기는 가장 크다(233 MB). INSERT 비용은 d(1,423)가 가장 컸고 d2(1,346)가 다음이었다.
- **e가 a를 이긴 이유:** a도 현금 줄 135만 개(`account_id` 없음)를 인덱스에 담느라 95 MB였다. 기존 base가 21 MB로 작은 건 단일 열이라 같은 값이 많을 때 B-tree가 중복 키를 하나로 묶어 담기 때문으로 보인다(확인 안 함). `id`가 붙은 복합 인덱스는 키가 모두 달라 묶이지 않는다. `account_id = $1`은 값이 무엇이든 `account_id IS NOT NULL`을 뜻하므로, 이 조건의 부분 인덱스는 일반 계획에서도 쓸 수 있다(c와 다른 점). 결과는 a와 같고 크기는 a의 절반(52 MB), INSERT도 base에 가깝다(현금 줄은 인덱스에 안 들어간다). 다만 지우는 기존 인덱스(21 MB)보다는 2.5배 크다. 속도를 위해 31 MB를 더 쓰는 선택이다.
- **전제:** b와 e의 비교는 V3 CHECK("고객예금 줄에만 계좌가 있다")에 기댄다. 계좌를 가리키는 다른 계정(대출 등)이 생기면 e 안에 다른 계정 줄이 섞여 `ledger_account` 필터가 행을 버리기 시작하므로 다시 측정한다(V8 주석에도 적음).

**기존 인덱스를 지워도 되나 (다른 업무 확인)**
- 기존 `ix_journal_lines_account_id`는 V3에서 "계좌별 거래 내역·대사"용으로 만들었다. 운영 코드에서 `account_id`로 줄을 찾는 곳은 거래 내역 조회와 원장 대사 두 곳이다. e가 앞 열(`account_id`)이 같아 대신할 수 있는지 다른 쓰임을 실행 계획으로 확인했다.
  - 계좌 삭제 때 외래 키 검사(`SELECT 1 … WHERE account_id = $1 FOR KEY SHARE`, 일반 계획): e를 쓴다(`Index Cond: (account_id = $1)`)
  - 원장 대사(`LedgerReconciliation` 쿼리, 계좌 100개): e를 쓴다(`Index Cond: (account_id = a.id)`)
- 그래서 V8에서 새 인덱스를 만들고 기존 단일 인덱스를 지웠다. `journal_entry_id`·`ledger_account` 인덱스는 다른 용도(전표별 줄, 계정과목 외래 키·계정별 합계)라 그대로 둔다.

**오프셋과 커서 (깊은 쪽, 몰린 계좌)**

| | 시간 | 비고 |
|---|---|---|
| `OFFSET 200000 LIMIT 21` | 306 ms(base), 259 ms(e) | 30만 행을 읽고 정렬, 임시 파일 사용 |
| 커서 `id < ? … LIMIT 21` | 0.07 ms | 21행만 읽음 |

**최종(V8 적용 그대로 다시 측정):** 몰린·보통 계좌 × 첫 쪽·깊은 쪽 × custom·generic 8가지 모두 V8 인덱스(또는 몰린 계좌 custom의 깊은 쪽은 PK 역순, 버린 행 190)를 써서 0.06~0.09 ms, 정렬 없음.

**계좌 id를 얻으려고 엔티티 전체를 읽는 부분(ID Projection 검토)**
- `findByAccountNumber`(엔티티 전체)와 `SELECT id`만 읽는 쿼리를 `EXPLAIN (ANALYZE, BUFFERS)`로 비교했다. 둘 다 계좌번호 유니크 인덱스 → 테이블 한 행, 버퍼 3으로 같았다. 유니크 인덱스에 `id`가 없어 `id`만 읽어도 테이블을 읽어야 한다(Index Only 불가).
- DB 쪽 차이가 없어서 저장소 메서드를 따로 만들지 않았다. 자바 쪽 비용(엔티티 한 개 만들기)은 `readOnly` 트랜잭션이라 변경 감지용 사본도 만들지 않아 작다(측정 안 함).

**운영에서 주의할 점**
- V8은 Flyway 트랜잭션 안에서 `CREATE INDEX`를 해서 만드는 동안 `journal_lines` 쓰기가 막힌다(300만 줄에서 0.7 s). 운영 규모라면 `CREATE INDEX CONCURRENTLY`(트랜잭션 밖에서 실행)가 필요하다.
- 측정 중 넣고 되돌리기를 30번 넘게 해서 다른 인덱스가 부풀었다(`pg_size_pretty` 기준 PK 64 MB → 210 MB, 적재 직후와 V8 적용 뒤 조회). 되돌린 행도 인덱스에 흔적이 남고 `VACUUM`이 정리한다. 후보를 차례로 측정했기 때문에, PK를 역순으로 읽는 수치(몰린 계좌 custom 첫 쪽: base 2.1 → a 3.5 → b 7.0 → d 7.6 ms, c generic 10 ms)에는 이 부풀음이 섞였을 수 있다(확인 안 함). 후보 인덱스 자체를 쓰는 수치(0.06~0.07 ms)는 영향이 보이지 않았다.
- `DROP INDEX`(V8 아래쪽)는 테이블에 가장 강한 잠금을 잡아 읽기까지 막는다. 긴 트랜잭션 뒤에서 기다리면 그 뒤의 요청이 모두 줄을 선다. 운영 규모라면 `DROP INDEX CONCURRENTLY`도 함께 쓴다.
- V8은 아직 어느 지속 DB에도 적용된 적이 없어(로컬 개발 DB는 V8 전부터 꺼져 있었다) 커밋 전에 주석을 고쳐도 체크섬 문제가 없다.
- Redis 캐시는 이번 레슨에서 도입하지 않았다. 원장이 추가만 한다는 성질을 이용한 과거 쪽 캐시는 ROADMAP 11d로 미뤘다(사용자 결정).

---

## 3. 재현 → 수정 기록

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| 오프셋 페이징: 첫 쪽을 본 뒤 새 입금이 들어오고 둘째 쪽을 읽자 `["300", "200", "200", "100"]` | 줄 id 커서 페이징 | `["300", "200", "100"]` |
| 기존 `(account_id)` 인덱스: 몰린 계좌(30만 줄) 첫 쪽이 일반 계획에서 437 ms(전부 읽고 정렬) | V8 `(account_id, id DESC) WHERE account_id IS NOT NULL` | 0.06 ms, 정렬 없음 |

---

## 4. 면접 예상 질문

**Q1. 오프셋 페이징과 커서 페이징의 차이는?**
오프셋은 "앞의 N건을 건너뛰고 M건"이라, 쪽을 넘기는 사이 앞에 새 행이 끼면 목록이 밀려 같은 항목이 두 번 보이고, 행이 지워지면 한 건이 빠집니다. 뒤쪽으로 갈수록 건너뛸 행을 모두 읽어 느려집니다. 커서는 "마지막으로 본 항목보다 오래된 것"을 읽어, 앞에 행이 끼어도 기준이 그대로이고 인덱스에서 그 위치부터 바로 읽습니다. 대신 "37쪽으로 바로 가기"는 어렵습니다. 거래 내역처럼 계속 쌓이고 "더 보기"로 넘기는 목록에는 커서가 맞습니다.

**Q2. 커서로 id를 쓸 때 주의할 점은?**
id 순서가 커밋 순서와 같아야 합니다. 시퀀스 번호는 트랜잭션 시작 순으로 받지만 커밋은 늦게 될 수 있어서, 작은 id가 나중에 커밋되면 이미 지나간 커서 뒤로 들어가 영영 안 보입니다. 이 프로젝트는 같은 계좌의 원장 줄을 계좌 행 락을 쥔 채로만 넣어서, 계좌 안에서는 앞 거래가 커밋된 뒤에야 다음 거래가 id를 받습니다.

**Q3. QueryDSL을 쓰는 이유는?**
조회 조건을 문자열이 아니라 코드로 써서, 필드 이름이 틀리면 컴파일 단계에서 잡힙니다. 조건이 있을 때만 붙이는 동적 쿼리도 `where`에 `null`을 넘기면 빠지는 식으로 깔끔하게 씁니다. 이 프로젝트의 거래 내역은 첫 쪽에는 커서 조건이 없고 다음 쪽에만 붙는데, 순수 SQL에서는 `:cursor IS NULL OR …` 같은 우회가 필요했던 것이 QueryDSL에서는 조건 하나로 끝났습니다. 단순 조회는 Spring Data 쿼리 메서드로 두고, 조인·동적 조건이 있는 복잡한 조회에만 씁니다.

**Q4. 거래 내역 조회 인덱스를 어떻게 골랐나요?**
줄 300만 건을 넣은 폐기용 DB에서 후보 6개를 같은 쿼리(QueryDSL이 내는 SQL과 바인딩 타입 그대로)로 측정했습니다. 기존 `(account_id)` 인덱스는 몰린 계좌에서 줄을 모두 읽고 정렬해 437 ms였고, `(account_id, id DESC)`처럼 계좌 다음에 정렬 열을 둔 인덱스는 21행만 읽고 멈춰 0.06 ms였습니다. 그중 현금 줄(계좌 없음)을 뺀 부분 인덱스 `WHERE account_id IS NOT NULL`이 같은 속도에 크기는 절반이라 골랐습니다. 기존 단일 인덱스는 외래 키 검사와 대사도 새 인덱스를 쓰는 것을 확인하고 지웠습니다.

**Q5. 부분 인덱스를 쓸 때 주의할 점은?**
쿼리 조건이 인덱스 조건을 "증명"해야 쓸 수 있습니다. `ledger_account = 'CUSTOMER_DEPOSIT'` 부분 인덱스는, 쿼리에서 그 값이 바인딩 파라미터로 오면 일반 계획(generic plan)이 증명하지 못해 쓰지 못했습니다(212 ms). 반면 `account_id IS NOT NULL` 부분 인덱스는 `account_id = $1`이 값과 상관없이 NOT NULL을 뜻해 일반 계획에서도 썼습니다. 준비된 문장(prepared statement)은 몇 번 실행한 뒤 일반 계획으로 바뀔 수 있으니, 어느 계획에서도 쓰이는 인덱스인지 확인해야 합니다.

**Q6. 커버링 인덱스(INCLUDE)는 언제 효과가 있나요?**
쿼리가 필요로 하는 열을 모두 인덱스에 담아 테이블을 읽지 않을 때(Index Only Scan)입니다. 이 조회는 조인한 전표 테이블에서 종류와 시각을 읽는 비용이 대부분이라, 줄 쪽을 덮어도 전체 버퍼는 몰린 계좌 90 → 88, 보통 계좌 108 → 88 정도만 줄었습니다(캐시가 따뜻한 상태). 대신 인덱스가 가장 컸고(233 MB) 쓰기 비용도 커졌습니다. WHERE에 쓰는 열이 빠지면 아예 Index Only Scan이 안 된다는 것도 확인했습니다.
