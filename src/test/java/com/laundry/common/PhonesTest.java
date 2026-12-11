package com.laundry.common;

import com.laundry.common.error.BusinessException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** UAT B8a: một quy tắc số điện thoại cho mọi số được lưu. */
class PhonesTest {

    @Test
    void acceptsVietnameseMobilesAndForeignNumbers() {
        assertThat(Phones.normalize("0912 345 678")).isEqualTo("+84912345678");
        assertThat(Phones.normalize("+84351234567")).isEqualTo("+84351234567");
        assertThat(Phones.normalize("0065 9123 4567")).isEqualTo("+6591234567");
        assertThat(Phones.normalize("  ")).isNull();
    }

    @Test
    void rejectsNumbersThatAreNotVietnameseMobiles() {
        for (String bad : new String[]{"0123456789", "+84123456789", "091234567", "09123456789", "0212345678", "12"}) {
            assertThatThrownBy(() -> Phones.normalize(bad)).as(bad).isInstanceOf(BusinessException.class).hasMessage(Phones.INVALID);
        }
    }

    @Test
    void lookupStillFindsNumbersStoredBeforeTheRule() {
        assertThat(Phones.normalizeForLookup("0123456789")).isEqualTo("+84123456789");
    }
}
