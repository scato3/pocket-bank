package com.pocketbank.account.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 시산표: 계정과목마다 차변 합계·대변 합계·정상 방향 잔액을 내고, 모든 계정의 차변 합계 = 대변 합계인지 본다
// SQL 인 이유: 계정과목표(ledger_accounts)는 엔티티가 없고, 계정별·전표별 집계는 SQL 한 문장이 더 읽기 쉽다
@Component
class TrialBalance {

    private final JdbcClient jdbcClient;
    private final DailyClosing dailyClosing;

    TrialBalance(JdbcClient jdbcClient, DailyClosing dailyClosing) {
        this.jdbcClient = jdbcClient;
        this.dailyClosing = dailyClosing;
    }

    record Row(String ledgerAccount, BigDecimal debit, BigDecimal credit, BigDecimal balance) {}

    record Sheet(List<Row> rows) {

        BigDecimal totalDebit() {
            return rows.stream().map(Row::debit).reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        BigDecimal totalCredit() {
            return rows.stream().map(Row::credit).reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        boolean balanced() {
            return totalDebit().compareTo(totalCredit()) == 0;
        }
    }

    // 계정과목표에서 시작한다. 줄이 없는 계정도 0 으로 나온다
    @Transactional(readOnly = true)
    Sheet compute() {
        return new Sheet(jdbcClient.sql("""
                        SELECT la.code AS ledger_account, t.debit, t.credit,
                               CASE la.normal_side WHEN 'DEBIT' THEN t.debit - t.credit
                                                   ELSE t.credit - t.debit END AS balance
                          FROM ledger_accounts la
                          CROSS JOIN LATERAL (
                                SELECT COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'DEBIT'), 0) AS debit,
                                       COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'CREDIT'), 0) AS credit
                                  FROM journal_lines l
                                 WHERE l.ledger_account = la.code
                          ) t
                         ORDER BY la.code
                        """).query(Row.class).list());
    }

    // 전체 합계가 맞아도 두 전표의 오류가 서로 상쇄될 수 있어, 합계와 상관없이 전표마다 본다
    // 줄이 없는 전표는 차변·대변이 둘 다 0 이라 줄 수도 함께 본다
    @Transactional(readOnly = true)
    List<Long> findUnbalancedEntryIds() {
        return jdbcClient
                .sql(UNBALANCED_ENTRIES.formatted(""))
                .query(Long.class)
                .list();
    }

    // 마지막 마감 뒤 회계일만. 마감한 날은 마감 전에 검사했다. 그 뒤 덧붙은 줄은 전수 검사(findUnbalancedEntryIds)가 잡는다
    // 마감일을 먼저 읽어 값으로 넘긴다. 같은 문장의 하위 쿼리로 두면 플래너가 범위를 몰라 원장 전체를 훑는 계획을 고른다
    @Transactional(readOnly = true)
    List<Long> findUnbalancedEntryIdsSinceLastClosing() {
        return dailyClosing
                .lastClosedDate()
                .map(lastClosed -> jdbcClient
                        .sql(UNBALANCED_ENTRIES.formatted("WHERE e.accounting_date > :date"))
                        .param("date", lastClosed)
                        .query(Long.class)
                        .list())
                .orElseGet(this::findUnbalancedEntryIds);
    }

    // 회계일 하루치. 일 마감 전에 본다
    @Transactional(readOnly = true)
    List<Long> findUnbalancedEntryIds(LocalDate accountingDate) {
        return jdbcClient
                .sql(UNBALANCED_ENTRIES.formatted("WHERE e.accounting_date = :date"))
                .param("date", accountingDate)
                .query(Long.class)
                .list();
    }

    private static final String UNBALANCED_ENTRIES = """
            SELECT e.id
              FROM journal_entries e
              LEFT JOIN journal_lines l ON l.journal_entry_id = e.id
             %s
             GROUP BY e.id
            HAVING COUNT(l.id) = 0
                OR COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'DEBIT'), 0)
                   <> COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'CREDIT'), 0)
             ORDER BY e.id
            """;
}
