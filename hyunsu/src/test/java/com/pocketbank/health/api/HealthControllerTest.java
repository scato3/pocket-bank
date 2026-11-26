package com.pocketbank.health.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.pocketbank.TestcontainersConfiguration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.client.RestTestClient;

// Flyway·ddl-auto validate 까지 통과해야 앱이 뜨므로, 설정이 깨지면 여기서도 실패한다
@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@AutoConfigureRestTestClient
class HealthControllerTest {

    @Autowired
    RestTestClient restTestClient;

    @Test
    void 헬스_체크는_200과_UP을_UTC_시각과_함께_ApiResponse로_돌려준다() {
        restTestClient
                .get()
                .uri("/api/health")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("SUCCESS")
                .jsonPath("$.data.status")
                .isEqualTo("UP")
                // endsWith("Z") 만으로는 "abcZ" 도 통과해서 Instant.parse 로 한 번 더 확인한다
                .jsonPath("$.data.checkedAt")
                .value(String.class, checkedAt -> {
                    assertThat(checkedAt).endsWith("Z");
                    assertThatCode(() -> Instant.parse(checkedAt)).doesNotThrowAnyException();
                });
    }
}
