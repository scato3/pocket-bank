package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;

import com.pocketbank.account.domain.JournalEntryEntity.EntryType;
import com.pocketbank.account.domain.JournalEntryEntity.Line;
import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
import com.pocketbank.account.domain.JournalLineEntity.Side;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class JournalEntryEntityTest {

    private static final Instant NOW = Instant.parse("2026-11-25T00:00:00Z");

    @Test
    void 입금_전표는_차변_현금과_대변_고객예금_두_줄이다() {
        JournalEntryEntity entry = JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW);

        assertThat(entry.getEntryType()).isEqualTo(EntryType.DEPOSIT);
        assertThat(entry.getPostedAt()).isEqualTo(NOW);
        List<JournalLineEntity> lines = entry.getLines();
        assertThat(lines).hasSize(2);

        JournalLineEntity cash = lines.get(0);
        assertThat(cash.getLedgerAccount()).isEqualTo(LedgerAccount.CASH);
        assertThat(cash.getSide()).isEqualTo(Side.DEBIT);
        assertThat(cash.getAccountId()).isNull();
        assertThat(cash.getAmount()).isEqualByComparingTo("1000");

        JournalLineEntity deposit = lines.get(1);
        assertThat(deposit.getLedgerAccount()).isEqualTo(LedgerAccount.CUSTOMER_DEPOSIT);
        assertThat(deposit.getSide()).isEqualTo(Side.CREDIT);
        assertThat(deposit.getAccountId()).isEqualTo(7L);
        assertThat(deposit.getAmount()).isEqualByComparingTo("1000");
    }

    @Test
    void 출금_전표는_차변_고객예금과_대변_현금_두_줄이다() {
        JournalEntryEntity entry = JournalEntryEntity.withdrawal(7L, new BigDecimal("300"), NOW);

        assertThat(entry.getEntryType()).isEqualTo(EntryType.WITHDRAWAL);
        assertThat(entry.getLines())
                .extracting(
                        JournalLineEntity::getLedgerAccount,
                        JournalLineEntity::getSide,
                        JournalLineEntity::getAccountId,
                        line -> line.getAmount().toPlainString())
                .containsExactly(
                        tuple(LedgerAccount.CUSTOMER_DEPOSIT, Side.DEBIT, 7L, "300"),
                        tuple(LedgerAccount.CASH, Side.CREDIT, null, "300"));
    }

    @Test
    void 이체_전표는_차변_보내는_고객예금과_대변_받는_고객예금_두_줄이다() {
        JournalEntryEntity entry = JournalEntryEntity.transfer(7L, 8L, new BigDecimal("300"), NOW);

        assertThat(entry.getEntryType()).isEqualTo(EntryType.TRANSFER);
        assertThat(entry.getLines())
                .extracting(
                        JournalLineEntity::getLedgerAccount,
                        JournalLineEntity::getSide,
                        JournalLineEntity::getAccountId,
                        line -> line.getAmount().toPlainString())
                .containsExactly(
                        tuple(LedgerAccount.CUSTOMER_DEPOSIT, Side.DEBIT, 7L, "300"),
                        tuple(LedgerAccount.CUSTOMER_DEPOSIT, Side.CREDIT, 8L, "300"));
    }

    @Test
    void 같은_계좌로는_이체_전표를_만들_수_없다() {
        assertThatThrownBy(() -> JournalEntryEntity.transfer(7L, 7L, new BigDecimal("300"), NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 줄은_자기_전표를_가리킨다() {
        // 외래 키(journal_entry_id)는 줄 쪽이 저장한다. 줄에 전표를 이어 주지 않으면 INSERT 가 NOT NULL 로 실패한다
        JournalEntryEntity entry = JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW);

        assertThat(entry.getLines())
                .allSatisfy(line -> assertThat(line.getJournalEntry()).isSameAs(entry));
    }

    @Test
    void 전표_시각은_마이크로초까지만_남긴다() {
        JournalEntryEntity entry =
                JournalEntryEntity.deposit(7L, new BigDecimal("1000"), Instant.parse("2026-11-25T01:02:03.123456789Z"));

        assertThat(entry.getPostedAt()).isEqualTo(Instant.parse("2026-11-25T01:02:03.123456Z"));
    }

    @Test
    void 밖에서_줄_목록을_바꿀_수_없다() {
        // 원장은 추가만 한다. 받은 목록으로 줄을 빼거나 넣을 수 있으면 저장 전 전표가 몰래 바뀐다
        JournalEntryEntity entry = JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW);

        assertThatThrownBy(() -> entry.getLines().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void 금액이나_시각이_없으면_만들_수_없다() {
        assertThatThrownBy(() -> JournalEntryEntity.deposit(7L, null, NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JournalEntryEntity.deposit(7L, new BigDecimal("1000"), null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 차변과_대변_합계가_다르면_전표를_만들_수_없다() {
        assertThatThrownBy(() -> JournalEntryEntity.of(
                        EntryType.DEPOSIT,
                        NOW,
                        List.of(
                                line(LedgerAccount.CASH, Side.DEBIT, "1000"),
                                line(LedgerAccount.CUSTOMER_DEPOSIT, Side.CREDIT, "900"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not balanced");
    }

    @Test
    void 줄이_없거나_한쪽만_있으면_전표를_만들_수_없다() {
        assertThatThrownBy(() -> JournalEntryEntity.of(EntryType.DEPOSIT, NOW, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JournalEntryEntity.of(
                        EntryType.DEPOSIT, NOW, List.of(line(LedgerAccount.CASH, Side.DEBIT, "1000"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 금액이_0_이하인_줄로는_차대를_맞춰도_전표를_만들_수_없다() {
        // 음수 줄을 섞으면 합계는 맞출 수 있다
        assertThatThrownBy(() -> JournalEntryEntity.of(
                        EntryType.DEPOSIT,
                        NOW,
                        List.of(
                                line(LedgerAccount.CASH, Side.DEBIT, "1000"),
                                line(LedgerAccount.CASH, Side.DEBIT, "-1000"),
                                line(LedgerAccount.CUSTOMER_DEPOSIT, Side.CREDIT, "0"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 표현이_달라도_같은_금액이면_차대가_맞는다() {
        // equals 는 scale 까지 비교해 1000 과 1000.0 을 다르다고 본다(1.0E+3 은 0 에 더하면 scale 0 이 되어 못 잡는다)
        JournalEntryEntity entry = JournalEntryEntity.of(
                EntryType.DEPOSIT,
                NOW,
                List.of(
                        line(LedgerAccount.CASH, Side.DEBIT, "1000"),
                        line(LedgerAccount.CUSTOMER_DEPOSIT, Side.CREDIT, "1000.0")));

        assertThat(entry.getLines()).hasSize(2);
    }

    @Test
    void 원_단위가_아닌_금액은_차대를_맞춰도_전표를_만들_수_없다() {
        // 그대로 두면 DB 가 두 줄을 모두 101 로 반올림해 저장하고, 차대가 맞아 V4 트리거도 못 잡는다
        assertThatThrownBy(() -> JournalEntryEntity.of(
                        EntryType.DEPOSIT,
                        NOW,
                        List.of(
                                line(LedgerAccount.CASH, Side.DEBIT, "100.5"),
                                line(LedgerAccount.CUSTOMER_DEPOSIT, Side.CREDIT, "100.5"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 고객예금_줄에만_계좌가_있어야_한다() {
        // DB 의 ck_journal_lines_customer_deposit_account 와 같은 규칙. flush 때 DB 예외가 되기 전에 막는다
        assertThatThrownBy(() -> new Line(LedgerAccount.CUSTOMER_DEPOSIT, null, Side.CREDIT, new BigDecimal("1000")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Line(LedgerAccount.CASH, 7L, Side.DEBIT, new BigDecimal("1000")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 계정과목이나_차대_구분이나_금액이_없는_줄은_만들_수_없다() {
        assertThatThrownBy(() -> new Line(null, null, Side.DEBIT, new BigDecimal("1000")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Line(LedgerAccount.CASH, null, null, new BigDecimal("1000")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Line(LedgerAccount.CASH, null, Side.DEBIT, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 전표_종류가_없거나_줄_목록에_빈_칸이_있으면_만들_수_없다() {
        List<Line> balanced = List.of(
                line(LedgerAccount.CASH, Side.DEBIT, "1000"),
                line(LedgerAccount.CUSTOMER_DEPOSIT, Side.CREDIT, "1000"));
        assertThatThrownBy(() -> JournalEntryEntity.of(null, NOW, balanced))
                .isInstanceOf(IllegalArgumentException.class);

        List<Line> withNull = new ArrayList<>(balanced);
        withNull.add(null);
        assertThatThrownBy(() -> JournalEntryEntity.of(EntryType.DEPOSIT, NOW, withNull))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 만든_뒤_넘긴_목록을_바꿔도_전표의_줄은_그대로다() {
        List<Line> lines = new ArrayList<>(List.of(
                line(LedgerAccount.CASH, Side.DEBIT, "1000"),
                line(LedgerAccount.CUSTOMER_DEPOSIT, Side.CREDIT, "1000")));
        JournalEntryEntity entry = JournalEntryEntity.of(EntryType.DEPOSIT, NOW, lines);

        lines.add(line(LedgerAccount.CASH, Side.DEBIT, "500"));

        assertThat(entry.getLines()).hasSize(2);
    }

    private static Line line(LedgerAccount ledgerAccount, Side side, String amount) {
        Long accountId = ledgerAccount == LedgerAccount.CUSTOMER_DEPOSIT ? 7L : null;
        return new Line(ledgerAccount, accountId, side, new BigDecimal(amount));
    }
}
