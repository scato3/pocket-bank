package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

// 대사 트랜잭션만 문장 상한이 길다. 같은 커넥션을 돌려받은 다른 요청은 앱 기본 상한(5초)이다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class BatchReadTransactionTest {

    @Autowired
    BatchReadTransaction batchReadTransaction;

    @Autowired
    JdbcClient jdbcClient;

    @Test
    void 대사_트랜잭션_안에서만_문장_상한이_길고_커넥션을_돌려준_뒤에는_원래_상한이다() {
        Session inside = batchReadTransaction.run(Duration.ofMinutes(20), this::session);
        Session after = session();

        assertThat(after.pid()).as("같은 커넥션").isEqualTo(inside.pid());
        assertThat(inside.statementTimeout()).isEqualTo("20min");
        assertThat(after.statementTimeout()).isEqualTo("5s");
    }

    private Session session() {
        return jdbcClient
                .sql("SELECT pg_backend_pid(), current_setting('statement_timeout')")
                .query((rs, row) -> new Session(rs.getInt(1), rs.getString(2)))
                .single();
    }

    private record Session(int pid, String statementTimeout) {}
}
