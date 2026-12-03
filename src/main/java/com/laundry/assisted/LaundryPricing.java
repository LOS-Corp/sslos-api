package com.laundry.assisted;

import com.laundry.common.Money;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/**
 * Tính tiền giặt hộ (§4.2), thuần, không cần DB.
 * <ul>
 *   <li>Khối lượng tính tiền = khối lượng cân được làm tròn LÊN theo bước (0,5 kg), không dưới mức tối thiểu (3 kg).</li>
 *   <li>Lúc đặt khách trả trước giá của mức tối thiểu (kèm phụ phí giặt nhanh nếu chọn).</li>
 *   <li>Sau khi cân: tiền theo kg + món đặc biệt / ủi theo món + phụ phí giặt nhanh (% trên phần trước, làm tròn lên
 *       1.000 đ). Giá cuối không thấp hơn số đã trả lúc đặt.</li>
 * </ul>
 */
public final class LaundryPricing {

    static final long SURCHARGE_ROUNDING_VND = 1000;

    private LaundryPricing() {
    }

    public enum LineType { WEIGHT, SPECIAL_ITEM, IRONING, EXPRESS_SURCHARGE, REJECTED_ITEM }

    /** Một dòng tính tiền theo món (từ bảng giá). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ItemInput {
        private final LineType type;
        private final String description;
        private final BigDecimal quantity;
        private final long unitPrice;

        public ItemInput(LineType type, String description, BigDecimal quantity, long unitPrice) {
            this.type = type;
            this.description = description;
            this.quantity = quantity;
            this.unitPrice = unitPrice;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Line {
        private final LineType type;
        private final String description;
        private final BigDecimal quantity;
        private final long unitPrice;
        private final long amount;

        public Line(LineType type, String description, BigDecimal quantity, long unitPrice, long amount) {
            this.type = type;
            this.description = description;
            this.quantity = quantity;
            this.unitPrice = unitPrice;
            this.amount = amount;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Quote {
        private final BigDecimal billableWeightKg;
        private final List<Line> lines;
        private final long amount;

        public Quote(BigDecimal billableWeightKg, List<Line> lines, long amount) {
            this.billableWeightKg = billableWeightKg;
            this.lines = lines;
            this.amount = amount;
        }
    }

    /** Khối lượng tính tiền: làm tròn lên theo {@code step}, không dưới {@code minimum}. */
    public static BigDecimal billableWeight(BigDecimal measured, BigDecimal minimum, BigDecimal step) {
        if (measured == null || measured.signum() < 0) throw new IllegalArgumentException("Khối lượng không hợp lệ");
        BigDecimal steps = measured.divide(step, 0, RoundingMode.CEILING);
        BigDecimal rounded = steps.multiply(step).setScale(1, RoundingMode.UNNECESSARY);
        return rounded.max(minimum.setScale(1, RoundingMode.CEILING));
    }

    /** Tiền theo kg, làm tròn lên tới đồng. */
    public static long weightAmount(BigDecimal kg, long pricePerKg) {
        return kg.multiply(BigDecimal.valueOf(pricePerKg)).setScale(0, RoundingMode.CEILING).longValueExact();
    }

    /** Phụ phí giặt nhanh. */
    public static long expressSurcharge(long subtotal, int percent) {
        return percent <= 0 ? 0 : Money.percentRoundedUp(subtotal, percent, SURCHARGE_ROUNDING_VND);
    }

    /** Khoản trả trước lúc đặt: giá mức tối thiểu, cộng phụ phí giặt nhanh nếu chọn. */
    public static long minimumAmount(BigDecimal minimumKg, long pricePerKg, int expressPercent) {
        long base = weightAmount(minimumKg, pricePerKg);
        return base + expressSurcharge(base, expressPercent);
    }

    /**
     * Báo giá cuối sau khi cân. {@code expressPercent} = 0 nếu không giặt nhanh. Tổng không thấp hơn {@code minimumAmount}
     * (khách đã trả trước khoản đó).
     */
    public static Quote quote(BigDecimal measuredKg, BigDecimal minimumKg, BigDecimal stepKg, long pricePerKg,
                              int expressPercent, long minimumAmount, List<ItemInput> items) {
        BigDecimal billable = billableWeight(measuredKg, minimumKg, stepKg);
        List<Line> lines = new ArrayList<>();
        long weight = weightAmount(billable, pricePerKg);
        lines.add(new Line(LineType.WEIGHT, "Giặt sấy " + billable.stripTrailingZeros().toPlainString() + " kg",
                billable, pricePerKg, weight));
        long subtotal = weight;
        for (ItemInput i : items) {
            if (i.getQuantity() == null || i.getQuantity().signum() <= 0) throw new IllegalArgumentException("Số lượng phải lớn hơn 0");
            long amount = i.getType() == LineType.REJECTED_ITEM ? 0
                    : i.getQuantity().multiply(BigDecimal.valueOf(i.getUnitPrice())).setScale(0, RoundingMode.CEILING).longValueExact();
            lines.add(new Line(i.getType(), i.getDescription(), i.getQuantity(), i.getType() == LineType.REJECTED_ITEM ? 0 : i.getUnitPrice(),
                    amount));
            subtotal += amount;
        }
        long surcharge = expressSurcharge(subtotal, expressPercent);
        if (surcharge > 0) {
            lines.add(new Line(LineType.EXPRESS_SURCHARGE, "Phụ phí giặt nhanh " + expressPercent + "%", BigDecimal.ONE,
                    surcharge, surcharge));
        }
        return new Quote(billable, lines, Math.max(minimumAmount, subtotal + surcharge));
    }

    /** Phí lưu tủ: mỗi ngày (làm tròn lên) quá thời gian lưu miễn phí. */
    public static long storageFee(java.time.Instant freeUntil, java.time.Instant now, long feePerDay) {
        if (feePerDay <= 0 || freeUntil == null || !now.isAfter(freeUntil)) return 0;
        long seconds = java.time.Duration.between(freeUntil, now).getSeconds();
        long days = Money.ceilDiv(seconds, 86_400);
        return days * feePerDay;
    }
}
