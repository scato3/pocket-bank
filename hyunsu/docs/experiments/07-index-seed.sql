-- 레슨 7 ② 인덱스 실험용 데이터. 폐기용 빈 DB 에 V1~V7 만 적용한 직후(Flyway 라면 target=7)에만 실행한다. 운영·테스트 DB 에 쓰지 않는다
-- 빈 DB 여야 전표 id 가 1 부터 n 과 같아 줄이 맞는 전표를 가리킨다
-- 모양
--   계좌 10,000개. 계좌 1 은 거래가 몰리는 계좌(전표의 20%), 나머지는 고르게 나눠 갖는다
--   전표 1,500,000개: 입금 50%·출금 40%·이체 10%(입금·출금은 현금 한 줄 + 고객예금 한 줄, 이체는 고객예금 두 줄)
--   같은 계좌로 가는 이체가 약 45건 섞인다(앱은 거부하는 값. 인덱스 측정에는 영향 없음)
--   줄 id 는 전표 순서대로 붙어, 한 계좌의 줄이 테이블 전체에 흩어진다(실제처럼)
-- 대량 적재라 전표·줄 테이블의 트리거(V4 차대 검사, 외래 키)를 잠시 끈다(superuser 필요). 다시 켜도 기존 행을 다시 검사하지
-- 않으므로 만드는 데이터가 차대·참조를 지켜야 한다(지킨다)

INSERT INTO accounts (account_number, owner_name, balance, status, opened_at)
SELECT '100-' || lpad(i::text, 10, '0'), '고객' || i, 0, 'ACTIVE', timestamptz '2026-01-01'
  FROM generate_series(1, 10000) AS i;

ALTER TABLE journal_entries DISABLE TRIGGER ALL;
ALTER TABLE journal_lines DISABLE TRIGGER ALL;

INSERT INTO journal_entries (entry_type, posted_at)
SELECT CASE WHEN n % 10 = 3 THEN 'TRANSFER' WHEN n % 2 = 0 THEN 'DEPOSIT' ELSE 'WITHDRAWAL' END,
       timestamptz '2026-01-01' + n * interval '10 seconds'
  FROM generate_series(1, 1500000) AS n;

WITH e AS (
    SELECT n,
           CASE WHEN n % 10 = 3 THEN 'TRANSFER' WHEN n % 2 = 0 THEN 'DEPOSIT' ELSE 'WITHDRAWAL' END AS t,
           CASE WHEN n % 5 = 0 THEN 1 ELSE 2 + (n * 7919) % 9999 END AS acct,
           2 + (n * 104729) % 9999 AS other,
           (1 + n % 100) * 1000 AS amt
      FROM generate_series(1::BIGINT, 1500000) AS n
)
INSERT INTO journal_lines (journal_entry_id, ledger_account, account_id, side, amount)
SELECT n,
       CASE
           WHEN t = 'DEPOSIT' AND k = 1 THEN 'CASH'
           WHEN t = 'WITHDRAWAL' AND k = 2 THEN 'CASH'
           ELSE 'CUSTOMER_DEPOSIT'
       END,
       CASE
           WHEN t = 'DEPOSIT' AND k = 1 THEN NULL
           WHEN t = 'WITHDRAWAL' AND k = 2 THEN NULL
           WHEN t = 'TRANSFER' AND k = 2 THEN other
           ELSE acct
       END,
       CASE WHEN k = 1 THEN 'DEBIT' ELSE 'CREDIT' END,
       amt
  FROM e CROSS JOIN (VALUES (1), (2)) AS lines(k)
 ORDER BY n, k;

ALTER TABLE journal_entries ENABLE TRIGGER ALL;
ALTER TABLE journal_lines ENABLE TRIGGER ALL;

VACUUM ANALYZE accounts;
VACUUM ANALYZE journal_entries;
VACUUM ANALYZE journal_lines;
