package com.pocketbank.transfer;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

// 계정계 보류 API. 보류 번호는 송금 건 번호이고, 모두 그 번호로 멱등하다. 예외의 뜻은 ServiceClients 와 같다
// 함정: 결과 모름(RestClientException)이면 같은 번호로 다시 부르거나 무효(voidHold)로 확정한다
interface AccountHolds {

    // 계정계가 customerId 로 계좌 주인을 확인한다. 남의 계좌면 ACCOUNT_NOT_FOUND
    Hold place(UUID holdId, UUID customerId, String accountNumber, BigDecimal amount);

    Hold settle(UUID holdId);

    Hold release(UUID holdId);

    // 묶이지 않았으면 무효로 남겨 앞으로도 묶이지 않게 한다. 이미 묶였으면 그 보류를 돌려준다
    Hold voidHold(UUID holdId);

    // heldBefore 전에 묶여 아직 HELD 인 보류 번호(오래된 순 최대 1000개)
    List<UUID> heldBefore(Instant heldBefore);

    // amount 는 계정계가 원 단위로 정규화한 금액이다. VOIDED 는 묶은 적이 없어 null
    record Hold(UUID holdId, Status status, BigDecimal amount) {}

    enum Status {
        HELD,
        SETTLED,
        RELEASED,
        VOIDED
    }
}
