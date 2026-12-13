package com.laundry.common;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** G70: lý do dài hơn cột lưu thì báo rõ độ dài, không để cơ sở dữ liệu từ chối với câu chung chung. */
class ReasonsTest {

    @Test
    void aReasonUpTo255CharactersIsKeptWhole() {
        assertThat(Reasons.require("  " + "ă".repeat(255) + " ")).hasSize(255);
    }

    @Test
    void aLongerReasonIsRefusedWithBothLengths() {
        assertThatThrownBy(() -> Reasons.require("a".repeat(256)))
                .hasMessageContaining("255").hasMessageContaining("256")
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    void aMissingReasonIsStillRefused() {
        assertThatThrownBy(() -> Reasons.require(" a "))
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.REASON_REQUIRED);
    }
}
