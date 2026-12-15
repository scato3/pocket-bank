package com.pocketbank.account.domain;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 대사: 계좌 잔액(accounts.balance)이 원장과, 보류 금액(accounts.held_amount)이 묶인 보류 합계와 어긋난 계좌를 찾는다
// 결과는 로그·알림에 남기므로 계좌번호가 아니라 내부 id 로 돌려준다
// SQL 인 이유: 계정과목표(ledger_accounts)는 엔티티가 없고, 부호 집계(CASE·HAVING)는 SQL 한 문장이 더 읽기 쉽다
@Component
class LedgerReconciliation {

    private final JdbcClient jdbcClient;
    private final DailyClosing dailyClosing;

    LedgerReconciliation(JdbcClient jdbcClient, DailyClosing dailyClosing) {
        this.jdbcClient = jdbcClient;
        this.dailyClosing = dailyClosing;
    }

    // 계좌의 마지막 마감 잔액 + 마지막 마감 뒤 회계일 원장. 원장 전체를 읽지 않는다
    // 마감 잔액은 그날 거래가 있던 계좌만 남는다. 계좌의 마지막 마감 행 뒤로 마감한 날에는 그 계좌 거래가 없었다
    // 함정: 마감 잔액도 lastClosed 까지만 본다. 마감일을 읽은 뒤 다음 날 마감이 커밋되면 그날 원장을 두 번 더해 거짓 경보가 난다
    @Transactional(readOnly = true)
    List<Long> findMismatchedAccountIdsSinceLastClosing() {
        Optional<LocalDate> lastClosed = dailyClosing.lastClosedDate();
        if (lastClosed.isEmpty()) {
            return findMismatchedAccountIds();
        }
        return jdbcClient
                .sql("""
                        SELECT a.id
                          FROM accounts a
                          LEFT JOIN LATERAL (SELECT p.closing_balance
                                               FROM daily_account_balances p
                                              WHERE p.account_id = a.id AND p.business_date <= :lastClosed
                                              ORDER BY p.business_date DESC
                                              LIMIT 1) closed ON TRUE
                          LEFT JOIN (SELECT l.account_id,
                                            SUM(CASE WHEN l.side = la.normal_side THEN l.amount ELSE -l.amount END) AS change
                                       FROM journal_entries e
                                       JOIN journal_lines l ON l.journal_entry_id = e.id
                                       JOIN ledger_accounts la ON la.code = l.ledger_account
                                      WHERE e.accounting_date > :lastClosed AND l.ledger_account = 'CUSTOMER_DEPOSIT'
                                      GROUP BY l.account_id) since ON since.account_id = a.id
                         WHERE a.balance <> COALESCE(closed.closing_balance, 0) + COALESCE(since.change, 0)
                         ORDER BY a.id
                        """)
                .param("lastClosed", lastClosed.get())
                .query(Long.class)
                .list();
    }

    // LEFT JOIN: 원장 줄이 하나도 없는 계좌도 원장 잔액 0 으로 비교한다
    // 계정을 고객예금으로 좁힌다. 계좌를 가리키는 다른 계정(대출 등)이 생기면 그 줄이 섞인다
    @Transactional(readOnly = true)
    List<Long> findMismatchedAccountIds() {
        return jdbcClient.sql("""
                        SELECT a.id
                          FROM accounts a
                          LEFT JOIN journal_lines l
                                 ON l.account_id = a.id AND l.ledger_account = 'CUSTOMER_DEPOSIT'
                          LEFT JOIN ledger_accounts la ON la.code = l.ledger_account
                         GROUP BY a.id
                        HAVING a.balance <> COALESCE(SUM(CASE WHEN l.side = la.normal_side THEN l.amount
                                                               WHEN l.side IS NOT NULL THEN -l.amount
                                                          END), 0)
                         ORDER BY a.id
                        """).query(Long.class).list();
    }

    // 어긋나면 돈이 영원히 묶이거나(해제 누락) 보류 없이 돈이 나간다
    @Transactional(readOnly = true)
    List<Long> findHoldMismatchedAccountIds() {
        return jdbcClient.sql("""
                        SELECT a.id
                          FROM accounts a
                          LEFT JOIN payment_holds h ON h.account_id = a.id AND h.status = 'HELD'
                         GROUP BY a.id
                        HAVING a.held_amount <> COALESCE(SUM(h.amount), 0)
                         ORDER BY a.id
                        """).query(Long.class).list();
    }
}
