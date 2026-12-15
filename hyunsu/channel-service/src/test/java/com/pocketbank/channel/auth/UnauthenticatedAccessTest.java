package com.pocketbank.channel.auth;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.pocketbank.TestcontainersConfiguration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = RANDOM_PORT)
@AutoConfigureRestTestClient
class UnauthenticatedAccessTest {

    @RegisterExtension
    static WireMockExtension accountService = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void downstream(DynamicPropertyRegistry registry) {
        registry.add("pocketbank.account-service.base-url", accountService::baseUrl);
    }

    @Autowired
    RestTestClient restTestClient;

    @Test
    void 로그인하지_않은_출금은_401이고_계정계를_부르지_않는다() {
        accountService.stubFor(post("/internal/accounts/100-0000000001/withdrawals")
                .willReturn(okJson("{\"code\":\"SUCCESS\",\"message\":\"success\",\"data\":null}")));

        restTestClient
                .post()
                .uri("/api/accounts/100-0000000001/withdrawals")
                .header("Idempotency-Key", "k-1")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("amount", 1000))
                .exchange()
                .expectStatus()
                .isUnauthorized()
                .expectHeader()
                .valueEquals("WWW-Authenticate", "Bearer")
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("UNAUTHORIZED");

        accountService.verify(0, anyRequestedFor(anyUrl()));
    }
}
