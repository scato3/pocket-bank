package com.pocketbank.account.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;

import com.pocketbank.account.domain.JournalEntryEntity.EntryType;
import com.pocketbank.account.domain.JournalEntryEntity.Line;
import com.pocketbank.account.domain.JournalEntryEntity.Status;
import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
import com.pocketbank.account.domain.JournalLineEntity.Side;
import com.pocketbank.shared.BusinessErrorAssertions;
import com.pocketbank.shared.ErrorCode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class JournalEntryEntityTest {

    private static final Instant NOW = Instant.parse("2026-11-25T00:00:00Z");

    @Test
    void 입금_전표는_차변_현금과_대변_고객예금_두_줄이다() {
        JournalEntryEntity entry = JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW);

        assertThat(entry.getEntryType()).isEqualTo(EntryType.DEPOSIT);
        assertThat(entry.getPostedAt()).isEqualTo(NOW);
        assertThat(entry.getLines())
                .extracting(
                        JournalLineEntity::getLedgerAccount,
                        JournalLineEntity::getSide,
                        JournalLineEntity::getAccountId,
                        line -> line.getAmount().toPlainString())
                .containsExactly(
                        tuple(LedgerAccount.CASH, Side.DEBIT, null, "1000"),
                        tuple(LedgerAccount.CUSTOMER_DEPOSIT, Side.CREDIT, 7L, "1000"));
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

    private static final Instant LATER = NOW.plusSeconds(3600);

    @Test
    void 새_전표는_기록됨_상태이고_원전표가_없다() {
        JournalEntryEntity entry = JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW);

        assertThat(entry.getStatus()).isEqualTo(Status.POSTED);
        assertThat(entry.getReversalOf()).isNull();
    }

    @Test
    void 입금을_역분개하면_차대를_뒤집은_새_전표가_원전표를_가리키고_원전표는_취소됨이_된다() {
        JournalEntryEntity original = saved(JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW), 10L);

        JournalEntryEntity reversal = original.reverse(LATER);

        assertThat(original.getStatus()).isEqualTo(Status.REVERSED);
        assertThat(original.getLines())
                .extracting(JournalLineEntity::getSide)
                .as("원전표의 줄은 그대로")
                .containsExactly(Side.DEBIT, Side.CREDIT);
        assertThat(reversal.getEntryType()).isEqualTo(EntryType.REVERSAL);
        assertThat(reversal.getStatus()).isEqualTo(Status.POSTED);
        assertThat(reversal.getReversalOf()).isEqualTo(10L);
        assertThat(reversal.getPostedAt()).isEqualTo(LATER);
        assertThat(reversal.getLines())
                .extracting(
                        JournalLineEntity::getLedgerAccount,
                        JournalLineEntity::getSide,
                        JournalLineEntity::getAccountId,
                        line -> line.getAmount().toPlainString())
                .containsExactly(
                        tuple(LedgerAccount.CASH, Side.CREDIT, null, "1000"),
                        tuple(LedgerAccount.CUSTOMER_DEPOSIT, Side.DEBIT, 7L, "1000"));
    }

    @Test
    void 이체를_역분개하면_보낸_계좌로_돌아오는_전표가_된다() {
        JournalEntryEntity original = saved(JournalEntryEntity.transfer(7L, 8L, new BigDecimal("300"), NOW), 10L);

        assertThat(original.reverse(LATER).getLines())
                .extracting(JournalLineEntity::getSide, JournalLineEntity::getAccountId)
                .containsExactly(tuple(Side.CREDIT, 7L), tuple(Side.DEBIT, 8L));
    }

    @Test
    void 이미_취소된_전표는_다시_취소할_수_없다() {
        JournalEntryEntity original = saved(JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW), 10L);
        original.reverse(LATER);

        BusinessErrorAssertions.assertRejected(() -> original.reverse(LATER), ErrorCode.TRANSACTION_ALREADY_CANCELED);
    }

    @Test
    void 역분개_전표는_취소할_수_없고_상태도_그대로다() {
        JournalEntryEntity reversal = saved(
                saved(JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW), 10L)
                        .reverse(LATER),
                11L);

        BusinessErrorAssertions.assertRejected(() -> reversal.reverse(LATER), ErrorCode.TRANSACTION_NOT_CANCELABLE);
        assertThat(reversal.getStatus()).isEqualTo(Status.POSTED);
    }

    @Test
    void 저장하지_않은_전표는_역분개할_수_없다() {
        // 원전표 번호(reversal_of)가 없어 DB 제약에 걸린다. 서버 순서 오류라 업무 오류가 아니다
        JournalEntryEntity unsaved = JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW);

        assertThatThrownBy(() -> unsaved.reverse(LATER)).isInstanceOf(IllegalStateException.class);
        assertThat(unsaved.getStatus()).isEqualTo(Status.POSTED);
    }

    @Test
    void 역분개_전표는_원전표_없이_만들_수_없다() {
        List<Line> lines = List.of(
                new Line(LedgerAccount.CASH, null, Side.CREDIT, new BigDecimal("1000")),
                new Line(LedgerAccount.CUSTOMER_DEPOSIT, 7L, Side.DEBIT, new BigDecimal("1000")));

        assertThatThrownBy(() -> JournalEntryEntity.of(EntryType.REVERSAL, NOW, lines))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // id 는 DB(IDENTITY)가 정해 저장 전에는 비어 있다. 단위 테스트는 저장된 것처럼 넣는다
    private static JournalEntryEntity saved(JournalEntryEntity entry, long id) {
        ReflectionTestUtils.setField(entry, "id", id);
        return entry;
    }

    @Test
    void 차변과_대변은_서로_반대다() {
        assertThat(Side.DEBIT.opposite()).isEqualTo(Side.CREDIT);
        assertThat(Side.CREDIT.opposite()).isEqualTo(Side.DEBIT);
    }

    @Test
    void 전표마다_밖에_내보낼_거래번호가_따로_생긴다() {
        // 역분개도 원전표와 다른 자기 번호를 받는다
        JournalEntryEntity first = saved(JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW), 10L);
        JournalEntryEntity second = JournalEntryEntity.deposit(7L, new BigDecimal("1000"), NOW);
        JournalEntryEntity reversal = first.reverse(LATER);

        assertThat(List.of(first.getPublicId(), second.getPublicId(), reversal.getPublicId()))
                .doesNotContainNull()
                .doesNotHaveDuplicates();
    }
}
