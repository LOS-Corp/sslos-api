package com.laundry.assisted;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tính tiền giặt hộ theo nhóm đồ (§4.2), không cần DB. */
class LaundryPricingTest {

    static final BigDecimal MIN = new BigDecimal("3.0");
    static final BigDecimal STEP = new BigDecimal("0.5");

    private static LaundryPricing.ItemInput kg(String name, String kg, long price) {
        return new LaundryPricing.ItemInput(LaundryPricing.LineType.WEIGHT, name, new BigDecimal(kg), price);
    }

    private static LaundryPricing.ItemInput pieces(String name, int count, long price) {
        return new LaundryPricing.ItemInput(LaundryPricing.LineType.SPECIAL_ITEM, name, BigDecimal.valueOf(count), price);
    }

    @Test
    void eachWeightGroupRoundsUpToStep() {
        assertThat(LaundryPricing.billableWeight(new BigDecimal("3.2"), STEP)).isEqualByComparingTo("3.5");
        assertThat(LaundryPricing.billableWeight(new BigDecimal("4.5"), STEP)).isEqualByComparingTo("4.5");
        assertThat(LaundryPricing.billableWeight(new BigDecimal("1.1"), STEP)).isEqualByComparingTo("1.5");
        assertThat(LaundryPricing.billableWeight(new BigDecimal("4.51"), STEP)).isEqualByComparingTo("5.0");
    }

    @Test
    void minimumAmountAddsFixedExpressFee() {
        assertThat(LaundryPricing.minimumAmount(MIN, 18_000, 0)).isEqualTo(54_000);
        assertThat(LaundryPricing.minimumAmount(MIN, 18_000, 20_000)).isEqualTo(74_000);
    }

    @Test
    void quoteSumsWeightGroupsPiecesSetsAndFixedExpressFee() {
        List<LaundryPricing.ItemInput> items = new ArrayList<>();
        items.add(kg("Quần áo thường", "3.2", 18_000));
        items.add(kg("Khăn", "1.1", 20_000));
        items.add(pieces("Chăn bông, chăn lông vũ", 1, 80_000));
        items.add(pieces("Ga giường, vỏ gối (theo bộ)", 2, 35_000));
        items.add(new LaundryPricing.ItemInput(LaundryPricing.LineType.REJECTED_ITEM, "Áo da", BigDecimal.ONE, 0));

        LaundryPricing.Quote q = LaundryPricing.quote(STEP, 20_000, 0, 74_000, items);

        // 3,5 kg x 18.000 = 63.000; 1,5 kg x 20.000 = 30.000; chăn 80.000; 2 bộ x 35.000 = 70.000; phụ phí 20.000
        assertThat(q.getBillableWeightKg()).isEqualByComparingTo("5.0");
        assertThat(q.getAmount()).isEqualTo(263_000);
        List<LaundryPricing.LineType> types = new ArrayList<>();
        for (LaundryPricing.Line line : q.getLines()) {
            types.add(line.getType());
        }
        assertThat(types).containsExactly(LaundryPricing.LineType.WEIGHT, LaundryPricing.LineType.WEIGHT,
                LaundryPricing.LineType.SPECIAL_ITEM, LaundryPricing.LineType.SPECIAL_ITEM,
                LaundryPricing.LineType.REJECTED_ITEM, LaundryPricing.LineType.EXPRESS_SURCHARGE);
        assertThat(q.getLines().get(0).getDescription()).isEqualTo("Quần áo thường 3.5 kg");
        assertThat(q.getLines().get(4).getAmount()).isZero();
        assertThat(q.getLines().get(5).getAmount()).isEqualTo(20_000);
    }

    @Test
    void ordersBookedBeforeTheChangeKeepTheirPercentSurcharge() {
        List<LaundryPricing.ItemInput> items = new ArrayList<>();
        items.add(kg("Giặt sấy", "4.2", 12_000));
        LaundryPricing.Quote q = LaundryPricing.quote(STEP, 0, 50, 54_000, items);
        // 4,5 kg x 12.000 = 54.000; phụ phí 50% = 27.000
        assertThat(q.getAmount()).isEqualTo(81_000);
        assertThat(q.getLines().get(1).getDescription()).isEqualTo("Phụ phí giặt nhanh 50%");
    }

    @Test
    void quoteNeverBelowPrepaidMinimum() {
        List<LaundryPricing.ItemInput> items = new ArrayList<>();
        items.add(kg("Quần áo thường", "1.0", 18_000));
        LaundryPricing.Quote q = LaundryPricing.quote(STEP, 0, 0, 54_000, items);
        assertThat(q.getAmount()).isEqualTo(54_000);
    }

    @Test
    void rejectsQuotesWithNothingToWashAndFractionalPieces() {
        final List<LaundryPricing.ItemInput> onlyIroning = new ArrayList<>();
        onlyIroning.add(new LaundryPricing.ItemInput(LaundryPricing.LineType.IRONING, "Ủi", BigDecimal.ONE, 5_000));
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                LaundryPricing.quote(STEP, 0, 0, 54_000, onlyIroning);
            }
        }).isInstanceOf(IllegalArgumentException.class);

        final List<LaundryPricing.ItemInput> halfBlanket = new ArrayList<>();
        halfBlanket.add(new LaundryPricing.ItemInput(LaundryPricing.LineType.SPECIAL_ITEM, "Gấu bông", new BigDecimal("1.5"), 50_000));
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                LaundryPricing.quote(STEP, 0, 0, 54_000, halfBlanket);
            }
        }).isInstanceOf(IllegalArgumentException.class);

        final List<LaundryPricing.ItemInput> zero = new ArrayList<>();
        zero.add(kg("Khăn", "0", 20_000));
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                LaundryPricing.quote(STEP, 0, 0, 54_000, zero);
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
