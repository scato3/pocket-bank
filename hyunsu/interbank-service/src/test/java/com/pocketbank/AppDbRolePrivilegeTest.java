package com.pocketbank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

// 대외계 앱 계정으로 직접 로그인해 송금 건의 번호·멱등키, 정산 대사 기록·작업 이력을 고치거나 스키마를 바꿀 수 없는지, 서비스끼리 남의 DB 에 못 들어가는지 본다
@JdbcTest
@Import(TestcontainersConfiguration.class)
class AppDbRolePrivilegeTest {

    static final String INSUFFICIENT_PRIVILEGE = "42501";

    @Autowired
    JdbcClient jdbcClient;

    @Test
    void 앱_커넥션_풀은_앱_계정으로_접속한다() {
        assertThat(jdbcClient.sql("SELECT current_user").query(String.class).single())
                .isEqualTo(TestcontainersConfiguration.APP_USER);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE interbank_transfers SET public_id = gen_random_uuid()",
                "UPDATE interbank_transfers SET idempotency_key = 'x'",
                "UPDATE interbank_transfers SET to_account_number = 'x'",
                "TRUNCATE interbank_transfers",
                "CREATE TABLE t (id int)",
                "DROP TABLE interbank_transfers",
                "UPDATE settlement_mismatches SET kind = 'AMOUNT_DIFFERS'",
                "DELETE FROM settlement_mismatches",
                "UPDATE settlement_lines SET amount = 1",
                "DELETE FROM settlement_lines",
                "DELETE FROM batch_job_execution",
                "UPDATE batch_job_instance SET version = 1",
                "UPDATE batch_job_execution_params SET identifying = 'N'",
                "UPDATE settlement_files SET sha256 = repeat('0', 64)",
                "DELETE FROM settlement_files",
                "SELECT * FROM flyway_schema_history"
            })
    void 앱_계정은_송금_건의_식별값을_고치거나_스키마를_바꿀_수_없다(String sql) {
        assertThatThrownBy(() -> {
                    try (Connection app = connect(
                                    TestcontainersConfiguration.DATABASE,
                                    TestcontainersConfiguration.APP_USER,
                                    TestcontainersConfiguration.appPassword());
                            Statement statement = app.createStatement()) {
                        statement.execute(sql);
                    }
                })
                .isInstanceOfSatisfying(
                        SQLException.class,
                        e -> assertThat(e.getSQLState()).as(e.getMessage()).isEqualTo(INSUFFICIENT_PRIVILEGE));
    }

    @Test
    void 계정계_앱_계정은_대외계_DB에_접속할_수_없다() {
        assertThatThrownBy(() -> connect(
                                TestcontainersConfiguration.DATABASE,
                                TestcontainersConfiguration.ACCOUNT_APP_USER,
                                TestcontainersConfiguration.accountAppPassword())
                        .close())
                .isInstanceOfSatisfying(
                        SQLException.class,
                        e -> assertThat(e.getSQLState()).as(e.getMessage()).isEqualTo(INSUFFICIENT_PRIVILEGE));
    }

    @Test
    void 대외계_앱_계정은_계정계_DB에_접속할_수_없다() {
        assertThatThrownBy(() -> connect(
                                TestcontainersConfiguration.POSTGRES.getDatabaseName(),
                                TestcontainersConfiguration.APP_USER,
                                TestcontainersConfiguration.appPassword())
                        .close())
                .isInstanceOfSatisfying(
                        SQLException.class,
                        e -> assertThat(e.getSQLState()).as(e.getMessage()).isEqualTo(INSUFFICIENT_PRIVILEGE));
    }

    private static Connection connect(String database, String user, String password) throws SQLException {
        Connection connection =
                DriverManager.getConnection(TestcontainersConfiguration.jdbcUrl(database), user, password);
        connection.setAutoCommit(false); // 닫힐 때 롤백돼 공유 컨테이너에 남지 않는다
        return connection;
    }
}
