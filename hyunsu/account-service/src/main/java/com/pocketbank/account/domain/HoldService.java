package com.pocketbank.account.domain;

import com.pocketbank.account.HoldResult;
import com.pocketbank.account.HoldStatus;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// 지급 보류: 묶기·확정·해제·무효. 모두 보류 번호로 멱등하다(같은 번호로 다시 부르면 지금 상태를 돌려준다)
// 다른 서비스가 네트워크 너머에서 부르는 걸 전제로 한다. 응답을 못 받은 쪽은 같은 번호로 다시 부르면 된다
@Service
public class HoldService {

    private final AccountRepository accountRepository;
    private final PaymentHoldRepository paymentHoldRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final DailyTransferLimit dailyTransferLimit;
    private final BusinessCalendar businessCalendar;
    private final JdbcClient jdbcClient;
    private final Clock clock;

    public HoldService(
            AccountRepository accountRepository,
            PaymentHoldRepository paymentHoldRepository,
            JournalEntryRepository journalEntryRepository,
            DailyTransferLimit dailyTransferLimit,
            BusinessCalendar businessCalendar,
            JdbcClient jdbcClient,
            Clock clock) {
        this.accountRepository = accountRepository;
        this.paymentHoldRepository = paymentHoldRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.dailyTransferLimit = dailyTransferLimit;
        this.businessCalendar = businessCalendar;
        this.jdbcClient = jdbcClient;
        this.clock = clock;
    }

    // 지급 가능 잔액을 확인하고 묶는다. 타행 송금은 일일 이체 한도에 들어간다
    // 계좌를 먼저 잠근 뒤 같은 번호의 보류를 찾는다. 같은 번호가 동시에 와도 계좌 잠금에서 줄을 서 한 번만 묶는다
    // 함정: 무효 기록(voidHold)은 계좌를 잠그지 않는다. 그 사이에 끼면 보류 번호 유니크 제약이 막아 HOLD_VOIDED 로 거절한다
    @Transactional
    public HoldResult place(UUID holdId, String accountNumber, BigDecimal amount) {
        AccountEntity account = accountRepository
                .findForUpdateByAccountNumber(accountNumber)
                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
        Optional<PaymentHoldEntity> existing = paymentHoldRepository.findByHoldId(holdId);
        if (existing.isPresent()) {
            if (existing.get().getStatus() == HoldStatus.VOIDED) {
                throw new BusinessException(ErrorCode.HOLD_VOIDED);
            }
            // 같은 번호로 다른 계좌·금액이 오면 다른 요청이다. 앞 보류를 돌려주면 부르는 쪽이 다른 돈이 묶인 줄 안다
            if (!existing.get().getAccountId().equals(account.getId())
                    || existing.get().getAmount().compareTo(amount) != 0) {
                throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
            }
            return toResult(existing.get());
        }
        BigDecimal won = account.hold(amount);
        Instant now = Instant.now(clock);
        dailyTransferLimit.check(account.getId(), won, now);
        try {
            return toResult(
                    paymentHoldRepository.saveAndFlush(PaymentHoldEntity.hold(holdId, account.getId(), won, now)));
        } catch (DataIntegrityViolationException e) {
            if (isHoldIdConflict(e)) {
                throw new BusinessException(ErrorCode.HOLD_VOIDED);
            }
            throw e;
        }
    }

    // 묶기 전에 그 보류 번호를 무효로 남긴다. 이미 있으면 그대로 돌려준다(묶였으면 HELD 등, 이미 무효면 VOIDED)
    // 부르는 쪽(복구 작업)은 VOIDED 를 받아야 "돈이 묶이지 않았고 앞으로도 묶이지 않는다"고 확정할 수 있다
    // JdbcClient 인 이유: INSERT … ON CONFLICT DO NOTHING 은 JPQL 로 못 쓴다. 묶기가 먼저 INSERT 했으면 그 커밋을 기다렸다 그 행을 읽는다
    @Transactional
    public HoldResult voidHold(UUID holdId) {
        jdbcClient
                .sql("INSERT INTO payment_holds (hold_id, status, completed_at) VALUES (:holdId, 'VOIDED', :now)"
                        + " ON CONFLICT (hold_id) DO NOTHING")
                .param("holdId", holdId)
                .param("now", Timestamp.from(Instant.now(clock)))
                .update();
        return paymentHoldRepository
                .findByHoldId(holdId)
                .map(HoldService::toResult)
                .orElseThrow(() -> new IllegalStateException("hold vanished after void: " + holdId));
    }

    // 묶은 돈이 실제로 나간다: 잔액·보류 차감 + 전표(고객예금 차변 / 타행환 미결제 대변)
    // 잠금 순서: 보류 → 계좌 → 영업일
    @Transactional
    public HoldResult settle(UUID holdId) {
        PaymentHoldEntity hold = lockHold(holdId);
        switch (hold.getStatus()) {
            case SETTLED -> {}
            case RELEASED, VOIDED ->
                throw new IllegalStateException("hold cannot be settled: " + holdId + " " + hold.getStatus());
            case HELD -> {
                AccountEntity account = lockAccount(hold.getAccountId());
                Instant now = Instant.now(clock);
                account.settleHold(hold.getAmount());
                LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
                JournalEntryEntity entry = journalEntryRepository.save(
                        JournalEntryEntity.interbankTransfer(account.getId(), hold.getAmount(), now, accountingDate));
                hold.settle(entry.getId(), now);
            }
        }
        return toResult(hold);
    }

    // 무효 기록은 묶은 돈이 없어 풀 것도 없다
    @Transactional
    public HoldResult release(UUID holdId) {
        PaymentHoldEntity hold = lockHold(holdId);
        switch (hold.getStatus()) {
            case RELEASED, VOIDED -> {}
            case SETTLED -> throw new IllegalStateException("settled hold cannot be released: " + holdId);
            case HELD -> {
                AccountEntity account = lockAccount(hold.getAccountId());
                account.releaseHold(hold.getAmount());
                hold.release(Instant.now(clock));
            }
        }
        return toResult(hold);
    }

    // 오래 묶여 있는 보류 번호. 대외계가 자기 송금 건과 맞춰 본다(교차 대사)
    @Transactional(readOnly = true)
    public List<UUID> findHeldBefore(Instant heldBefore) {
        return paymentHoldRepository
                .findTop1000ByStatusAndHeldAtBeforeOrderByHeldAt(HoldStatus.HELD, heldBefore)
                .stream()
                .map(PaymentHoldEntity::getHoldId)
                .toList();
    }

    private PaymentHoldEntity lockHold(UUID holdId) {
        return paymentHoldRepository
                .findForUpdateByHoldId(holdId)
                .orElseThrow(() -> new IllegalStateException("hold not found: " + holdId));
    }

    private AccountEntity lockAccount(long accountId) {
        return accountRepository
                .findForUpdateById(accountId)
                .orElseThrow(() -> new IllegalStateException("hold points to a missing account"));
    }

    private static boolean isHoldIdConflict(DataIntegrityViolationException e) {
        return e.getMostSpecificCause() instanceof SQLException sql
                && "23505".equals(sql.getSQLState())
                && sql.getMessage().contains("uq_payment_holds_hold_id");
    }

    private static HoldResult toResult(PaymentHoldEntity hold) {
        return new HoldResult(hold.getHoldId(), hold.getStatus(), hold.getAmount());
    }
}
