package com.pocketbank.account.domain;

import com.pocketbank.account.HoldResult;
import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// 지급 보류: 묶기·확정·해제. 셋 다 보류 번호로 멱등하다(같은 번호로 다시 부르면 지금 상태를 돌려준다)
// 다른 서비스가 네트워크 너머에서 부르는 걸 전제로 한다. 응답을 못 받은 쪽은 같은 번호로 다시 부르면 된다
@Service
public class HoldService {

    private final AccountRepository accountRepository;
    private final PaymentHoldRepository paymentHoldRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final DailyTransferLimit dailyTransferLimit;
    private final BusinessCalendar businessCalendar;
    private final Clock clock;

    public HoldService(
            AccountRepository accountRepository,
            PaymentHoldRepository paymentHoldRepository,
            JournalEntryRepository journalEntryRepository,
            DailyTransferLimit dailyTransferLimit,
            BusinessCalendar businessCalendar,
            Clock clock) {
        this.accountRepository = accountRepository;
        this.paymentHoldRepository = paymentHoldRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.dailyTransferLimit = dailyTransferLimit;
        this.businessCalendar = businessCalendar;
        this.clock = clock;
    }

    // 지급 가능 잔액을 확인하고 묶는다. 타행 송금은 일일 이체 한도에 들어간다
    // 계좌를 먼저 잠근 뒤 같은 번호의 보류를 찾는다. 같은 번호가 동시에 와도 계좌 잠금에서 줄을 서 한 번만 묶는다
    @Transactional
    public HoldResult place(UUID holdId, String accountNumber, BigDecimal amount) {
        AccountEntity account = accountRepository
                .findForUpdateByAccountNumber(accountNumber)
                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
        Optional<PaymentHoldEntity> existing = paymentHoldRepository.findByHoldId(holdId);
        if (existing.isPresent()) {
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
        PaymentHoldEntity hold = paymentHoldRepository.save(PaymentHoldEntity.hold(holdId, account.getId(), won, now));
        return toResult(hold);
    }

    // 묶은 돈이 실제로 나간다: 잔액·보류 차감 + 전표(고객예금 차변 / 타행환 미결제 대변)
    // 잠금 순서: 보류 → 계좌 → 영업일
    @Transactional
    public HoldResult settle(UUID holdId) {
        PaymentHoldEntity hold = lockHold(holdId);
        AccountEntity account = lockAccount(hold.getAccountId());
        switch (hold.getStatus()) {
            case SETTLED -> {}
            case RELEASED -> throw new IllegalStateException("released hold cannot be settled: " + holdId);
            case HELD -> {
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

    @Transactional
    public HoldResult release(UUID holdId) {
        PaymentHoldEntity hold = lockHold(holdId);
        AccountEntity account = lockAccount(hold.getAccountId());
        switch (hold.getStatus()) {
            case RELEASED -> {}
            case SETTLED -> throw new IllegalStateException("settled hold cannot be released: " + holdId);
            case HELD -> {
                account.releaseHold(hold.getAmount());
                hold.release(Instant.now(clock));
            }
        }
        return toResult(hold);
    }

    @Transactional(readOnly = true)
    public Optional<HoldResult> find(UUID holdId) {
        return paymentHoldRepository.findByHoldId(holdId).map(HoldService::toResult);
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

    private static HoldResult toResult(PaymentHoldEntity hold) {
        return new HoldResult(hold.getHoldId(), hold.getStatus(), hold.getAmount());
    }
}
