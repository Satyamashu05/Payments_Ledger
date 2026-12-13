package com.paymentsledger.ledger.money;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.paymentsledger.ledger.common.ApiException;

// Unit tests: the small money rules on their own, no database and no Spring.
class LedgerRulesTest {

    @Test
    void feeIsHalfAPercentAt50Bps() {
        assertThat(LedgerService.fee(20_000, 50)).isEqualTo(100); // ₹200 → ₹1
    }

    @Test
    void feeRoundsDownNeverUp() {
        assertThat(LedgerService.fee(150, 50)).isZero();     // 0.75 paise → 0
        assertThat(LedgerService.fee(399, 50)).isEqualTo(1); // 1.995 paise → 1
    }

    @Test
    void feeIsZeroWhenRateIsZero() {
        assertThat(LedgerService.fee(1_000_000, 0)).isZero();
    }

    @Test
    void largestAmountAtHighestRateDoesNotOverflow() {
        assertThat(LedgerService.fee(LedgerService.MAX_AMOUNT_PAISE, 1000)).isEqualTo(10_000_000);
    }

    @Test
    void amountMustBeBetweenOneAndTheMaximum() {
        assertThat(LedgerService.requireValidAmount(1L)).isEqualTo(1);
        assertThat(LedgerService.requireValidAmount(LedgerService.MAX_AMOUNT_PAISE))
                .isEqualTo(LedgerService.MAX_AMOUNT_PAISE);

        for (Long bad : new Long[] {null, 0L, -5L, LedgerService.MAX_AMOUNT_PAISE + 1}) {
            assertThatThrownBy(() -> LedgerService.requireValidAmount(bad))
                    .isInstanceOf(ApiException.class)
                    .extracting("code").isEqualTo("VALIDATION_FAILED");
        }
    }

    @Test
    void balancedEntriesPass() {
        LedgerService.requireSumIsZero(List.of(
                new Entry(1, "WALLET", -20_100),
                new Entry(2, "WALLET", 20_000),
                new Entry(3, "FEE", 100)));
    }

    @Test
    void unbalancedEntriesAreRejected() {
        assertThatThrownBy(() -> LedgerService.requireSumIsZero(List.of(
                new Entry(1, "WALLET", -20_000),
                new Entry(2, "WALLET", 20_001))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sameRequestGivesSameHash() {
        assertThat(RequestHash.of("TRANSFER", 1L, 2L, 500L)).isEqualTo(RequestHash.of("TRANSFER", 1L, 2L, 500L));
    }

    @Test
    void differentRequestGivesDifferentHash() {
        String original = RequestHash.of("TRANSFER", 1L, 2L, 500L);
        assertThat(RequestHash.of("TRANSFER", 1L, 2L, 501L)).isNotEqualTo(original);
        assertThat(RequestHash.of("TRANSFER", 2L, 1L, 500L)).isNotEqualTo(original);
        assertThat(RequestHash.of("TOPUP", 1L, 500L)).isNotEqualTo(original);
        assertThat(original).hasSize(64); // SHA-256 as hex
    }
}
