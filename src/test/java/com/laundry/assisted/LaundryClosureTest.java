package com.laundry.assisted;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.store.StoreCalendar;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** UAT CU1-10: không nhận đơn giặt hộ khi cửa hàng đang trong lịch nghỉ. */
class LaundryClosureTest {
    // Nghỉ 23:59 11/12 → 12:00 12/12 giờ Việt Nam.
    private static final StoreCalendar CAL = new StoreCalendar(ZoneId.of("Asia/Ho_Chi_Minh"), List.of(),
            List.of(new StoreCalendar.Closure(Instant.parse("2026-12-11T16:59:00Z"), Instant.parse("2026-12-12T05:00:00Z"))));

    @Test
    void bookingDuringAClosureIsRefusedWithTheClosureTimes() {
        assertThatThrownBy(() -> LaundryService.requireNotClosed(CAL, Instant.parse("2026-12-11T22:00:00Z")))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.STORE_CLOSED))
                .hasMessage("Cửa hàng nghỉ từ 23:59 11/12 đến 12:00 12/12. Mời bạn đặt lại sau.");
    }

    /** HT7-03: nghỉ trọn ngày thì nói theo ngày, không theo giờ. */
    @Test
    void wholeDayClosuresAreDescribedByDate() {
        java.time.ZoneId zone = CAL.zone();
        Instant day = Instant.parse("2026-12-24T17:00:00Z"); // 00:00 25/12 giờ cửa hàng
        assertThat(StoreCalendar.describe(new StoreCalendar.Closure(day, day.plusSeconds(86_400)), zone)).isEqualTo("cả ngày 25/12");
        assertThat(StoreCalendar.describe(new StoreCalendar.Closure(day, day.plusSeconds(3 * 86_400)), zone))
                .isEqualTo("từ ngày 25/12 đến hết ngày 27/12");
        // L5-08: nghỉ từ 20:00 tới hết ngày thì ghi 23:59 của ngày đó, không phải 00:00 hôm sau.
        assertThat(StoreCalendar.describe(new StoreCalendar.Closure(day.plusSeconds(20 * 3600), day.plusSeconds(86_400)), zone))
                .isEqualTo("từ 20:00 25/12 đến 23:59 25/12");
        assertThat(StoreCalendar.closureEnd(Instant.parse("2026-12-25T16:59:00Z"), zone)).isEqualTo(day.plusSeconds(86_400));
        assertThat(StoreCalendar.closureEnd(Instant.parse("2026-12-25T16:58:00Z"), zone)).isEqualTo("2026-12-25T16:58:00Z");
    }

    @Test
    void closureBoundsAreStartInclusiveEndExclusive() {
        assertThatThrownBy(() -> LaundryService.requireNotClosed(CAL, Instant.parse("2026-12-11T16:59:00Z")))
                .isInstanceOf(BusinessException.class);
        assertThatCode(() -> LaundryService.requireNotClosed(CAL, Instant.parse("2026-12-12T05:00:00Z"))).doesNotThrowAnyException();
        assertThatCode(() -> LaundryService.requireNotClosed(CAL, Instant.parse("2026-12-11T16:58:00Z"))).doesNotThrowAnyException();
    }
}
