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

        LaundryPricing.Quote q = LaundryPricing.quote(STEP, 20_000, 0, 74_000, 54_000, MIN, items);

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
        assertThat(q.getLines().get(0).getDescription()).isEqualTo("Quần áo thường 3,5 kg");
        assertThat(q.getLines().get(4).getAmount()).isZero();
        assertThat(q.getLines().get(5).getAmount()).isEqualTo(20_000);
    }

    @Test
    void ordersBookedBeforeTheChangeKeepTheirPercentSurcharge() {
        List<LaundryPricing.ItemInput> items = new ArrayList<>();
        items.add(kg("Giặt sấy", "4.2", 12_000));
        LaundryPricing.Quote q = LaundryPricing.quote(STEP, 0, 50, 54_000, 54_000, MIN, items);
        // 4,5 kg x 12.000 = 54.000; phụ phí 50% = 27.000
        assertThat(q.getAmount()).isEqualTo(81_000);
        assertThat(q.getLines().get(1).getDescription()).isEqualTo("Phụ phí giặt nhanh 50%");
    }

    private static LaundryPricing.ItemInput ironing(int count) {
        return new LaundryPricing.ItemInput(LaundryPricing.LineType.IRONING, "Ủi", BigDecimal.valueOf(count), 15_000);
    }

    private static List<LaundryPricing.LineType> types(LaundryPricing.Quote q) {
        List<LaundryPricing.LineType> types = new ArrayList<>();
        for (LaundryPricing.Line line : q.getLines()) {
            types.add(line.getType());
        }
        return types;
    }

    @Test
    void minimumAppliesToWashingOnlyIroningIsExtra() {
        // UAT CUW-30: 2,5 kg x 18.000 = 45.000 -> bù 9.000 lên 54.000, cộng 2 ủi x 15.000 = 84.000.
        List<LaundryPricing.ItemInput> items = new ArrayList<>();
        items.add(kg("Quần áo thường", "2.5", 18_000));
        items.add(ironing(2));
        LaundryPricing.Quote q = LaundryPricing.quote(STEP, 0, 0, 54_000, 54_000, MIN, items);
        assertThat(q.getAmount()).isEqualTo(84_000);
        assertThat(types(q)).containsExactly(LaundryPricing.LineType.WEIGHT, LaundryPricing.LineType.MINIMUM_TOPUP,
                LaundryPricing.LineType.IRONING);
        LaundryPricing.Line topup = q.getLines().get(1);
        assertThat(topup.getDescription()).isEqualTo("Bù mức tối thiểu 3 kg");
        assertThat(topup.getQuantity()).isEqualByComparingTo("1");
        assertThat(topup.getUnitPrice()).isEqualTo(9_000);
        assertThat(topup.getAmount()).isEqualTo(9_000);
        assertThat(q.getBillableWeightKg()).isEqualByComparingTo("2.5");
    }

    @Test
    void piecesCountTowardTheMinimum() {
        List<LaundryPricing.ItemInput> items = new ArrayList<>();
        items.add(pieces("Chăn bông, chăn lông vũ", 1, 80_000));
        LaundryPricing.Quote q = LaundryPricing.quote(STEP, 0, 0, 54_000, 54_000, MIN, items);
        assertThat(q.getAmount()).isEqualTo(80_000);
        assertThat(types(q)).containsExactly(LaundryPricing.LineType.SPECIAL_ITEM);
    }

    @Test
    void smallWashIsToppedUpBeforeIroning() {
        // 1 kg khăn 20.000 -> bù 34.000; ủi 15.000 -> 69.000.
        List<LaundryPricing.ItemInput> items = new ArrayList<>();
        items.add(kg("Khăn", "1.0", 20_000));
        items.add(ironing(1));
        LaundryPricing.Quote q = LaundryPricing.quote(STEP, 0, 0, 54_000, 54_000, MIN, items);
        assertThat(q.getLines().get(1).getAmount()).isEqualTo(34_000);
        assertThat(q.getAmount()).isEqualTo(69_000);
    }

    @Test
    void washOnlyBelowMinimumEqualsPrepaid() {
        List<LaundryPricing.ItemInput> items = new ArrayList<>();
        items.add(kg("Quần áo thường", "2.0", 18_000));
        LaundryPricing.Quote q = LaundryPricing.quote(STEP, 0, 0, 54_000, 54_000, MIN, items);
        assertThat(q.getLines().get(1).getType()).isEqualTo(LaundryPricing.LineType.MINIMUM_TOPUP);
        assertThat(q.getLines().get(1).getAmount()).isEqualTo(18_000);
        assertThat(q.getAmount()).isEqualTo(54_000);
    }

    @Test
    void fixedExpressFeeIsAddedAfterTheTopup() {
        List<LaundryPricing.ItemInput> items = new ArrayList<>();
        items.add(kg("Quần áo thường", "2.5", 18_000));
        items.add(ironing(1));
        long minimumWash = LaundryPricing.minimumWash(74_000, 20_000, 0, MIN, 18_000);
        assertThat(minimumWash).isEqualTo(54_000);
        LaundryPricing.Quote q = LaundryPricing.quote(STEP, 20_000, 0, 74_000, minimumWash, MIN, items);
        // 45.000 + bù 9.000 + ủi 15.000 + phụ phí 20.000
        assertThat(q.getAmount()).isEqualTo(89_000);
        assertThat(types(q)).containsExactly(LaundryPricing.LineType.WEIGHT, LaundryPricing.LineType.MINIMUM_TOPUP,
                LaundryPricing.LineType.IRONING, LaundryPricing.LineType.EXPRESS_SURCHARGE);
    }

    @Test
    void legacyPercentOrdersDeriveTheirWashMinimum() {
        // Khoản trả trước gồm 50% giặt nhanh: 54.000 + 27.000 = 81.000 -> tối thiểu giặt 54.000.
        assertThat(LaundryPricing.minimumWash(81_000, 0, 50, MIN, 18_000)).isEqualTo(54_000);
        // Khoản trả trước không gồm phần %: dùng nguyên khoản trả trước.
        assertThat(LaundryPricing.minimumWash(54_000, 0, 50, MIN, 18_000)).isEqualTo(54_000);
        assertThat(LaundryPricing.minimumWash(54_000, 0, 0, MIN, 18_000)).isEqualTo(54_000);

        List<LaundryPricing.ItemInput> items = new ArrayList<>();
        items.add(kg("Giặt sấy", "2.0", 18_000));
        LaundryPricing.Quote q = LaundryPricing.quote(STEP, 0, 50, 81_000, 54_000, MIN, items);
        // 36.000 + bù 18.000 = 54.000; phụ phí 50% = 27.000
        assertThat(q.getAmount()).isEqualTo(81_000);
        assertThat(types(q)).containsExactly(LaundryPricing.LineType.WEIGHT, LaundryPricing.LineType.MINIMUM_TOPUP,
                LaundryPricing.LineType.EXPRESS_SURCHARGE);
    }

    @Test
    void rejectsQuotesWithNothingToWashAndFractionalPieces() {
        final List<LaundryPricing.ItemInput> onlyIroning = new ArrayList<>();
        onlyIroning.add(new LaundryPricing.ItemInput(LaundryPricing.LineType.IRONING, "Ủi", BigDecimal.ONE, 5_000));
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                LaundryPricing.quote(STEP, 0, 0, 54_000, 54_000, MIN, onlyIroning);
            }
        }).isInstanceOf(IllegalArgumentException.class);

        final List<LaundryPricing.ItemInput> halfBlanket = new ArrayList<>();
        halfBlanket.add(new LaundryPricing.ItemInput(LaundryPricing.LineType.SPECIAL_ITEM, "Gấu bông", new BigDecimal("1.5"), 50_000));
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                LaundryPricing.quote(STEP, 0, 0, 54_000, 54_000, MIN, halfBlanket);
            }
        }).isInstanceOf(IllegalArgumentException.class);

        final List<LaundryPricing.ItemInput> zero = new ArrayList<>();
        zero.add(kg("Khăn", "0", 20_000));
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                LaundryPricing.quote(STEP, 0, 0, 54_000, 54_000, MIN, zero);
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

    @Test
    void billableWeightRefusesZeroNegativeAndMissingWeight() {
        for (BigDecimal bad : new BigDecimal[]{BigDecimal.ZERO, new BigDecimal("-0.5"), null}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> LaundryPricing.billableWeight(bad, STEP))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Khối lượng phải lớn hơn 0");
        }
    }

    @Test
    void minimumWashIsNeverNegative() {
        assertThat(LaundryPricing.minimumWash(20_000, 20_000, 0, MIN, 18_000)).isZero();
        assertThat(LaundryPricing.minimumWash(19_999, 20_000, 0, MIN, 18_000)).isZero();
    }

    @Test
    void storageFeeIsZeroBeforeTheFreePeriodIsSet() {
        assertThat(LaundryPricing.storageFee(null, java.time.Instant.parse("2026-12-01T00:00:00Z"), 10_000)).isZero();
    }
}
