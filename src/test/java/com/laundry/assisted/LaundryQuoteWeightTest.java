package com.laundry.assisted;

import com.laundry.common.error.BusinessException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** UAT A7d: các nhóm theo kg không được cộng lại nhiều hơn số đã cân. */
class LaundryQuoteWeightTest {
    @Test
    void groupsAboveTheMeasuredWeightAreRefused() {
        assertThatThrownBy(() -> LaundryService.ensureGroupsWithinWeight(new BigDecimal("4"), new BigDecimal("7.00")))
                .isInstanceOf(BusinessException.class)
                .hasMessage("Các nhóm theo kg cộng lại 7 kg, nhiều hơn số đã cân 4 kg");
    }

    @Test
    void theQuoteNoticeWritesKilogramsTheVietnameseWay() {
        // HT4-19: tin báo giá từng ghi "4.5 kg".
        assertThat(LaundryService.weightText(new BigDecimal("4.50"))).isEqualTo("4,5 kg, ");
        assertThat(LaundryService.weightText(BigDecimal.ZERO)).isEmpty();
    }

    @Test
    void equalOrLowerGroupsPass() {
        assertThatCode(() -> LaundryService.ensureGroupsWithinWeight(new BigDecimal("4"), new BigDecimal("4.00"))).doesNotThrowAnyException();
        assertThatCode(() -> LaundryService.ensureGroupsWithinWeight(new BigDecimal("4"), new BigDecimal("3.5"))).doesNotThrowAnyException();
        assertThatCode(() -> LaundryService.ensureGroupsWithinWeight(null, new BigDecimal("7"))).doesNotThrowAnyException();
    }

    @Test
    void groupsMayExceedTheMeasuredWeightByOneGramOnly() {
        assertThatCode(() -> LaundryService.ensureGroupsWithinWeight(new BigDecimal("4"), new BigDecimal("4.001"))).doesNotThrowAnyException();
        assertThatThrownBy(() -> LaundryService.ensureGroupsWithinWeight(new BigDecimal("4"), new BigDecimal("4.002")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("nhiều hơn số đã cân 4 kg");
    }
}
