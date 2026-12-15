package com.pocketbank.account.domain;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 일 마감: 지난 회계일 하루의 계정과목별 일계와 계좌별 마감 잔액을 남긴다
// SQL 인 이유: 마감 테이블·계정과목표는 엔티티가 없고, 전날 마감 + 그날 원장 집계를 INSERT … SELECT 한 문장으로 넣는다
// 함정: 날짜 순서대로 마감한다. 앞날이 비면 전일 잔액이 틀린다
@Component
class DailyClosing {

    private final JdbcClient jdbcClient;
    private final Clock clock;

    DailyClosing(JdbcClient jdbcClient, Clock clock) {
        this.jdbcClient = jdbcClient;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    Optional<LocalDate> lastClosedDate() {
        return jdbcClient
                .sql("SELECT business_date FROM daily_closings ORDER BY business_date DESC LIMIT 1")
                .query(LocalDate.class)
                .optional();
    }

    // 마지막 마감 다음 날부터 현재 영업일 전날까지의 영업일과 전표가 있는 날(소급한 주말 회계일). 처음이면 가장 이른 회계일부터
    @Transactional(readOnly = true)
    List<LocalDate> findDatesToClose() {
        return jdbcClient.sql("""
                        SELECT d
                          FROM (SELECT COALESCE((SELECT MAX(business_date) + 1 FROM daily_closings),
                                                (SELECT MIN(accounting_date) FROM journal_entries)) AS first_date,
                                       (SELECT business_date - 1 FROM business_day) AS last_date) AS bounds
                          CROSS JOIN LATERAL (SELECT bounds.first_date + i AS d
                                                FROM generate_series(0, bounds.last_date - bounds.first_date) AS i) AS days
                         WHERE (EXTRACT(ISODOW FROM d) < 6 AND d NOT IN (SELECT holiday_date FROM holidays))
                            OR EXISTS (SELECT 1 FROM journal_entries e WHERE e.accounting_date = d)
                         ORDER BY d
                        """).query(LocalDate.class).list();
    }

    // 마감 기록과 두 집계를 한 트랜잭션에 넣는다. 이미 마감한 날이면 PK 위반으로 전부 롤백된다
    // 부르기 전에 TrialBalance.findUnbalancedEntryIds(date) 가 비어 있는지 본다
    // 전일 잔액은 date 이전의 마지막 마감 행이다. 거래가 뜸한 계좌는 며칠 전 행이고, 없으면 0
    @Transactional
    void close(LocalDate date) {
        jdbcClient
                .sql("INSERT INTO daily_closings (business_date, closed_at) VALUES (:date, :closedAt)")
                .param("date", date)
                .param("closedAt", Timestamp.from(clock.instant()))
                .update();
        // 그날 줄을 계정과목별로 한 번 모은 뒤 계정과목표에 붙인다. 줄이 없는 계정도 증감 0 으로 남아 다음 날 전일 잔액이 된다
        jdbcClient.sql("""
                        INSERT INTO daily_ledger_balances
                               (business_date, ledger_account, opening_balance, debit_total, credit_total, closing_balance)
                        WITH day AS (
                                SELECT l.ledger_account,
                                       SUM(l.amount) FILTER (WHERE l.side = 'DEBIT') AS debit,
                                       SUM(l.amount) FILTER (WHERE l.side = 'CREDIT') AS credit
                                  FROM journal_entries e
                                  JOIN journal_lines l ON l.journal_entry_id = e.id
                                 WHERE e.accounting_date = :date
                                 GROUP BY l.ledger_account)
                        SELECT :date, la.code, t.opening, t.debit, t.credit,
                               t.opening + CASE la.normal_side WHEN 'DEBIT' THEN t.debit - t.credit
                                                               ELSE t.credit - t.debit END
                          FROM ledger_accounts la
                          LEFT JOIN day ON day.ledger_account = la.code
                          CROSS JOIN LATERAL (
                                SELECT COALESCE(day.debit, 0) AS debit,
                                       COALESCE(day.credit, 0) AS credit,
                                       COALESCE((SELECT p.closing_balance
                                                   FROM daily_ledger_balances p
                                                  WHERE p.ledger_account = la.code AND p.business_date < :date
                                                  ORDER BY p.business_date DESC
                                                  LIMIT 1), 0) AS opening
                          ) t
                        """).param("date", date).update();
        // 고객예금 줄의 정상 방향 증감. 계좌를 가리키는 다른 계정(대출 등)이 생기면 그 줄은 따로 센다
        jdbcClient.sql("""
                        INSERT INTO daily_account_balances (business_date, account_id, closing_balance)
                        SELECT :date, c.account_id,
                               COALESCE((SELECT p.closing_balance
                                           FROM daily_account_balances p
                                          WHERE p.account_id = c.account_id AND p.business_date < :date
                                          ORDER BY p.business_date DESC
                                          LIMIT 1), 0) + c.change
                          FROM (SELECT l.account_id,
                                       SUM(CASE WHEN l.side = la.normal_side THEN l.amount ELSE -l.amount END) AS change
                                  FROM journal_entries e
                                  JOIN journal_lines l ON l.journal_entry_id = e.id
                                  JOIN ledger_accounts la ON la.code = l.ledger_account
                                 WHERE e.accounting_date = :date AND l.ledger_account = 'CUSTOMER_DEPOSIT'
                                 GROUP BY l.account_id) c
                        """).param("date", date).update();
    }
}
