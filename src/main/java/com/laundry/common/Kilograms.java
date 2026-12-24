package com.laundry.common;

import java.math.BigDecimal;

/** Số kg viết kiểu Việt cho người đọc: 4.5 -> "4,5 kg", 4.00 -> "4 kg" (HT4-19). */
public final class Kilograms {

    private Kilograms() {
    }

    public static String format(BigDecimal kg) {
        return kg.stripTrailingZeros().toPlainString().replace('.', ',') + " kg";
    }
}
