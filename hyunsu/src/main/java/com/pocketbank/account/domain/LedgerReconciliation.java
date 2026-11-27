package com.pocketbank.account.domain;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 계좌 잔액(accounts.balance)과 원장에서 계산한 잔액을 비교한다. 잔액은 계좌 행에 따로 두므로(레슨 3 원장 정책) 둘이 어긋나면
// 원장 없이 잔액만 바뀌었거나, 잔액 반영 없이 원장만 남은 것이다. 정기 대사(레슨 11)에서 쓸 예정이다
// 고객예금 줄은 모두 계좌를 가리키므로(V3 CHECK) 계좌마다 맞으면 고객예금 계정 전체 잔액 = 계좌 잔액 합계도 맞는다
// QueryDSL 대신 SQL 로 쓴다(CLAUDE.md 조회 규칙의 예외): 계정과목표(ledger_accounts)는 엔티티가 없고, 계좌와 원장 줄은
// 연관관계가 아니라 account_id 값으로 이어지며, 정상 잔액 방향에 따른 부호 집계(CASE·HAVING)는 SQL 한 문장이 더 읽기 쉽다
@Component
class LedgerReconciliation {

    private final JdbcClient jdbcClient;

    LedgerReconciliation(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    // 원장 잔액의 부호 규칙은 V5 의 normal_side 주석 참고
    // LEFT JOIN: 원장 줄이 하나도 없는 계좌도 원장 잔액 0 으로 비교한다
    // 계정을 고객예금으로 좁힌다. 계좌를 가리키는 다른 계정(대출 등)이 생기면 그 줄이 섞인다
    // PostgreSQL 은 기본 키로 묶으면 그 테이블의 다른 컬럼(account_number, balance)도 SELECT·HAVING 에 쓸 수 있다
    @Transactional(readOnly = true)
    List<String> findAccountsWithBalanceMismatch() {
        return jdbcClient.sql("""
                        SELECT a.account_number
                          FROM accounts a
                          LEFT JOIN journal_lines l
                                 ON l.account_id = a.id AND l.ledger_account = 'CUSTOMER_DEPOSIT'
                          LEFT JOIN ledger_accounts la ON la.code = l.ledger_account
                         GROUP BY a.id
                        HAVING a.balance <> COALESCE(SUM(CASE WHEN l.side = la.normal_side THEN l.amount
                                                               WHEN l.side IS NOT NULL THEN -l.amount
                                                          END), 0)
                         ORDER BY a.id
                        """).query(String.class).list();
    }
}
