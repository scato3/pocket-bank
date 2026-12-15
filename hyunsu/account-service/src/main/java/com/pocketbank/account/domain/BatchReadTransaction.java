package com.pocketbank.account.domain;

import java.time.Duration;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

// 대사용 읽기 트랜잭션. 커넥션 기본 상한(문장 5초·트랜잭션 10초)은 요청 처리 기준이라, 계좌·원장 수에 비례하는 대사는 데이터가 늘면 넘는다
// 이 트랜잭션에서만 문장·트랜잭션 상한을 늘린다
@Component
class BatchReadTransaction {

    private final PlatformTransactionManager transactionManager;
    private final JdbcClient jdbcClient;

    BatchReadTransaction(PlatformTransactionManager transactionManager, JdbcClient jdbcClient) {
        this.transactionManager = transactionManager;
        this.jdbcClient = jdbcClient;
    }

    <T> T run(Duration timeout, Supplier<T> work) {
        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
        transactionTemplate.setReadOnly(true);
        transactionTemplate.setTimeout(Math.toIntExact(timeout.toSeconds()));
        return transactionTemplate.execute(status -> {
            // 함정: 세 번째 인자 true(SET LOCAL)여야 트랜잭션이 끝날 때 풀린다. false 면 풀로 돌아간 커넥션에 남아 요청 처리 상한이 사라진다
            jdbcClient
                    .sql("SELECT set_config('statement_timeout', :ms, true)")
                    .param("ms", String.valueOf(timeout.toMillis()))
                    .query(String.class)
                    .single();
            return work.get();
        });
    }
}
