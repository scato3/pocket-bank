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
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

// 멱등 기록 테이블. 앱 계정으로 접속해 앱이 쓰는 모양(선점 INSERT 뒤 결과 컬럼 UPDATE)이 권한 안에서 되는지도 함께 본다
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
    void 앱은_예전_JSON_결과_칸을_쓸_수_없다() {
        // 새 결과는 정형 컬럼으로만 쓴다(V14). result 는 V14 이전 기록을 읽기만 한다
        insert("TRANSFER", "key-3", HASH);

        assertThatThrownBy(() -> jdbcClient
                        .sql("UPDATE idempotency_records SET result = CAST('{}' AS JSONB)"
                                + " WHERE scope = 'TRANSFER' AND idempotency_key = 'key-3'")
                        .update())
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("permission denied");
    }

    @Test
    void 앱은_예전_JSON_결과_칸을_넣을_수도_없다() {
        assertThatThrownBy(() -> jdbcClient
                        .sql(
                                "INSERT INTO idempotency_records (scope, idempotency_key, request_hash, result, created_at)"
                                        + " VALUES ('DEPOSIT', 'key-6', :hash, CAST('{}' AS JSONB), now())")
                        .param("hash", HASH)
                        .update())
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("permission denied");
    }

    @Test
    void 예전_JSON_결과와_새_결과_컬럼이_섞인_행은_DB가_거부한다() {
        // 선점(둘 다 비어 있음), V14 이전 기록(JSON 만), 새 완료 기록(컬럼만) 셋 중 하나여야 한다
        // 앱 계정은 result 를 넣을 수 없어 소유자 접속으로 넣어 본다(제약은 계정과 상관없이 걸린다)
        assertThatThrownBy(() -> JdbcClient.create(TestcontainersConfiguration.ownerDataSource())
                        .sql("INSERT INTO idempotency_records"
                                + " (scope, idempotency_key, request_hash, result, owner_name, created_at)"
                                + " VALUES ('DEPOSIT', 'key-5', :hash, CAST('{}' AS JSONB), '홍길동', now())")
                        .param("hash", HASH)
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
