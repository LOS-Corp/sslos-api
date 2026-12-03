package com.laundry.assisted;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tính tiền giặt hộ (§4.2), không cần DB. */
class LaundryPricingTest {

    static final BigDecimal MIN = new BigDecimal("3.0");
    static final BigDecimal STEP = new BigDecimal("0.5");

    @Test
    void billableWeightRoundsUpToStepAndNotBelowMinimum() {
        assertThat(LaundryPricing.billableWeight(new BigDecimal("3.2"), MIN, STEP)).isEqualByComparingTo("3.5");
        assertThat(LaundryPricing.billableWeight(new BigDecimal("4.5"), MIN, STEP)).isEqualByComparingTo("4.5");
        assertThat(LaundryPricing.billableWeight(new BigDecimal("1.1"), MIN, STEP)).isEqualByComparingTo("3.0");
        assertThat(LaundryPricing.billableWeight(new BigDecimal("4.51"), MIN, STEP)).isEqualByComparingTo("5.0");
    }

    @Test
    void minimumAmountIncludesExpressSurcharge() {
        assertThat(LaundryPricing.minimumAmount(MIN, 12_000, 0)).isEqualTo(36_000);
        assertThat(LaundryPricing.minimumAmount(MIN, 12_000, 50)).isEqualTo(54_000);
    }

    @Test
    void quoteAddsItemsSurchargeAndKeepsRejectedAtZero() {
        LaundryPricing.Quote q = LaundryPricing.quote(new BigDecimal("4.2"), MIN, STEP, 12_000, 50, 54_000, List.of(
                new LaundryPricing.ItemInput(LaundryPricing.LineType.SPECIAL_ITEM, "Chăn", BigDecimal.ONE, 40_000),
                new LaundryPricing.ItemInput(LaundryPricing.LineType.REJECTED_ITEM, "Áo da", BigDecimal.ONE, 0)));
        // 4,5 kg x 12.000 = 54.000; + chăn 40.000 = 94.000; phụ phí 50% = 47.000
        assertThat(q.getBillableWeightKg()).isEqualByComparingTo("4.5");
        assertThat(q.getAmount()).isEqualTo(141_000);
        Function<LaundryPricing.Line, LaundryPricing.LineType> lineType =
                new Function<LaundryPricing.Line, LaundryPricing.LineType>() {
                    @Override
                    public LaundryPricing.LineType apply(LaundryPricing.Line line) {
                        return line.getType();
                    }
                };
        assertThat(q.getLines()).extracting(lineType).containsExactly(LaundryPricing.LineType.WEIGHT,
                LaundryPricing.LineType.SPECIAL_ITEM, LaundryPricing.LineType.REJECTED_ITEM,
                LaundryPricing.LineType.EXPRESS_SURCHARGE);
        assertThat(q.getLines().get(2).getAmount()).isZero();
    }

    @Test
    void quoteNeverBelowPrepaidMinimum() {
        LaundryPricing.Quote q = LaundryPricing.quote(new BigDecimal("1.0"), MIN, STEP, 12_000, 0, 40_000, List.of());
        assertThat(q.getAmount()).isEqualTo(40_000);
    }

    @Test
    void rejectsNonPositiveQuantity() {
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                LaundryPricing.quote(new BigDecimal("3"), MIN, STEP, 12_000, 0, 36_000, List.of(
                        new LaundryPricing.ItemInput(LaundryPricing.LineType.IRONING, "Ủi", BigDecimal.ZERO, 5_000)));
            }
        }).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void storageFeeChargesEachStartedDay() {
        Instant free = Instant.parse("2026-12-01T00:00:00Z");
        assertThat(LaundryPricing.storageFee(free, free, 10_000)).isZero();
        assertThat(LaundryPricing.storageFee(free, free.plusSeconds(60), 10_000)).isEqualTo(10_000);
        assertThat(LaundryPricing.storageFee(free, free.plusSeconds(86_400 + 1), 10_000)).isEqualTo(20_000);
        assertThat(LaundryPricing.storageFee(free, free.plusSeconds(86_400 * 3), 0)).isZero();
    }
}
