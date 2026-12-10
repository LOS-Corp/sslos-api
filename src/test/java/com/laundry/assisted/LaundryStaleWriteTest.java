package com.laundry.assisted;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** UAT A7a: báo giá / ghi tình trạng gửi từ màn cũ (đơn đã đổi) bị từ chối thay vì ghi đè. */
class LaundryStaleWriteTest {
    @Test
    void staleVersionIsRefused() {
        LaundryJob j = new LaundryJob();
        ReflectionTestUtils.setField(j, "version", 5L);
        assertThatCode(() -> LaundryService.ensureVersion(j, 5L, "x")).doesNotThrowAnyException();
        assertThatCode(() -> LaundryService.ensureVersion(j, null, "x")).doesNotThrowAnyException();
        assertThatThrownBy(() -> LaundryService.ensureVersion(j, 4L, "có thể đã có báo giá mới"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Đơn vừa được cập nhật (có thể đã có báo giá mới)")
                .satisfies(e -> org.assertj.core.api.Assertions.assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.CONFLICT));
    }
}
