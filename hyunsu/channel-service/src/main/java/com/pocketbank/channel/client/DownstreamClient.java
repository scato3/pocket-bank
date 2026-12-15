package com.pocketbank.channel.client;

import com.pocketbank.shared.ApiResponse;
import com.pocketbank.shared.CustomerIdHeader;
import com.pocketbank.shared.IdempotencyKeyHeader;
import com.pocketbank.shared.ServiceClients;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.io.IOException;
import java.net.URI;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriBuilder;

// 내부 서비스 하나를 부르는 창구. 받은 ApiResponse 의 data 만 꺼낸다(업무 오류·결과 모름의 구분은 ServiceClients)
// 서킷 브레이커(실패·느린 호출이 쌓이면 잠시 부르지 않는다)와 동시 호출 상한(한 서비스가 요청 스레드를 다 쥐지 않게)을 거친다
public class DownstreamClient {

    private final RestClient restClient;
    private final CircuitBreaker circuitBreaker;
    private final Bulkhead bulkhead;

    DownstreamClient(DownstreamProperties.Endpoint endpoint, CircuitBreaker circuitBreaker, Bulkhead bulkhead) {
        this.restClient = ServiceClients.create(endpoint.baseUrl(), endpoint.connectTimeout(), endpoint.readTimeout());
        this.circuitBreaker = circuitBreaker;
        this.bulkhead = bulkhead;
    }

    // customerId 는 토큰에서 꺼낸 로그인 사용자 id 다. 내부 서비스가 이것으로 계좌 주인을 확인한다
    public <T> T get(UUID customerId, Function<UriBuilder, URI> uri, ParameterizedTypeReference<ApiResponse<T>> type) {
        return call(() -> ServiceClients.data(restClient
                .get()
                .uri(uri)
                .header(CustomerIdHeader.NAME, customerId.toString())
                .retrieve()
                .body(type)));
    }

    // idempotencyKey 가 null 이면 헤더를 싣지 않는다(상태 변경처럼 다시 보내도 결과가 같은 요청)
    public <T> T post(
            UUID customerId,
            Function<UriBuilder, URI> uri,
            String idempotencyKey,
            Object body,
            ParameterizedTypeReference<ApiResponse<T>> type) {
        return call(() -> {
            RestClient.RequestBodySpec request =
                    restClient.post().uri(uri).header(CustomerIdHeader.NAME, customerId.toString());
            if (idempotencyKey != null) {
                request.header(IdempotencyKeyHeader.NAME, idempotencyKey);
            }
            if (body != null) {
                request.body(body);
            }
            return ServiceClients.data(request.retrieve().body(type));
        });
    }

    // 서킷이 열렸거나 상한이 차면 요청을 보내지 않고 거절한다(DownstreamRejectionHandler)
    private <T> T call(Supplier<T> request) {
        return circuitBreaker.executeSupplier(() -> bulkhead.executeSupplier(() -> withoutRequestDetails(request)));
    }

    // 함정: RestClient 예외 메시지에는 요청 주소(경로의 계좌번호)와 응답 일부가 들어 있다. 서킷 라이브러리는 DEBUG 로 예외를 찍는다
    // 결과 모름의 종류(5xx·규격 밖 4xx·I/O)는 그대로 두고 메시지만 지운다
    private static <T> T withoutRequestDetails(Supplier<T> request) {
        try {
            return request.get();
        } catch (HttpServerErrorException e) {
            throw new HttpServerErrorException(e.getStatusCode());
        } catch (HttpClientErrorException e) {
            throw new HttpClientErrorException(e.getStatusCode());
        } catch (ResourceAccessException e) {
            throw new ResourceAccessException(
                    "I/O error calling downstream service", e.getCause() instanceof IOException io ? io : null);
        } catch (RestClientException e) {
            throw new RestClientException("downstream response not usable");
        }
    }
}
