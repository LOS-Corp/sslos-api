package com.laundry.assisted;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** UAT CU1-04: tin "đồ đã xong" chỉ nhắc mốc tính phí khi cửa hàng có thu phí giữ đồ. */
class LaundryStorageNoteTest {

    private static final Instant UNTIL = Instant.parse("2026-12-14T07:30:00Z");

    @Test
    void freeStorageOnlySuggestsWhenToCollect() {
        assertThat(LaundryService.storageNote(UNTIL, 0))
                .isEqualTo("Lưu tủ miễn phí, nên lấy đồ trước 14:30 14/12.");
    }

    @Test
    void paidStorageNamesTheFeeAfterTheFreeTime() {
        assertThat(LaundryService.storageNote(UNTIL, 10_000))
                .startsWith("Lưu miễn phí tới 14:30 14/12, sau đó 10.000").endsWith(" mỗi ngày.");
    }
}
