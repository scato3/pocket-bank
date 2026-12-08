package com.pocketbank.account;

import java.math.BigDecimal;
import java.util.UUID;

// 보류 한 건. amount 는 원 단위로 정규화한 금액이다(VOIDED 는 묶은 적이 없어 null). 잔액은 싣지 않는다(부르는 쪽은 다른 서비스다)
public record HoldResult(UUID holdId, HoldStatus status, BigDecimal amount) {}
