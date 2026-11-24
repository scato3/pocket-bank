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

// 앱 전체를 실제 포트로 띄우고 HTTP 로 호출하는 테스트.
// DB(Testcontainers)·Flyway·JPA 검증(ddl-auto validate)까지 다 통과해야 앱이 뜨므로, 설정이 깨지면 여기서 실패한다
@SpringBootTest(webEnvironment = RANDOM_PORT) // 임의 포트: 다른 프로세스와 포트 충돌 방지
@Import(TestcontainersConfiguration.class) // 테스트용 PostgreSQL 컨테이너 연결
@AutoConfigureRestTestClient // 띄운 서버 주소로 연결된 RestTestClient 를 주입해 준다
class HealthControllerTest {

    @Autowired // 테스트 클래스는 필드 주입을 쓰는 관례. @AutoConfigureRestTestClient 가 띄운 서버 주소로 연결된 클라이언트를 넣어 준다
    RestTestClient restTestClient;

    @Test
    void 헬스_체크는_200과_UP을_UTC_시각과_함께_돌려준다() {
        restTestClient
                .get()
                .uri("/api/health")
                .exchange()
                .expectStatus()
                .isOk() // 200
                .expectBody()
                .jsonPath("$.status")
                .isEqualTo("UP")
                // 시각 문자열이 Z(UTC)로 끝나는지 확인: 오프셋 없는 시각이 나가면 실패
                // Instant.parse 로 읽히는지도 확인: "abcZ" 처럼 Z 로만 끝나는 엉뚱한 값이면 여기서 예외로 실패한다
                .jsonPath("$.checkedAt")
                .value(String.class, checkedAt -> {
                    assertThat(checkedAt).endsWith("Z");
                    assertThatCode(() -> Instant.parse(checkedAt)).doesNotThrowAnyException();
                });
    }
}
