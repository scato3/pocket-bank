package com.pocketbank.channel.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.pocketbank.TestcontainersConfiguration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

// HealthControllerTest 와 같은 설정이라 스프링 컨텍스트를 함께 쓴다
@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@AutoConfigureRestTestClient
class AccountControllerTest {

    @Autowired
    RestTestClient restTestClient;

    @Autowired
    JdbcClient jdbcClient;

    @Autowired
    PlatformTransactionManager transactionManager;

    @AfterEach
    void 커밋된_계좌_지우기() {
        // 실제 HTTP 요청이라 계좌가 커밋된다. 공유 컨테이너 규칙에 따라 테스트가 만든 계좌를 지운다
        // 트랜잭션 안에서 지워야 커밋된다. 이유는 AccountServiceTest.deleteCommitted
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> jdbcClient
                .sql("DELETE FROM accounts WHERE account_number LIKE '100-%'")
                .update());
        assertThat(jdbcClient
                        .sql("SELECT COUNT(*) FROM accounts WHERE account_number LIKE '100-%'")
                        .query(Long.class)
                        .single())
                .isZero();
    }

    @Test
    void 계좌를_개설하면_201과_계좌_정보를_돌려준다() {
        restTestClient
                .post()
                .uri("/api/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("ownerName", "홍길동"))
                .exchange()
                .expectStatus()
                .isCreated()
                .expectBody()
                .jsonPath("$.accountNumber")
                .value(String.class, no -> assertThat(no).matches("100-\\d{10}"))
                .jsonPath("$.ownerName")
                .isEqualTo("홍길동")
                .jsonPath("$.balance")
                .isEqualTo(0)
                .jsonPath("$.status")
                .isEqualTo("ACTIVE")
                .jsonPath("$.openedAt")
                .value(String.class, at -> assertThat(at).endsWith("Z"))
                .jsonPath("$.id")
                .doesNotExist(); // 내부 id 가 응답에 나가지 않는다
    }

    @Test
    void 예금주_이름이_비었거나_너무_길면_400_ProblemDetail을_돌려준다() {
        for (String ownerName : new String[] {"", "   ", "가".repeat(51)}) {
            restTestClient
                    .post()
                    .uri("/api/accounts")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("ownerName", ownerName))
                    .exchange()
                    .expectStatus()
                    .isBadRequest()
                    .expectHeader()
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON);
        }
    }

    @Test
    void 예금주_이름이_없으면_400을_돌려준다() {
        restTestClient
                .post()
                .uri("/api/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of())
                .exchange()
                .expectStatus()
                .isBadRequest();
    }

    @Test
    void 전각_공백만_있는_이름도_400을_돌려준다() {
        // 엔티티는 앞뒤 유니코드 공백(전각 공백 U+3000 포함)을 지운 뒤 빈 값으로 거부한다. 요청 검증이 이걸 놓치면 엔티티 예외가 500 으로 나간다
        // 확인: Hibernate Validator 9.1.5 의 @NotBlank 는 전각 공백만 있는 값도 거부한다(응답 detail "Invalid request content.")
        restTestClient
                .post()
                .uri("/api/accounts")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("ownerName", "　　"))
                .exchange()
                .expectStatus()
                .isBadRequest()
                .expectHeader()
                .contentType(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void 엔티티가_거부하는_숨은_문자_이름도_400_ProblemDetail을_돌려준다() {
        // 요청 검증(@NotBlank·@Size)은 통과하지만 엔티티 규칙에서 거부되는 값들. 처리하지 않으면 500 이 된다
        for (String ownerName : new String[] {"홍\u0000길동", "\u00A0\u00A0", "홍\n길동"}) {
            restTestClient
                    .post()
                    .uri("/api/accounts")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("ownerName", ownerName))
                    .exchange()
                    .expectStatus()
                    .isBadRequest()
                    .expectHeader()
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .expectBody()
                    .jsonPath("$.detail")
                    .isEqualTo("Invalid account request."); // 입력값이 응답에 섞이지 않고 고정 문구만 나간다
        }
    }
}
