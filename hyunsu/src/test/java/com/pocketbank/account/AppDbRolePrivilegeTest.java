package com.pocketbank.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestcontainersConfiguration;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 앱 전용 DB 계정(pocketbank_app)으로 직접 로그인해 권한을 확인한다. 원장 append-only 의 두 번째 방어선이다(첫째는 V10 트리거)
// 트리거는 superuser 가 끌 수 있어서, 앱 계정은 superuser 가 아니고 원장을 고치거나 지울 권한 자체가 없어야 한다
// 계정마다 새 커넥션을 열고 끝에 롤백한다. PostgreSQL 은 실패한 문장 뒤 같은 트랜잭션의 문장을 모두 거부해 확인마다 따로 연다
@JdbcTest
@Import(TestcontainersConfiguration.class)
class AppDbRolePrivilegeTest {

    @Autowired
    JdbcClient jdbcClient;

    @Test
    void 앱_커넥션_풀은_앱_계정으로_접속한다() {
        assertThat(jdbcClient.sql("SELECT current_user").query(String.class).single())
                .isEqualTo(TestcontainersConfiguration.APP_USER);
    }

    @Test
    void 앱_계정은_superuser가_아니다() throws SQLException {
        try (Connection app = appConnection();
                Statement statement = app.createStatement();
                ResultSet result =
                        statement.executeQuery("SELECT rolsuper FROM pg_roles WHERE rolname = current_user")) {
            assertThat(result.next()).isTrue();
            assertThat(result.getBoolean(1)).isFalse();
        }
    }

    @Test
    void 앱_계정은_계좌를_만들고_원장을_쓰고_전표를_취소됨으로_바꿀_수_있다() throws SQLException {
        try (Connection app = appConnection();
                Statement statement = app.createStatement()) {
            statement.executeQuery("SELECT nextval('account_number_seq')").close();
            statement.executeUpdate("INSERT INTO accounts (account_number, owner_name, status, opened_at)"
                    + " VALUES ('T-0000000301', '홍길동', 'ACTIVE', now())");
            // 앱의 잠금 조회(Hibernate 가 PostgreSQL 에 내는 모양)와 잔액·상태 변경
            statement
                    .executeQuery("SELECT * FROM accounts WHERE account_number = 'T-0000000301' FOR NO KEY UPDATE")
                    .close();
            statement.executeUpdate("UPDATE accounts SET owner_name = '홍길동', balance = 1000, status = 'SUSPENDED'"
                    + " WHERE account_number = 'T-0000000301'");
            // 앱(JPA IDENTITY)처럼 RETURNING 으로 번호를 받는다. currval 로 시퀀스를 직접 읽으면 시퀀스 권한이 따로 필요하다
            long entryId;
            try (ResultSet inserted = statement.executeQuery(
                    "INSERT INTO journal_entries (entry_type, posted_at) VALUES ('DEPOSIT', now()) RETURNING id")) {
                inserted.next();
                entryId = inserted.getLong(1);
            }
            statement.executeUpdate("INSERT INTO journal_lines (journal_entry_id, ledger_account, side, amount)"
                    + " VALUES (" + entryId + ", 'CASH', 'DEBIT', 1000)");
            // 취소 서비스의 원전표 잠금(status 컬럼 UPDATE 권한만으로 된다)
            statement
                    .executeQuery("SELECT * FROM journal_entries WHERE id = " + entryId + " FOR NO KEY UPDATE")
                    .close();
            int reversed =
                    statement.executeUpdate("UPDATE journal_entries SET status = 'REVERSED' WHERE id = " + entryId);

            assertThat(reversed).isEqualTo(1);
            statement.executeQuery("SELECT * FROM ledger_accounts").close();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE journal_lines SET amount = 1",
                "DELETE FROM journal_lines",
                "TRUNCATE journal_lines",
                "UPDATE journal_entries SET posted_at = now()",
                "DELETE FROM journal_entries",
                "DELETE FROM accounts",
                "UPDATE accounts SET account_number = 'X'",
                "UPDATE accounts SET opened_at = now()",
                "SET session_replication_role = replica",
                "DROP TABLE journal_lines",
                "SELECT * FROM flyway_schema_history",
                // 멱등 기록(이유: V13 권한 주석)
                "UPDATE idempotency_records SET request_hash = 'x'",
                "DELETE FROM idempotency_records"
            })
    void 앱_계정은_원장을_고치거나_지우거나_트리거를_끌_수_없다(String sql) {
        // 트리거보다 먼저 권한에서 막힌다(42501 insufficient_privilege)
        assertThatThrownBy(() -> {
                    try (Connection app = appConnection();
                            Statement statement = app.createStatement()) {
                        statement.execute(sql);
                    }
                })
                .isInstanceOfSatisfying(
                        SQLException.class,
                        e -> assertThat(e.getSQLState()).as(e.getMessage()).isEqualTo("42501"));
    }

    private static Connection appConnection() throws SQLException {
        Connection connection = DriverManager.getConnection(
                TestcontainersConfiguration.jdbcUrl(),
                TestcontainersConfiguration.APP_USER,
                TestcontainersConfiguration.appPassword());
        connection.setAutoCommit(false); // 닫힐 때 롤백돼 공유 컨테이너에 남지 않는다
        return connection;
    }
}
