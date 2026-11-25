package com.pocketbank;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

// 테스트 트랜잭션 밖에서 커밋된 계좌를 원장과 함께 지운다(공유 컨테이너 규칙). 저장소는 계정계 domain 안이라 SQL 로 지운다
// 외래 키 때문에 줄 → 전표 → 계좌 순서여야 한다. application.yml 의 auto-commit: false 때문에 트랜잭션 밖의 DELETE 는
// 커밋되지 않고 커넥션 반납 때 사라진다(확인: 줄 DELETE 가 2행을 지웠다고 나온 뒤 다음 테스트에서 줄이 그대로 있었다)
// 한계: 전표 단위로 지우므로 이체처럼 한 전표에 여러 계좌가 있으면 상대 계좌의 줄도 함께 지운다
public final class CommittedAccounts {

    private CommittedAccounts() {}

    public static void delete(
            JdbcClient jdbcClient, PlatformTransactionManager transactionManager, String accountNumber) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            List<Long> entryIds = jdbcClient
                    .sql("SELECT DISTINCT journal_entry_id FROM journal_lines WHERE account_id ="
                            + " (SELECT id FROM accounts WHERE account_number = :no)")
                    .param("no", accountNumber)
                    .query(Long.class)
                    .list();
            if (!entryIds.isEmpty()) {
                jdbcClient
                        .sql("DELETE FROM journal_lines WHERE journal_entry_id IN (:ids)")
                        .param("ids", entryIds)
                        .update();
                jdbcClient
                        .sql("DELETE FROM journal_entries WHERE id IN (:ids)")
                        .param("ids", entryIds)
                        .update();
            }
            jdbcClient
                    .sql("DELETE FROM accounts WHERE account_number = :no")
                    .param("no", accountNumber)
                    .update();
        });
    }

    public static long count(JdbcClient jdbcClient, String accountNumber) {
        return jdbcClient
                .sql("SELECT COUNT(*) FROM accounts WHERE account_number = :no")
                .param("no", accountNumber)
                .query(Long.class)
                .single();
    }
}
