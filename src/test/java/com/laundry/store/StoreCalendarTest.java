package com.laundry.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Giờ mở cửa: 23:59 là nửa đêm, khung liền nhau nối qua đêm (24/7 thật). */
class StoreCalendarTest {

    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    /** 2026-12-06 23:30 giờ VN (Chủ nhật). */
    private static final Instant SUN_2330 = Instant.parse("2026-12-06T16:30:00Z");

    private static StoreCalendar everyDay(LocalTime opens, LocalTime closes, List<StoreCalendar.Closure> closures) {
        List<StoreHour> hours = new ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            StoreHour h = new StoreHour();
            h.setKind(StoreHour.Kind.OPEN);
            h.setDayOfWeek(d);
            h.setOpensAt(opens);
            h.setClosesAt(closes);
            hours.add(h);
        }
        return new StoreCalendar(VN, hours, closures);
    }

    private static StoreCalendar allDay() {
        return everyDay(LocalTime.MIDNIGHT, LocalTime.of(23, 59), List.of());
    }

    @Test
    void allDayStoreAcceptsWashAcrossMidnight() {
        assertThat(allDay().fitsOpen(SUN_2330, SUN_2330.plus(Duration.ofMinutes(50)))).isTrue();
        assertThat(allDay().fitsOpen(SUN_2330, SUN_2330.plus(Duration.ofDays(2)))).isTrue();
    }

    @Test
    void allDayStoreIsOpenInTheLastMinuteBeforeMidnight() {
        Instant at235930 = Instant.parse("2026-12-06T16:59:30Z");
        assertThat(allDay().isOpen(at235930)).isTrue();
        assertThat(allDay().isOpen(Instant.parse("2026-12-06T17:00:00Z"))).isTrue();   // 00:00 thứ Hai
    }

    @Test
    void untilMidnightWithoutEarlyNextDayDoesNotChain() {
        StoreCalendar cal = everyDay(LocalTime.of(6, 0), LocalTime.of(23, 59), List.of());
        assertThat(cal.fitsOpen(SUN_2330, SUN_2330.plus(Duration.ofMinutes(30)))).isTrue();    // xong đúng 24:00
        assertThat(cal.fitsOpen(SUN_2330, SUN_2330.plus(Duration.ofMinutes(50)))).isFalse();
        assertThat(cal.isOpen(Instant.parse("2026-12-06T17:10:00Z"))).isFalse();               // 00:10
    }

    @Test
    void closureStillBlocksAllDayStore() {
        StoreCalendar.Closure night = new StoreCalendar.Closure(
                Instant.parse("2026-12-06T17:00:00Z"), Instant.parse("2026-12-07T01:00:00Z"));
        StoreCalendar cal = everyDay(LocalTime.MIDNIGHT, LocalTime.of(23, 59), List.of(night));
        assertThat(cal.fitsOpen(SUN_2330, SUN_2330.plus(Duration.ofMinutes(50)))).isFalse();
        assertThat(cal.fitsOpen(SUN_2330, SUN_2330.plus(Duration.ofMinutes(25)))).isTrue();
        assertThat(cal.isOpen(Instant.parse("2026-12-06T18:00:00Z"))).isFalse();
    }

    @Test
    void openWindowsStayWithinTheirOwnDay() {
        List<Instant[]> windows = allDay().openWindows(LocalDate.of(2026, 12, 6));
        assertThat(windows).hasSize(1);
        assertThat(windows.get(0)[0]).isEqualTo(Instant.parse("2026-12-05T17:00:00Z"));
        assertThat(windows.get(0)[1]).isEqualTo(Instant.parse("2026-12-06T17:00:00Z"));
    }

    @Test
    void sameDayWindowKeepsItsClosingTime() {
        StoreCalendar cal = everyDay(LocalTime.of(6, 0), LocalTime.of(22, 0), List.of());
        Instant at2130 = Instant.parse("2026-12-06T14:30:00Z");
        assertThat(cal.fitsOpen(at2130, at2130.plus(Duration.ofMinutes(30)))).isTrue();
        assertThat(cal.fitsOpen(at2130, at2130.plus(Duration.ofMinutes(31)))).isFalse();
    }
}
