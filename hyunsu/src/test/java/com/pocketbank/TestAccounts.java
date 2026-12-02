package com.pocketbank;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

// 테스트에서 계좌·원장을 SQL 로 확인하고 지운다. 저장소·엔티티는 계정계 domain 안이라 다른 패키지 테스트도 쓰게 SQL 로 둔다
// delete: 테스트 트랜잭션 밖에서 커밋된 계좌를 원장과 함께 지운다(공유 컨테이너 규칙)
// 앱 계정은 원장·계좌를 지울 권한이 없어(V11) 정리는 소유자 접속으로 한다. 조회(count 등)는 앱 계정 권한으로 된다
// 줄 → 전표 → 계좌 순서로 지운다(계좌를 지울 때는 외래 키가 다시 켜져 남은 줄을 잡는다)
// 한계: 전표 단위로 지우므로 이체처럼 한 전표에 여러 계좌가 있으면 상대 계좌의 줄도 함께 지운다
public final class TestAccounts {

    private TestAccounts() {}

    public static void delete(String accountNumber) {
        DataSource owner = TestcontainersConfiguration.ownerDataSource();
        JdbcClient jdbcClient = JdbcClient.create(owner);
        new TransactionTemplate(new DataSourceTransactionManager(owner)).executeWithoutResult(status -> {
            // 원장은 추가만 할 수 있어(V10 트리거) 테스트 정리만 이 트랜잭션 안에서 트리거를 끄고 지운다. superuser 만 할 수 있다
            jdbcClient.sql("SET LOCAL session_replication_role = replica").update();
            List<Long> entryIds = jdbcClient
                    .sql("SELECT DISTINCT journal_entry_id FROM journal_lines WHERE account_id ="
                            + " (SELECT id FROM accounts WHERE account_number = :no)")
                    .param("no", accountNumber)
                    .query(Long.class)
                    .list();
            // 멱등 기록도 지운다. 앱 계정은 지울 권한이 없다(V13). 결과 컬럼(V14)이 가리키는 전표 번호를 서브쿼리로 찾으므로
            // 전표보다 먼저 지운다. 나중에 지우면 전표가 없어 못 찾고 기록이 조용히 남는다(이 트랜잭션은 FK 검사가 꺼져 있다)
            jdbcClient
                    .sql(
                            "DELETE FROM idempotency_records WHERE account_number = :no OR result ->> 'accountNumber' = :no"
                                    + " OR transaction_id IN (SELECT public_id FROM journal_entries WHERE id IN (:ids))"
                                    + " OR original_transaction_id IN (SELECT public_id FROM journal_entries WHERE id IN (:ids))")
                    .param("no", accountNumber)
                    .param("ids", entryIds.isEmpty() ? List.of(-1L) : entryIds)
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
            // 트리거를 다시 켜고 계좌를 지운다. replica 에서는 외래 키도 꺼져, 남은 원장 줄이 있어도 계좌가 지워지고 고아 줄이 남는다
            jdbcClient.sql("SET LOCAL session_replication_role = origin").update();
            jdbcClient
                    .sql("DELETE FROM accounts WHERE account_number = :no")
                    .param("no", accountNumber)
                    .update();
        });
    }

    // 테스트가 커밋한 계좌를 @AfterEach 에서 지운다. 지운 뒤 남았는지 확인해, 정리가 조용히 실패해 다음 테스트로 새는 일을 막는다
    // 모두 지운 다음에 확인한다. 계좌마다 바로 확인하면 앞 계좌에서 실패할 때 뒤 계좌가 남는다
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

    // 문자열로 읽어 저장된 표기(scale 0)까지 고정한다. 컬럼 scale 이 바뀌면 "1000.00" 이 되어 실패한다(compareTo 비교는 놓친다)
    public static String balanceOf(JdbcClient jdbcClient, String accountNumber) {
        return jdbcClient
                .sql("SELECT balance::text FROM accounts WHERE account_number = :no")
                .param("no", accountNumber)
                .query(String.class)
                .single();
    }

    // 계좌를 가리키는 원장 줄 수. 고객예금 줄만 계좌를 가리켜 입금·출금 한 건은 1줄, 이체는 양쪽 계좌에 1줄씩이다
    // 계좌 행에서 시작한다. 줄에서 시작해 계좌를 서브쿼리로 찾으면, 계좌가 없을 때 0 이 나와 "원장 없음" 확인이 거짓으로 통과한다
    public static long ledgerLineCount(JdbcClient jdbcClient, String accountNumber) {
        return jdbcClient
                .sql("SELECT (SELECT COUNT(*) FROM journal_lines l WHERE l.account_id = a.id)"
                        + " FROM accounts a WHERE a.account_number = :no")
                .param("no", accountNumber)
                .query(Long.class)
                .single();
    }
}
