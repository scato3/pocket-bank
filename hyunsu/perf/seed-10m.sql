-- 성능 측정용 1천만 전표 시드. 운영 DB 에서 돌리지 않는다(FK 검사를 끄고 인덱스를 지웠다 다시 만든다)
-- 계좌 10만 개, 전표 1천만 건(+ 계좌마다 개설 입금 1건)(입금 40%·출금 30%·당행 이체 30%), 원장 줄 2천만 줄, 최근 365일
-- 전표의 10%는 1번 계좌(법인 같은 거래 많은 계좌)를 건드린다. 나머지 계좌는 평균 약 180줄
\timing on
SET session_replication_role = replica;
SET maintenance_work_mem = '1GB';

CREATE TEMP TABLE dropped_indexes AS
SELECT indexname, indexdef FROM pg_indexes
 WHERE tablename IN ('journal_entries', 'journal_lines')
   AND indexname NOT IN (SELECT conname FROM pg_constraint);
DO $$ DECLARE r record; BEGIN
  FOR r IN SELECT indexname FROM dropped_indexes LOOP EXECUTE 'DROP INDEX ' || r.indexname; END LOOP;
END $$;

CREATE FUNCTION pg_temp.pick(i bigint) RETURNS bigint IMMUTABLE LANGUAGE sql AS $$
  SELECT CASE WHEN (i * 2654435761) % 10 = 0 THEN 1 ELSE 2 + ((i * 2246822519) % 99999) END
$$;

INSERT INTO accounts (id, account_number, owner_id, owner_name, balance, status, opened_at, held_amount)
SELECT a, '110' || lpad(a::text, 9, '0'), md5(a::text)::uuid, '성능' || a, 0, 'ACTIVE', now() - interval '400 days', 0
  FROM generate_series(1, 100000) a;

INSERT INTO journal_entries (id, entry_type, posted_at, status, public_id, accounting_date)
SELECT i,
       CASE WHEN i % 10 < 4 THEN 'DEPOSIT' WHEN i % 10 < 7 THEN 'WITHDRAWAL' ELSE 'TRANSFER' END,
       t,
       'POSTED',
       gen_random_uuid(),
       (t AT TIME ZONE 'Asia/Seoul')::date
  FROM generate_series(1, 10000000) i,
       LATERAL (SELECT now() - (10000000 - i) * interval '3.1536 seconds' AS t) p;

INSERT INTO journal_lines (id, journal_entry_id, ledger_account, account_id, side, amount)
SELECT i * 2 - 1 + k, i,
       CASE WHEN k = 0 THEN (CASE WHEN i % 10 < 4 THEN 'CASH' ELSE 'CUSTOMER_DEPOSIT' END)
            ELSE (CASE WHEN i % 10 BETWEEN 4 AND 6 THEN 'CASH' ELSE 'CUSTOMER_DEPOSIT' END) END,
       CASE WHEN k = 0 THEN (CASE WHEN i % 10 < 4 THEN NULL ELSE pg_temp.pick(i) END)
            ELSE (CASE WHEN i % 10 BETWEEN 4 AND 6 THEN NULL
                       WHEN i % 10 < 4 THEN pg_temp.pick(i)
                       ELSE pg_temp.pick(i * 7 + 3) END) END,
       CASE WHEN k = 0 THEN 'DEBIT' ELSE 'CREDIT' END,
       CASE WHEN i % 10 < 4 THEN 100000 + (i % 400) * 1000 ELSE 1000 + (i % 50) * 1000 END
  FROM generate_series(1, 10000000) i, generate_series(0, 1) k;

-- 이체 받는 계좌가 보낸 계좌와 같으면 다른 계좌로 돌린다
UPDATE journal_lines l SET account_id = CASE WHEN l.account_id = 100000 THEN 2 ELSE l.account_id + 1 END
  FROM journal_lines s
 WHERE s.journal_entry_id = l.journal_entry_id AND s.side = 'DEBIT' AND l.side = 'CREDIT'
   AND l.account_id IS NOT NULL AND s.account_id = l.account_id;

-- 개설 입금: 하루 단위로도 잔액이 음수가 되지 않게 모든 계좌에 첫날보다 하루 앞서 1천만 원을 넣는다
INSERT INTO journal_entries (id, entry_type, posted_at, status, public_id, accounting_date)
SELECT 10000000 + a, 'DEPOSIT', s.t - interval '1 day', 'POSTED', gen_random_uuid(), ((s.t - interval '1 day') AT TIME ZONE 'Asia/Seoul')::date
  FROM generate_series(1, 100000) a, (SELECT MIN(posted_at) AS t FROM journal_entries WHERE id <= 10000000) s;
INSERT INTO journal_lines (id, journal_entry_id, ledger_account, account_id, side, amount)
SELECT 20000000 + a * 2 - 1 + k, 10000000 + a,
       CASE k WHEN 0 THEN 'CASH' ELSE 'CUSTOMER_DEPOSIT' END,
       CASE k WHEN 0 THEN NULL ELSE a END,
       CASE k WHEN 0 THEN 'DEBIT' ELSE 'CREDIT' END,
       10000000
  FROM generate_series(1, 100000) a, generate_series(0, 1) k;

SELECT setval(pg_get_serial_sequence('journal_entries', 'id'), 10100000);
SELECT setval(pg_get_serial_sequence('journal_lines', 'id'), 20200000);
SELECT setval(pg_get_serial_sequence('accounts', 'id'), 100000);

DO $$ DECLARE r record; BEGIN
  FOR r IN SELECT indexdef FROM dropped_indexes LOOP EXECUTE r.indexdef; END LOOP;
END $$;

UPDATE accounts a SET balance = s.balance
  FROM (SELECT account_id,
               SUM(CASE side WHEN 'CREDIT' THEN amount ELSE -amount END) AS balance
          FROM journal_lines WHERE ledger_account = 'CUSTOMER_DEPOSIT' GROUP BY account_id) s
 WHERE s.account_id = a.id;

-- 잔액이 음수가 된 계좌가 있으면 여기서 멈춘다(CHECK 위반)
SET session_replication_role = origin;
VACUUM ANALYZE;
