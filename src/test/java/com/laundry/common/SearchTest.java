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

    /** G51: số lưu dạng +84, người dùng gõ số 0 ở đầu. */
    @Test
    void aPhoneTypedWithALeadingZeroMatchesTheStoredForm() {
        assertThat(Search.phone("0901234567")).isEqualTo("901234567");
        assertThat(Search.phone(" 0901 234 567 ")).isEqualTo("901234567");
        assertThat(Search.phone("+84901")).isEqualTo("+84901");
        assertThat(Search.phone("901")).isEqualTo("901");
        assertThat(Search.phone("0")).isEqualTo("0");
        assertThat(Search.phone("Hà 01")).isEqualTo("ha 01");
        assertThat(Search.phone(null)).isEmpty();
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
