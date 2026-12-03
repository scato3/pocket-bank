package com.pocketbank.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.pocketbank.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

// 멱등 기록 테이블 제약. 앱 계정으로 접속해 선점 INSERT 뒤 결과 컬럼 UPDATE 가 권한 안에서 되는지도 본다
@JdbcTest
@Import(TestcontainersConfiguration.class)
class IdempotencyTableTest {

    private static final String HASH = "a".repeat(64);

    @Autowired
    JdbcClient jdbcClient;

    @Test
    void 같은_작업에_같은_키로_두_번_넣으면_DB가_거부한다() {
        insert("DEPOSIT", "key-1", HASH);

        assertThatThrownBy(() -> insert("DEPOSIT", "key-1", HASH))
                .isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("pk_idempotency_records");
    }

    @Test
    void 작업이_다르면_같은_키도_따로_기록된다() {
        insert("DEPOSIT", "key-2", HASH);
        insert("WITHDRAWAL", "key-2", HASH);

        assertThat(jdbcClient
                        .sql("SELECT COUNT(*) FROM idempotency_records WHERE idempotency_key = 'key-2'")
                        .query(Long.class)
                        .single())
                .isEqualTo(2L);
    }

    // 해시는 64자로 맞춰 길이(CHAR(64))가 아니라 CHECK 때문에 거부되는지 본다
    @ParameterizedTest
    @CsvSource({
        "DEPOSITT, aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa, ck_idempotency_records_scope",
        "DEPOSIT,  ZZZZaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa, ck_idempotency_records_request_hash"
    })
    void 모르는_작업이나_형식이_틀린_요청_해시는_DB가_거부한다(String scope, String hash, String constraint) {
        assertThatThrownBy(() -> insert(scope, "key-4", hash))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(constraint);
    }

    @Test
    void 결과_칸이_일부만_찬_행은_DB가_거부한다() {
        insert("DEPOSIT", "key-5", HASH);

        assertThatThrownBy(() -> jdbcClient
                        .sql("UPDATE idempotency_records SET owner_name = '홍길동'"
                                + " WHERE scope = 'DEPOSIT' AND idempotency_key = 'key-5'")
                        .update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_idempotency_records_result_state");
    }

    private void insert(String scope, String key, String hash) {
        jdbcClient
                .sql("INSERT INTO idempotency_records (scope, idempotency_key, request_hash, created_at)"
                        + " VALUES (:scope, :key, :hash, now())")
                .param("scope", scope)
                .param("key", key)
                .param("hash", hash)
                .update();
    }
}
