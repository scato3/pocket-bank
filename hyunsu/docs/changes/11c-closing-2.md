# 레슨 11c · ② 마감 테이블 (마감 기록, 계정과목별 일계, 계좌별 마감 잔액)

- 범위: 마감 결과를 담을 테이블 세 개(V21). 마감을 실제로 하는 로직과 그 규칙은 ③
- 상태: 커밋
- 사용자 결정(② 설계)
  - 계정과목별 일계는 전일·차변·대변·마감을 모두 저장한다
  - 계좌별 마감 잔액은 마감 잔액만. 그날 거래가 있던 계좌만 넣고, 전일 잔액은 그 계좌의 이전 마감 행에서 읽는다
  - 앱 계정 권한은 SELECT·INSERT만
- 사용자 결정(DB 트리거를 두지 않는다): 처음에는 산식 트리거, 지난 영업일만 마감 트리거, 추가 전용 트리거를 함께 만들었다. 사용자가 차례로 물었다
  - "권한으로 막을 수 있는데 왜 또 트리거?" → 추가 전용 트리거는 앱에 대해서 권한과 완전히 겹치고, 더 막는 건 소유자 계정뿐이다
  - "코드를 잘못 짰으면 테스트와 DB 제약도 같이 틀리지 않나?" → 규칙을 잘못 이해한 실수는 어느 쪽도 못 잡는다. 잡는 건 옮기다 생긴 실수뿐이다
  - "앱 밖 SQL이 왜 들어와?" → 이 프로젝트에는 그런 경로가 없다. "운영자 SQL을 막는다"는 가정이었다
  - "정말 지워야 하면 쿼리를 쳐야 하는데 매번 막히고, 운영자가 지울 수 있다면 트리거도 지우면 끝 아니냐" → 모든 트리거를 지우기로 결정
  - 기준: 업무 규칙(마감 날짜, 산식, 상태 전이, 회계일)은 엔티티·서비스와 테스트가 지킨다. DB에는 동시 요청 경합을 막는 선언형 제약(PK·FK·UNIQUE·CHECK·NOT NULL)과 앱 계정 권한만 둔다
  - V21에는 트리거를 두지 않는다. 이미 적용된 원장 트리거(V4·V10·V20)는 다음 묶음에서 V22로 지운다

---

## 무엇을 막나

예: 12/4(금) 마감. 고객예금 전일 100만 · 차변(출금) 30만 · 대변(입금) 50만 → 마감 120만.

| 상황 | 없을 때 | 지금 |
|---|---|---|
| 마감 작업이 두 서버에서 동시에 돌아 같은 날을 두 번 마감 | "마감 있나?" 조회와 INSERT 사이 틈으로 둘 다 들어가 일계가 두 벌 생긴다 | `pk_daily_closings`로 두 번째가 실패 |
| 마감 기록 없이 일계·계좌 잔액만 넣음 | 어느 마감의 숫자인지 모른다 | 외래 키(`fk_daily_*_closing`)로 거부 |
| 앱이 마감한 날의 숫자를 고치거나 지움 | 이미 낸 보고와 장부가 달라진다 | 앱 계정에 UPDATE·DELETE·TRUNCATE 권한이 없다 |
| 현재 영업일을 마감, 마감 잔액 계산 오류 | — | ③ 마감 서비스와 테스트가 지킨다 |

## 운영 코드 diff

`V21`은 새 파일이다.

```diff
new file
--- /dev/null
+++ b/hyunsu/src/main/resources/db/migration/V21__create_daily_closing.sql
@@ -0,0 +1,40 @@
+-- 일 마감. 영업일 하나에 한 행이고, 그날의 일계와 계좌 마감 잔액이 이 행을 가리킨다
+CREATE TABLE daily_closings (
+    business_date DATE        NOT NULL,
+    closed_at     TIMESTAMPTZ NOT NULL,
+
+    CONSTRAINT pk_daily_closings PRIMARY KEY (business_date)
+);
+
+-- 계정과목별 일계. 잔액은 정상 방향 기준이다(ledger_accounts.normal_side)
+CREATE TABLE daily_ledger_balances (
+    business_date   DATE           NOT NULL,
+    ledger_account  VARCHAR(30)    NOT NULL,
+    opening_balance NUMERIC(19, 0) NOT NULL,
+    debit_total     NUMERIC(19, 0) NOT NULL,
+    credit_total    NUMERIC(19, 0) NOT NULL,
+    closing_balance NUMERIC(19, 0) NOT NULL,
+
+    CONSTRAINT pk_daily_ledger_balances PRIMARY KEY (business_date, ledger_account),
+    CONSTRAINT fk_daily_ledger_balances_closing FOREIGN KEY (business_date) REFERENCES daily_closings (business_date),
+    CONSTRAINT fk_daily_ledger_balances_ledger_account FOREIGN KEY (ledger_account) REFERENCES ledger_accounts (code),
+    CONSTRAINT ck_daily_ledger_balances_totals_non_negative CHECK (debit_total >= 0 AND credit_total >= 0)
+);
+
+-- 계좌별 마감 잔액. 그날 거래가 있던 계좌만 넣는다
+CREATE TABLE daily_account_balances (
+    business_date   DATE           NOT NULL,
+    account_id      BIGINT         NOT NULL,
+    closing_balance NUMERIC(19, 0) NOT NULL,
+
+    CONSTRAINT pk_daily_account_balances PRIMARY KEY (business_date, account_id),
+    CONSTRAINT fk_daily_account_balances_closing FOREIGN KEY (business_date) REFERENCES daily_closings (business_date),
+    CONSTRAINT fk_daily_account_balances_account FOREIGN KEY (account_id) REFERENCES accounts (id),
+    CONSTRAINT ck_daily_account_balances_closing_non_negative CHECK (closing_balance >= 0)
+);
+
+-- 거래가 뜸한 계좌의 전일 잔액은 며칠 전 행이라, 계좌의 마지막 마감 잔액을 찾는 데 쓴다
+CREATE INDEX ix_daily_account_balances_account ON daily_account_balances (account_id, business_date);
+
+-- 앱 계정은 넣기만 한다
+GRANT SELECT, INSERT ON daily_closings, daily_ledger_balances, daily_account_balances TO pocketbank_app;
```

