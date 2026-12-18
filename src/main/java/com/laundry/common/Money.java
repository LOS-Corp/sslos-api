package com.laundry.common;

/** Tiền là long, đơn vị đồng, không số lẻ (§4.3). */
public final class Money {

    /**
     * Trần giá một khoản bán lẻ (UAT OWN-14, OWN-07): giá một lượt máy, gói sấy, hồ sơ giá (cả gói trong hồ sơ),
     * mục giá giặt hộ, phí giặt nhanh. Chặn gõ nhầm thêm số 0 làm khách bị tính giá vô lý; 5 triệu đủ rộng cho mọi
     * khoản thật của một tiệm giặt.
     */
    public static final long MAX_UNIT_PRICE_VND = 5_000_000L;
    public static final String MAX_UNIT_PRICE_MESSAGE = "Giá tối đa 5.000.000 đ";

    /**
     * Trần số tiền giảm của mã khuyến mãi theo số tiền (UAT OWN-07): cùng mức mã thưởng check-out
     * ({@code StoreDtos.checkoutRewardVnd}). Khi áp vào đơn, số giảm còn bị chặn ở tổng đơn (đơn không âm).
     */
    public static final long MAX_PROMOTION_AMOUNT_VND = 1_000_000L;
    public static final String MAX_PROMOTION_AMOUNT_MESSAGE = "Số tiền giảm tối đa 1.000.000 đ";

    private Money() {
    }

    /** {@code percent}% của {@code amount}, làm tròn LÊN tới bội số {@code step} (tiền giữ chỗ: 20%, 1.000 đ). */
    public static long percentRoundedUp(long amount, int percent, long step) {
        if (amount <= 0 || percent <= 0) return 0;
        if (percent >= 100) return amount;
        long raw = ceilDiv(amount * percent, 100);
        long rounded = ceilDiv(raw, step) * step;
        return Math.min(rounded, amount);
    }

    /** 30000 -> "30.000 đ" */
    public static String format(long amount) {
        return String.format(java.util.Locale.ROOT, "%,d", amount).replace(',', '.') + " đ";
    }

    public static long ceilDiv(long a, long b) {
        return -Math.floorDiv(-a, b);
    }
}
