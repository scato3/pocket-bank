package com.pocketbank.account.domain;

import static com.pocketbank.account.domain.AccountFixtures.openWith;
import static com.pocketbank.shared.BusinessErrorAssertions.assertRejected;
import static org.assertj.core.api.Assertions.assertThat;

import com.pocketbank.TestAccounts;
import com.pocketbank.account.HoldResult;
import com.pocketbank.account.HoldStatus;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

// 대외계 복구 작업의 무효 기록(voidHold)과 늦게 온 묶기(place)가 겹치는 두 순서. 무효 기록은 계좌를 잠그지 않아 보류 번호 유니크 제약이 순서를 정한다
// 어느 순서든 "무효인데 돈이 묶임"이 남으면 안 된다. 그 보류는 아무도 풀지 않는다
@DataJpaTest
@Import(AccountDomainTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Timeout(60)
class HoldVoidRaceTest {

    @Autowired
    AccountService accountService;

    @Autowired
    HoldService holdService;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    JdbcClient jdbcClient;

    final List<String> committedAccounts = new ArrayList<>();

    @AfterEach
    void 커밋된_계좌_지우기() {
        TestAccounts.deleteAll(committedAccounts);
    }

    @Test
    void 무효_기록이_커밋되기_전에_묶기가_같은_번호를_넣으면_그_커밋을_기다렸다_HOLD_VOIDED로_거절한다() throws Exception {
        String account = open("1000");
        UUID holdId = UUID.randomUUID();
        CompletableFuture<HoldResult> placing = new CompletableFuture<>();

        // 무효 기록을 넣고 커밋하지 않은 채 잡아 둔다. 묶기는 "같은 번호 없음"을 보고(커밋 전이라 안 보인다) INSERT 에서 기다린다
        inTransaction(() -> {
            holdService.voidHold(holdId);
            CompletableFuture.runAsync(() -> {
                try {
                    placing.complete(holdService.place(holdId, account, new BigDecimal("700")));
                } catch (RuntimeException e) {
                    placing.completeExceptionally(e);
                }
            });
            pause();
            assertThat(placing).isNotDone();
        });

        assertRejected(() -> join(placing), ErrorCode.HOLD_VOIDED);
        assertThat(statusOf(holdId)).isEqualTo("VOIDED");
        assertThat(heldAmount(account)).isEqualTo("0");
    }

    @Test
    void 묶기가_커밋되기_전에_무효가_오면_그_커밋을_기다렸다_HELD를_돌려준다() throws Exception {
        String account = open("1000");
        UUID holdId = UUID.randomUUID();
        CompletableFuture<HoldResult> voiding = new CompletableFuture<>();

        // 묶기를 커밋하지 않은 채 잡아 둔다. 무효 기록의 INSERT … ON CONFLICT 는 그 커밋을 기다렸다 묶인 보류를 읽어야 한다
        inTransaction(() -> {
            holdService.place(holdId, account, new BigDecimal("700"));
            CompletableFuture.runAsync(() -> {
                try {
                    voiding.complete(holdService.voidHold(holdId));
                } catch (RuntimeException e) {
                    voiding.completeExceptionally(e);
                }
            });
            pause();
            assertThat(voiding).isNotDone();
        });

        assertThat(join(voiding).status()).isEqualTo(HoldStatus.HELD);
        assertThat(statusOf(holdId)).isEqualTo("HELD");
        assertThat(heldAmount(account)).isEqualTo("700");
    }

    private void inTransaction(Runnable work) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> work.run());
    }

    // 다른 스레드의 요청이 DB 잠금에서 기다리기 시작할 시간
    private static void pause() {
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static HoldResult join(CompletableFuture<HoldResult> future) {
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw (RuntimeException) e.getCause();
        } catch (InterruptedException | TimeoutException e) {
            throw new IllegalStateException(e);
        }
    }

    private String open(String amount) {
        String account = openWith(accountService, amount);
        committedAccounts.add(account);
        return account;
    }

    private String statusOf(UUID holdId) {
        return jdbcClient
                .sql("SELECT status FROM payment_holds WHERE hold_id = :id")
                .param("id", holdId)
                .query(String.class)
                .single();
    }

    private String heldAmount(String account) {
        return jdbcClient
                .sql("SELECT held_amount::text FROM accounts WHERE account_number = :no")
                .param("no", account)
                .query(String.class)
                .single();
    }
}