- 마감 기록(`daily_closings`)을 부모로 두고 두 자식이 외래 키로 가리킨다. ③은 헤더와 자식을 한 트랜잭션에 넣는다
- 계정과목 잔액에는 음수 CHECK를 두지 않는다(차감 계정 같은 경우). 계좌 마감 잔액은 V1 잔액처럼 `>= 0`
- 인덱스: 두 자식의 `business_date` 외래 키는 PK 앞 열이 받친다. `ix_daily_account_balances_account (account_id, business_date)`는 계좌 외래 키와 "계좌의 마지막 마감 잔액" 조회를 함께 받친다. 계정과목은 몇 개뿐이라 ③에서 매일 전부 쓰면(거래 없는 계정도 0 증감) 전날 행을 PK로 읽어 따로 인덱스가 필요 없다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `DailyClosingTableTest` (새 파일) | 마감 기록·일계·계좌 잔액을 넣을 수 있음. 합계 음수, 계좌 잔액 음수 거부. 마감 기록 없는 날의 일계·계좌 잔액은 외래 키로 거부. 같은 날 두 번 마감 거부. 없는 계정과목은 외래 키로 거부. 앱 계정 권한(SELECT·INSERT만) |

## 재현 → 수정

| 테스트 | 수정 전 | 수정 후 |
|---|---|---|
| `DailyClosingTableTest` 전체 | 실패(테이블 없음) | 통과 |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 515개 통과
- 서브 에이전트 리뷰(읽기 전용, 트리거가 있던 판에 대해)
  - MUST FIX: 없음
  - SHOULD IMPROVE: 현재 영업일·미래도 마감할 수 있다, TRUNCATE 테스트 거짓 통과, NULL 통과 분기 테스트 없음, V10과 같은 주석 → 앞의 셋은 트리거를 모두 지우며 사라짐. "없는 계정과목은 외래 키가 거부" 테스트는 남김
  - DEFER(③에서 챙길 것)
    - 현재 영업일은 마감하지 않는다(지난 영업일만), 마감 = 전일 ± 증감, 전일 잔액이 전날 마감과 이어진다, 합계가 원장과 맞는다 → ③ 서비스 테스트로
    - 커밋하는 마감 테스트가 생기면 `TestAccounts`가 계좌보다 `daily_account_balances`를 먼저 지워야 한다. 공유 컨테이너에 남는 마감 날짜 정리도 정한다
    - 마감 기록과 그날 잔액 행은 한 트랜잭션에 넣는다
  - KEEP: `NUMERIC(19, 0)`(V1·V3과 같음), 이름 규칙(`pk_`·`fk_`·`ck_`·`ix_`), `closed_at`에 기본값 없음(앱이 Clock으로), 인덱스 구성

## 바뀐 파일

- `src/main/resources/db/migration/V21__create_daily_closing.sql` (새 파일)
- `src/test/java/com/pocketbank/account/DailyClosingTableTest.java` (새 파일)
- `docs/changes/11c-closing-2.md`, `ROADMAP.md`

## 남은 작업

- 다음 묶음: 원장 트리거 지우기(V22: V4 차대, V10 추가 전용, V20 회계일 트리거·함수 DROP)와 그 트리거를 확인하던 테스트 정리. 규칙이 엔티티·서비스에 있는지 함께 확인
- ③ 마감 로직: 전환 직후 지난 영업일 마감, 마감 전 시산표 확인(안 맞으면 마감하지 않고 ERROR), 마감 없는 지난 영업일 따라잡기, 위 DEFER
- 11b에서 미룬 취소 기간(당일만)을 회계일 기준으로 바꿀지
