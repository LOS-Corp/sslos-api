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
 *   <li>Bảng giá theo nhóm đồ: nhóm theo kg (mỗi nhóm một giá), theo chiếc, theo bộ; ủi tính theo món.</li>
 *   <li>Mỗi nhóm theo kg cân riêng, làm tròn LÊN theo bước cân (0,5 kg).</li>
 *   <li>Lúc đặt khách trả trước giá của mức tối thiểu theo giá cơ bản, cộng phụ phí giặt nhanh nếu chọn.</li>
 *   <li>Giặt nhanh: phụ phí cố định mỗi đơn. Đơn đặt trước khi đổi cách tính giữ % đã chụp lúc đặt.</li>
 *   <li>Giá cuối không thấp hơn số đã trả lúc đặt.</li>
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

    /** Khối lượng tính tiền của một nhóm theo kg: làm tròn lên theo {@code step}. */
    public static BigDecimal billableWeight(BigDecimal measured, BigDecimal step) {
        if (measured == null || measured.signum() <= 0) throw new IllegalArgumentException("Khối lượng phải lớn hơn 0");
        BigDecimal steps = measured.divide(step, 0, RoundingMode.CEILING);
        return steps.multiply(step).setScale(1, RoundingMode.UNNECESSARY);
    }

    /** Tiền theo kg, làm tròn lên tới đồng. */
    public static long weightAmount(BigDecimal kg, long pricePerKg) {
        return kg.multiply(BigDecimal.valueOf(pricePerKg)).setScale(0, RoundingMode.CEILING).longValueExact();
    }

    /** Phụ phí giặt nhanh theo % (chỉ còn cho đơn đặt trước khi đổi sang phụ phí cố định). */
    public static long expressSurcharge(long subtotal, int percent) {
        return percent <= 0 ? 0 : Money.percentRoundedUp(subtotal, percent, SURCHARGE_ROUNDING_VND);
    }

    /** Khoản trả trước lúc đặt: mức tối thiểu theo giá cơ bản, cộng phụ phí giặt nhanh (0 nếu không chọn). */
    public static long minimumAmount(BigDecimal minimumKg, long basePricePerKg, long expressFee) {
        long base = weightAmount(minimumKg, basePricePerKg);
        return base + expressFee;
    }

    /**
     * Báo giá cuối sau khi phân loại. Dòng WEIGHT: {@code quantity} là số kg cân được của nhóm. Dòng theo chiếc / bộ /
     * ủi: số món nguyên. Phụ phí giặt nhanh: {@code expressFee} nếu lớn hơn 0, không thì {@code legacyExpressPercent}
     * trên tiền giặt. Tổng không thấp hơn {@code minimumAmount} (khách đã trả trước khoản đó).
     */
    public static Quote quote(BigDecimal stepKg, long expressFee, int legacyExpressPercent, long minimumAmount,
                              List<ItemInput> items) {
        List<Line> lines = new ArrayList<>();
        BigDecimal billableKg = BigDecimal.ZERO.setScale(1);
        long subtotal = 0;
        boolean washed = false;
        for (ItemInput i : items) {
            Line line = line(i, stepKg);
            if (i.getType() == LineType.WEIGHT) {
                billableKg = billableKg.add(line.getQuantity());
            }
            if (i.getType() == LineType.WEIGHT || i.getType() == LineType.SPECIAL_ITEM) {
                washed = true;
            }
            lines.add(line);
            subtotal += line.getAmount();
        }
        if (!washed) throw new IllegalArgumentException("Chưa có nhóm đồ nào để giặt");
        long surcharge;
        String surchargeText;
        if (expressFee > 0) {
            surcharge = expressFee;
            surchargeText = "Phụ phí giặt nhanh";
        } else {
            surcharge = expressSurcharge(subtotal, legacyExpressPercent);
            surchargeText = "Phụ phí giặt nhanh " + legacyExpressPercent + "%";
        }
        if (surcharge > 0) {
            lines.add(new Line(LineType.EXPRESS_SURCHARGE, surchargeText, BigDecimal.ONE, surcharge, surcharge));
        }
        return new Quote(billableKg, lines, Math.max(minimumAmount, subtotal + surcharge));
    }

    /** Một dòng báo giá: nhóm theo kg làm tròn lên theo bước; theo món phải là số nguyên; món không nhận giặt bằng 0. */
    private static Line line(ItemInput i, BigDecimal stepKg) {
        if (i.getQuantity() == null || i.getQuantity().signum() <= 0) throw new IllegalArgumentException("Số lượng phải lớn hơn 0");
        if (i.getType() == LineType.WEIGHT) {
            BigDecimal kg = billableWeight(i.getQuantity(), stepKg);
            long amount = weightAmount(kg, i.getUnitPrice());
            String text = i.getDescription() + " " + kg.stripTrailingZeros().toPlainString() + " kg";
            return new Line(LineType.WEIGHT, text, kg, i.getUnitPrice(), amount);
        }
        if (i.getType() == LineType.REJECTED_ITEM) {
            return new Line(LineType.REJECTED_ITEM, i.getDescription(), i.getQuantity(), 0, 0);
        }
        if (i.getQuantity().stripTrailingZeros().scale() > 0) {
            throw new IllegalArgumentException("Số chiếc / bộ phải là số nguyên: " + i.getDescription());
        }
        long amount = i.getQuantity().multiply(BigDecimal.valueOf(i.getUnitPrice())).longValueExact();
        return new Line(i.getType(), i.getDescription(), i.getQuantity(), i.getUnitPrice(), amount);
    }

    /** Phí lưu tủ: mỗi ngày (làm tròn lên) quá thời gian lưu miễn phí. */
    public static long storageFee(java.time.Instant freeUntil, java.time.Instant now, long feePerDay) {
        if (feePerDay <= 0 || freeUntil == null || !now.isAfter(freeUntil)) return 0;
        long seconds = java.time.Duration.between(freeUntil, now).getSeconds();
        long days = Money.ceilDiv(seconds, 86_400);
        return days * feePerDay;
    }
}
