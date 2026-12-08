package com.pocketbank.account;

import java.math.BigDecimal;
import java.time.Instant;

// 계정계가 다른 모듈에 돌려주는 계좌 정보. 엔티티 대신 이 값을 넘겨서 DB 구조가 모듈 간 약속이 되지 않게 한다
// 내부 id 는 싣지 않는다
public record AccountResult(
        String accountNumber, String ownerName, BigDecimal balance, AccountStatus status, Instant openedAt) {}
