package com.pocketbank.shared;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.MDC;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

// 다른 우리 서비스의 응답을 셋으로 나누는지 본다: 성공 / 업무 거절(처리 안 됨) / 모름(타임아웃·5xx·모르는 4xx)
class ServiceClientsTest {

    @RegisterExtension
    static WireMockExtension service = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private static final String TRACE_ID = "3f1c2f4e-0000-4000-8000-000000000001";

    @AfterEach
    void MDC_비우기() {
        MDC.clear();
    }

    @Test
    void 우리_규격의_4xx는_같은_코드의_업무_오류다() {
        service.stubFor(get("/x")
                .willReturn(aResponse()
                        .withStatus(422)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":\"INSUFFICIENT_BALANCE\",\"message\":\"잔액이 부족합니다\",\"data\":null}")));

        assertRejected(() -> call(), ErrorCode.INSUFFICIENT_BALANCE);
    }

    @Test
    void 코드와_상태가_어긋나거나_규격_본문이_없는_4xx는_업무_거절로_보지_않는다() {
        // 경로 오타·게이트웨이 404 를 "계좌 없음"으로 읽으면 처리됐을지 모르는 요청을 거절로 다룬다
        service.stubFor(get("/x")
                .willReturn(aResponse()
                        .withStatus(404)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":\"INSUFFICIENT_BALANCE\"}")));
        assertThatThrownBy(this::call).isInstanceOf(HttpClientErrorException.class);

        service.stubFor(get("/x").willReturn(aResponse().withStatus(404).withBody("Not Found")));
        assertThatThrownBy(this::call).isInstanceOf(HttpClientErrorException.class);
    }

    @Test
    void 프레임워크가_만든_404_405는_우리_규격이어도_업무_거절로_보지_않는다() {
        // 주소 설정 오류·배포 버전 차이로 경로가 없으면 받는 쪽도 NOT_FOUND 로 답한다. 고객의 잘못이 아니다
        service.stubFor(get("/x")
                .willReturn(aResponse()
                        .withStatus(404)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":\"NOT_FOUND\",\"message\":\"요청한 API 가 없습니다\",\"data\":null}")));
        assertThatThrownBy(this::call).isInstanceOf(HttpClientErrorException.class);

        service.stubFor(get("/x")
                .willReturn(aResponse()
                        .withStatus(405)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"code\":\"METHOD_NOT_ALLOWED\",\"data\":null}")));
        assertThatThrownBy(this::call).isInstanceOf(HttpClientErrorException.class);
    }

    @Test
    void 받는_쪽이_응답에_필드를_더해도_읽는다() {
        // 서비스는 따로 배포된다. 받는 쪽이 먼저 필드를 늘려도 돈이 움직인 뒤 응답을 못 읽어 "결과 모름"이 되면 안 된다
        service.stubFor(get("/x").willReturn(okJson("{\"code\":\"SUCCESS\",\"data\":{\"id\":1,\"added\":true}}")));
        RestClient client = ServiceClients.create(service.baseUrl(), Duration.ofMillis(500), Duration.ofMillis(500));

        Envelope body = client.get().uri("/x").retrieve().body(Envelope.class);

        assertThat(body.data().id()).isEqualTo(1);
    }

    record Envelope(String code, Data data) {
        record Data(long id) {}
    }

    @Test
    void 서버_오류와_읽기_시간_초과는_업무_오류가_아니라_결과_모름이다() {
        service.stubFor(get("/x").willReturn(aResponse().withStatus(500)));
        assertThatThrownBy(this::call).isInstanceOf(HttpServerErrorException.class);

        service.stubFor(get("/x").willReturn(okJson("{}").withFixedDelay(1500)));
        assertThatThrownBy(this::call).isInstanceOf(ResourceAccessException.class);
    }

    @Test
    void 요청의_추적_ID를_헤더로_넘긴다() {
        service.stubFor(get("/x").willReturn(okJson("{\"code\":\"SUCCESS\"}")));
        MDC.put(TraceIdFilter.MDC_KEY, TRACE_ID);

        call();

        service.verify(getRequestedFor(urlEqualTo("/x")).withHeader(TraceIdFilter.HEADER, equalTo(TRACE_ID)));
    }

    @Test
    void 예외_메시지에_응답_본문을_싣지_않는다() {
        service.stubFor(get("/x").willReturn(aResponse().withStatus(400).withBody("100-1234567890")));

        assertThatThrownBy(this::call).satisfies(e -> assertThat(e.getMessage()).doesNotContain("100-1234567890"));
    }

    private String call() {
        RestClient client = ServiceClients.create(service.baseUrl(), Duration.ofMillis(500), Duration.ofMillis(500));
        return client.get().uri("/x").retrieve().body(String.class);
    }
}
