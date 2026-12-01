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

// 멱등 기록 테이블(레슨 9). 앱 계정으로 접속해 앱이 쓰는 모양(INSERT 뒤 결과 UPDATE)이 권한 안에서 되는지도 함께 본다
@JdbcTest
@Import(TestcontainersConfiguration.class)
class IdempotencyTableTest {

    private static final String HASH = "a".repeat(64);

    @Autowired
    JdbcClient jdbcClient;

    @Test
    void 같은_작업에_같은_키로_두_번_넣으면_DB가_거부한다() {
        // "먼저 조회하고 없으면 저장"은 동시 요청이 둘 다 "없음"을 본다. 마지막 방어선은 이 유니크 제약이다
        insert("DEPOSIT", "key-1", HASH);

        assertThatThrownBy(() -> insert("DEPOSIT", "key-1", HASH))
                .isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("pk_idempotency_records");
    }

    @Test
    void 작업이_다르면_같은_키도_따로_기록된다() {
        // 키의 범위는 작업(API 경로)이다. 입금에 쓴 키를 출금에 다시 써도 남의 결과를 받지 않는다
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
    void 처리한_뒤_결과를_JSON으로_채운다() {
        insert("TRANSFER", "key-3", HASH);

        int updated = jdbcClient
                .sql("UPDATE idempotency_records SET result = CAST(:result AS JSONB)"
                        + " WHERE scope = 'TRANSFER' AND idempotency_key = 'key-3'")
                .param("result", "{\"balance\": 1000}")
                .update();

        assertThat(updated).isEqualTo(1);
        assertThat(jdbcClient
                        .sql("SELECT result ->> 'balance' FROM idempotency_records"
                                + " WHERE scope = 'TRANSFER' AND idempotency_key = 'key-3'")
                        .query(String.class)
                        .single())
                .isEqualTo("1000");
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
