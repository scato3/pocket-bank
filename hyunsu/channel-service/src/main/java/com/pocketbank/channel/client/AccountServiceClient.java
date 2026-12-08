package com.pocketbank.channel.client;

// 계정계 내부 API(/internal/accounts)
public class AccountServiceClient extends DownstreamClient {

    AccountServiceClient(DownstreamProperties.Endpoint endpoint) {
        super(endpoint);
    }
}
