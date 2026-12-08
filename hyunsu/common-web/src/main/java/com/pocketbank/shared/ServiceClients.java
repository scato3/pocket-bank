package com.pocketbank.shared;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import org.slf4j.MDC;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.json.JsonMapper;

// 다른 우리 서비스(계정계·대외계)를 부르는 RestClient. 받는 쪽도 이 라이브러리의 ApiResponse·ErrorCode 로 답한다
// 결과는 셋이다: 2xx 성공 / 4xx 업무 오류 → BusinessException(처리 안 됨이 확실) / 그 밖(타임아웃·끊김·5xx) → RestClientException(결과 모름)
// 함정: 결과 모름을 실패로 다루지 않는다. 받는 쪽이 처리했을 수 있다. 같은 멱등키·보류 번호로 다시 묻는다
public final class ServiceClients {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ServiceClients() {}

    public static RestClient create(String baseUrl, Duration connectTimeout, Duration readTimeout) {
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                // 한 요청의 로그를 서비스를 넘어 같은 ID 로 찾는다
                .requestInterceptor((request, body, execution) -> {
                    String traceId = MDC.get(TraceIdFilter.MDC_KEY);
                    if (traceId != null) {
                        request.getHeaders().set(TraceIdFilter.HEADER, traceId);
                    }
                    return execution.execute(request, body);
                })
                .defaultStatusHandler(HttpStatusCode::is4xxClientError, ServiceClients::rejectOrFail)
                .build();
    }

    // 2xx 인데 본문이 비었으면 반영됐는지 알 수 없다. 결과 모름으로 던진다
    public static <T> T data(ApiResponse<T> response) {
        if (response == null || response.data() == null) {
            throw new RestClientException("empty response from service");
        }
        return response.data();
    }

    // 함정: 예외 메시지에 응답 본문(계좌번호 등)을 싣지 않는다. 로그·Sentry 로 그대로 나간다
    private static void rejectOrFail(HttpRequest request, ClientHttpResponse response) throws IOException {
        HttpStatusCode status = response.getStatusCode();
        Optional<ErrorCode> code = businessCode(response, status);
        if (code.isPresent()) {
            throw new BusinessException(code.get());
        }
        // 경로·설정 오류나 게이트웨이도 4xx 를 준다. 우리 규격 본문이 아니면 업무 거절로 보지 않는다
        throw new HttpClientErrorException(status, "unrecognized client error");
    }

    // 함정: NOT_FOUND·METHOD_NOT_ALLOWED 는 프레임워크가 "경로 없음"에 붙이는 코드다. 받는 쪽 주소·버전이 어긋난 것이지 업무 거절이 아니다
    private static Optional<ErrorCode> businessCode(ClientHttpResponse response, HttpStatusCode status) {
        try {
            String code = JSON.readTree(response.getBody()).path("code").asString();
            return Arrays.stream(ErrorCode.values())
                    .filter(c -> c != ErrorCode.NOT_FOUND && c != ErrorCode.METHOD_NOT_ALLOWED)
                    .filter(c -> c.name().equals(code) && c.status().value() == status.value())
                    .findFirst();
        } catch (IOException | RuntimeException unreadable) {
            return Optional.empty();
        }
    }
}
