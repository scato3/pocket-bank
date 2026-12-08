package com.pocketbank.channel.client;

import com.pocketbank.shared.ApiResponse;
import com.pocketbank.shared.IdempotencyKeyHeader;
import com.pocketbank.shared.ServiceClients;
import java.net.URI;
import java.util.function.Function;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriBuilder;

// 내부 서비스 하나를 부르는 창구. 받은 ApiResponse 의 data 만 꺼낸다(업무 오류·결과 모름의 구분은 ServiceClients)
public class DownstreamClient {

    private final RestClient restClient;

    DownstreamClient(DownstreamProperties.Endpoint endpoint) {
        this.restClient = ServiceClients.create(endpoint.baseUrl(), endpoint.connectTimeout(), endpoint.readTimeout());
    }

    public <T> T get(Function<UriBuilder, URI> uri, ParameterizedTypeReference<ApiResponse<T>> type) {
        return ServiceClients.data(restClient.get().uri(uri).retrieve().body(type));
    }

    // idempotencyKey 가 null 이면 헤더를 싣지 않는다(상태 변경처럼 다시 보내도 결과가 같은 요청)
    public <T> T post(
            Function<UriBuilder, URI> uri,
            String idempotencyKey,
            Object body,
            ParameterizedTypeReference<ApiResponse<T>> type) {
        RestClient.RequestBodySpec request = restClient.post().uri(uri);
        if (idempotencyKey != null) {
            request.header(IdempotencyKeyHeader.NAME, idempotencyKey);
        }
        if (body != null) {
            request.body(body);
        }
        return ServiceClients.data(request.retrieve().body(type));
    }
}
