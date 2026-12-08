package com.pocketbank.account.domain;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 대사: 계좌 잔액(accounts.balance)이 원장과, 보류 금액(accounts.held_amount)이 결과를 기다리는 송금과 어긋난 계좌를 찾는다
// 결과는 로그·알림에 남기므로 계좌번호가 아니라 내부 id 로 돌려준다
// SQL 인 이유: 계정과목표(ledger_accounts)는 엔티티가 없고, 부호 집계(CASE·HAVING)는 SQL 한 문장이 더 읽기 쉽다
@Component
class LedgerReconciliation {

    private final JdbcClient jdbcClient;

    LedgerReconciliation(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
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

    // 보류는 PENDING·UNKNOWN·MANUAL_REVIEW 송금이 묶은 돈이다. 어긋나면 돈이 영원히 묶이거나(해제 누락) 보류 없이 송금이 나간다
    @Transactional(readOnly = true)
    List<Long> findHoldMismatchedAccountIds() {
        return jdbcClient.sql("""
                        SELECT a.id
                          FROM accounts a
                          LEFT JOIN interbank_transfers t
                                 ON t.account_id = a.id AND t.status IN ('PENDING', 'UNKNOWN', 'MANUAL_REVIEW')
                         GROUP BY a.id
                        HAVING a.held_amount <> COALESCE(SUM(t.amount), 0)
                         ORDER BY a.id
                        """).query(Long.class).list();
    }
}
