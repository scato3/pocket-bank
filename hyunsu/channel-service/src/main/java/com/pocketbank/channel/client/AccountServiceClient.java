package com.pocketbank.channel.client;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;

// 계정계 내부 API(/internal/accounts)
public class AccountServiceClient extends DownstreamClient {

    AccountServiceClient(DownstreamProperties.Endpoint endpoint, CircuitBreaker circuitBreaker, Bulkhead bulkhead) {
        super(endpoint, circuitBreaker, bulkhead);
    }
}
