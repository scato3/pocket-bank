package com.pocketbank;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

// 테스트용 계좌·원장 SQL 조회·정리. 엔티티가 계정계 domain 안이라 다른 패키지 테스트도 쓰게 SQL 로 둔다
// 공유 컨테이너라 커밋된 계좌는 원장과 함께 직접 지운다. 앱 계정은 삭제 권한이 없어 소유자 접속으로 지운다
// 전표 단위로 지우므로 이체처럼 한 전표에 여러 계좌가 있으면 상대 계좌의 줄도 함께 지워진다
public final class TestAccounts {

    private TestAccounts() {}

    public static void delete(String accountNumber) {
        DataSource owner = TestcontainersConfiguration.ownerDataSource();
        JdbcClient jdbcClient = JdbcClient.create(owner);
        new TransactionTemplate(new DataSourceTransactionManager(owner)).executeWithoutResult(status -> {
            List<Long> entryIds = jdbcClient
                    .sql("SELECT DISTINCT journal_entry_id FROM journal_lines WHERE account_id ="
                            + " (SELECT id FROM accounts WHERE account_number = :no)")
                    .param("no", accountNumber)
                    .query(Long.class)
                    .list();
            // 멱등 기록은 전표보다 먼저 지운다. 전표 번호를 서브쿼리로 찾아서, 늦게 지우면 못 찾고 기록이 조용히 남는다
            jdbcClient
                    .sql(
                            "DELETE FROM idempotency_records WHERE account_number = :no"
                                    + " OR transaction_id IN (SELECT public_id FROM journal_entries WHERE id IN (:ids))"
                                    + " OR original_transaction_id IN (SELECT public_id FROM journal_entries WHERE id IN (:ids))")
                    .param("no", accountNumber)
                    .param("ids", entryIds.isEmpty() ? List.of(-1L) : entryIds)
                    .update();
            // 타행 송금 건은 계좌·전표를 가리켜 그보다 먼저 지운다. 멱등 기록은 송금 번호로 찾아 함께 지운다
            jdbcClient
                    .sql(
                            "DELETE FROM idempotency_records WHERE interbank_transfer_id IN (SELECT public_id FROM interbank_transfers"
                                    + " WHERE account_id = (SELECT id FROM accounts WHERE account_number = :no))")
                    .param("no", accountNumber)
                    .update();
            jdbcClient
                    .sql("DELETE FROM interbank_transfers"
                            + " WHERE account_id = (SELECT id FROM accounts WHERE account_number = :no)")
                    .param("no", accountNumber)
                    .update();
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

    // 지운 뒤 남았는지 확인해 정리 실패가 다음 테스트로 새지 않게 한다. 계좌마다 확인하면 앞에서 실패할 때 뒤 계좌가 남는다
    public static void deleteAll(List<String> accountNumbers) {
        accountNumbers.forEach(TestAccounts::delete);
        JdbcClient owner = JdbcClient.create(TestcontainersConfiguration.ownerDataSource());
        assertThat(accountNumbers)
                .as("지운 뒤에도 남은 계좌")
                .filteredOn(accountNumber -> count(owner, accountNumber) > 0)
                .isEmpty();
    }

    public static long count(JdbcClient jdbcClient, String accountNumber) {
        return jdbcClient
                .sql("SELECT COUNT(*) FROM accounts WHERE account_number = :no")
                .param("no", accountNumber)
                .query(Long.class)
                .single();
    }

    public static long idOf(JdbcClient jdbcClient, String accountNumber) {
        return jdbcClient
                .sql("SELECT id FROM accounts WHERE account_number = :no")
                .param("no", accountNumber)
                .query(Long.class)
                .single();
    }

    // 문자열로 읽어 scale 까지 고정한다. compareTo 비교는 컬럼 scale 이 바뀌어 "1000.00" 이 돼도 놓친다
    public static String balanceOf(JdbcClient jdbcClient, String accountNumber) {
        return jdbcClient
                .sql("SELECT balance::text FROM accounts WHERE account_number = :no")
                .param("no", accountNumber)
                .query(String.class)
                .single();
    }

    // 계좌를 가리키는 원장 줄 수(고객예금 줄만 계좌를 가리켜 입금·출금 한 건은 1줄)
    // 계좌 행에서 시작한다. 줄에서 시작하면 계좌가 없을 때도 0 이 나와 "원장 없음" 확인이 거짓으로 통과한다
    public static long ledgerLineCount(JdbcClient jdbcClient, String accountNumber) {
        return jdbcClient
                .sql("SELECT (SELECT COUNT(*) FROM journal_lines l WHERE l.account_id = a.id)"
                        + " FROM accounts a WHERE a.account_number = :no")
                .param("no", accountNumber)
                .query(Long.class)
                .single();
    }

    // 그 계좌 줄이 있는 가장 최근 전표의 거래번호
    public static UUID lastTransactionOf(JdbcClient jdbcClient, String accountNumber) {
        return jdbcClient
                .sql("SELECT public_id FROM journal_entries WHERE id = (SELECT MAX(journal_entry_id) FROM journal_lines"
                        + " WHERE account_id = (SELECT id FROM accounts WHERE account_number = :no))")
                .param("no", accountNumber)
                .query(UUID.class)
                .single();
    }

    public static String statusOf(JdbcClient jdbcClient, String accountNumber) {
        return jdbcClient
                .sql("SELECT status FROM accounts WHERE account_number = :no")
                .param("no", accountNumber)
                .query(String.class)
                .single();
    }
}
