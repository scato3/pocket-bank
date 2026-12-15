package com.pocketbank.transfer;

import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

// 계정계 보류 API 를 메모리로 흉내 낸다. 규칙은 계정계 HoldService 와 같다(멱등, 무효 번호로는 못 묶음, 지급 가능 잔액 검사)
// 실제 HTTP 응답 해석은 AccountHoldsClientTest, 실제 보류 규칙은 계정계 HoldServiceTest 가 본다
class FakeAccountHolds implements AccountHolds {

    private final Map<UUID, UUID> customers = new HashMap<>();

    private final Map<String, BigDecimal> balances = new ConcurrentHashMap<>();
    private final Map<UUID, Entry> holds = new ConcurrentHashMap<>();

    // 다음 묶기 요청 한 번은 묶기 전에 이 동작을 한다. 예외를 던지면 장애(응답 없음·락 충돌), 다른 일을 하면 경합 흉내다
    private Consumer<UUID> beforeNextPlace;
    private Consumer<UUID> afterNextPlace;
    private Supplier<RuntimeException> settleFailure;

    record Entry(String accountNumber, BigDecimal amount, Status status) {}

    // 컨텍스트를 재사용해 테스트 사이에 남은 보류·훅을 비운다
    void reset() {
        balances.clear();
        holds.clear();
        beforeNextPlace = null;
        afterNextPlace = null;
        settleFailure = null;
    }

    void open(String accountNumber, String balance) {
        balances.put(accountNumber, new BigDecimal(balance));
    }

    void beforeNextPlace(Consumer<UUID> action) {
        this.beforeNextPlace = action;
    }

    // 다음 묶기 한 번은 묶은 직후 이 동작을 한다. 요청 스레드가 묶고 멈춘 사이 복구 작업이 끼어드는 장면이다
    void afterNextPlace(Consumer<UUID> action) {
        this.afterNextPlace = action;
    }

    void failSettle(Supplier<RuntimeException> failure) {
        this.settleFailure = failure;
    }

    String balance(String accountNumber) {
        return balances.get(accountNumber).toPlainString();
    }

    String held(String accountNumber) {
        return holds.values().stream()
                .filter(h -> h.status() == Status.HELD && h.accountNumber().equals(accountNumber))
                .map(Entry::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .toPlainString();
    }

    Status statusOf(UUID holdId) {
        Entry entry = holds.get(holdId);
        return entry == null ? null : entry.status();
    }

    @Override
    public synchronized Hold place(UUID holdId, UUID customerId, String accountNumber, BigDecimal amount) {
        customers.put(holdId, customerId);
        if (beforeNextPlace != null) {
            Consumer<UUID> action = beforeNextPlace;
            beforeNextPlace = null;
            action.accept(holdId);
        }
        Entry existing = holds.get(holdId);
        if (existing != null) {
            if (existing.status() == Status.VOIDED) {
                throw new BusinessException(ErrorCode.HOLD_VOIDED);
            }
            return toHold(holdId, existing);
        }
        BigDecimal available = balances.get(accountNumber).subtract(new BigDecimal(held(accountNumber)));
        if (available.compareTo(amount) < 0) {
            throw new BusinessException(ErrorCode.INSUFFICIENT_BALANCE);
        }
        Entry entry = new Entry(accountNumber, amount, Status.HELD);
        holds.put(holdId, entry);
        if (afterNextPlace != null) {
            Consumer<UUID> action = afterNextPlace;
            afterNextPlace = null;
            action.accept(holdId);
        }
        return toHold(holdId, entry);
    }

    @Override
    public synchronized Hold settle(UUID holdId) {
        if (settleFailure != null) {
            throw settleFailure.get();
        }
        Entry entry = holds.get(holdId);
        if (entry.status() == Status.HELD) {
            balances.merge(entry.accountNumber(), entry.amount().negate(), BigDecimal::add);
            entry = new Entry(entry.accountNumber(), entry.amount(), Status.SETTLED);
            holds.put(holdId, entry);
        } else if (entry.status() != Status.SETTLED) {
            throw new IllegalStateException("hold cannot be settled: " + entry.status());
        }
        return toHold(holdId, entry);
    }

    @Override
    public synchronized Hold release(UUID holdId) {
        Entry entry = holds.get(holdId);
        if (entry.status() == Status.HELD) {
            entry = new Entry(entry.accountNumber(), entry.amount(), Status.RELEASED);
            holds.put(holdId, entry);
        } else if (entry.status() == Status.SETTLED) {
            throw new IllegalStateException("settled hold cannot be released");
        }
        return toHold(holdId, entry);
    }

    @Override
    public synchronized Hold voidHold(UUID holdId) {
        Entry entry = holds.computeIfAbsent(holdId, id -> new Entry(null, null, Status.VOIDED));
        return toHold(holdId, entry);
    }

    @Override
    public synchronized List<UUID> heldBefore(Instant heldBefore) {
        return holds.entrySet().stream()
                .filter(e -> e.getValue().status() == Status.HELD)
                .map(Map.Entry::getKey)
                .toList();
    }

    private static Hold toHold(UUID holdId, Entry entry) {
        return new Hold(holdId, entry.status(), entry.amount());
    }

    synchronized UUID customerOf(UUID holdId) {
        return customers.get(holdId);
    }
}
