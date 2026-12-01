package com.pocketbank.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.pocketbank.TestcontainersConfiguration;
import io.sentry.Sentry;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.client.RestTestClient;

// DSN 을 비운 기본 설정(로컬·테스트)이면 아무것도 보내지 않고, 오류 응답은 그대로다
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = "sentry.dsn=")
@Import({
    TestcontainersConfiguration.class,
    SentryReportingTest.FailingController.class,
    SentryReportingTest.CapturingTransportConfig.class
})
@AutoConfigureRestTestClient
@Tag("sentry")
class SentryDisabledTest {

    @Autowired
    RestTestClient restTestClient;

    @Autowired
    SentryReportingTest.CapturingTransport transport;

    @Test
    void DSN이_없으면_SDK가_꺼져_있고_500이어도_보내지_않는다() {
        restTestClient
                .get()
                .uri("/test/accounts/{no}/fail", SentryReportingTest.ACCOUNT_NUMBER)
                .exchange()
                .expectStatus()
                .isEqualTo(500)
                .expectHeader()
                .exists("X-Trace-Id")
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("INTERNAL_ERROR");

        assertThat(Sentry.isEnabled()).isFalse();
        assertThat(transport.events).isEmpty();
        assertThat(transport.otherItems).isEmpty();
    }
}
