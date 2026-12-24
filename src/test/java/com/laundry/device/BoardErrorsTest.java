package com.laundry.device;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** HT6-13, L1-02: mã lỗi bo nói bằng tiếng Việt; mã lạ giữ nguyên kèm chữ "mã". */
class BoardErrorsTest {

    @Test
    void knownCodesAreTranslatedAndUnknownOnesAreNamed() {
        assertThat(BoardErrors.text("DOOR_OPEN")).isEqualTo("cửa máy bị mở giữa chừng");
        assertThat(BoardErrors.text("E12")).isEqualTo("mã E12");
        assertThat(BoardErrors.text("MOTOR_JAM")).isEqualTo("mã MOTOR_JAM");
        assertThat(BoardErrors.text(" ")).isEmpty();
        assertThat(BoardErrors.text(null)).isEmpty();
        assertThat(BoardErrors.text("cửa máy bị mở giữa chừng")).isEqualTo("cửa máy bị mở giữa chừng");
    }

    @Test
    void storedReasonsWithARawCodeAreTranslatedWhenRead() {
        assertThat(BoardErrors.reason("Máy báo lỗi: DOOR_OPEN")).isEqualTo("Máy báo lỗi: cửa máy bị mở giữa chừng");
        assertThat(BoardErrors.reason("Máy tự báo lỗi: E1")).isEqualTo("Máy tự báo lỗi: mã E1");
        assertThat(BoardErrors.reason("Máy báo lỗi: mã E1")).isEqualTo("Máy báo lỗi: mã E1");
        assertThat(BoardErrors.reason("Nhân viên dừng: DOOR_OPEN")).isEqualTo("Nhân viên dừng: DOOR_OPEN");
        assertThat(BoardErrors.reason(null)).isNull();
    }
}
