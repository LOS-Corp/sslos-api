package com.laundry.common;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** UAT B6: tìm không dấu. */
class SearchTest {

    @Test
    void foldsVietnameseTextTheSameWayOnBothSides() {
        assertThat(Search.fold("  Lê Thu Hà ")).isEqualTo("le thu ha");
        assertThat(Search.fold("ĐẶNG Ước Ưng Ờ ỹ")).isEqualTo("dang uoc ung o y");
        assertThat(Search.fold(null)).isEmpty();
        assertThat(Search.like("Hà")).isEqualTo("%ha%");
    }

    @Test
    void sqlTableMapsEveryAccentedLetterToItsPlainLetter() {
        assertThat(Search.ACCENTED).hasSameSizeAs(Search.PLAIN);
        for (int i = 0; i < Search.ACCENTED.length(); i++) {
            assertThat(Search.fold(String.valueOf(Search.ACCENTED.charAt(i)))).isEqualTo(String.valueOf(Search.PLAIN.charAt(i)));
        }
        assertThat(Search.sql("u.full_name")).startsWith("translate(lower(u.full_name), '");
    }
}
