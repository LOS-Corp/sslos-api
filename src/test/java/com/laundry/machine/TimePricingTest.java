package com.laundry.machine;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** P4: giá theo khung giờ của profile giá (lớp thuần {@link TimePricing}). */
class TimePricingTest {

    static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");

    private static TimePricing.Slot slot(Integer day, String from, String to, int percent, String label) {
        return new TimePricing.Slot(day, TimePricing.parse(from), TimePricing.parse(to), percent, label);
    }

    /** 2026-12-21 là thứ Hai; giờ địa phương Việt Nam = UTC + 7. */
    private static Instant vn(String localDateTime) {
        return java.time.LocalDateTime.parse(localDateTime).atZone(VN).toInstant();
    }

    @Test
    void specificDaySlotWinsOverEveryDaySlot() {
        List<TimePricing.Slot> slots = List.of(slot(null, "06:00", "10:00", 120, "Cao điểm"),
                slot(1, "08:00", "09:00", 80, "Sáng thứ Hai"));
        TimePricing.Applied monday = TimePricing.apply(30_000, slots, vn("2026-12-21T08:30"), VN);
        assertThat(monday.getPriceVnd()).isEqualTo(24_000L);
        assertThat(monday.getListPriceVnd()).isEqualTo(30_000L);
        assertThat(monday.getLabel()).isEqualTo("Sáng thứ Hai");
        TimePricing.Applied tuesday = TimePricing.apply(30_000, slots, vn("2026-12-22T08:30"), VN);
        assertThat(tuesday.getPriceVnd()).isEqualTo(36_000L);
        assertThat(tuesday.getLabel()).isEqualTo("Cao điểm");
    }

    @Test
    void slotCoversItsStartButNotItsEnd() {
        List<TimePricing.Slot> slots = List.of(slot(null, "09:00", "11:00", 80, "Thấp điểm"));
        assertThat(TimePricing.priceAt(30_000, slots, vn("2026-12-21T08:59"), VN)).isEqualTo(30_000);
        assertThat(TimePricing.priceAt(30_000, slots, vn("2026-12-21T09:00"), VN)).isEqualTo(24_000);
        assertThat(TimePricing.priceAt(30_000, slots, vn("2026-12-21T10:59"), VN)).isEqualTo(24_000);
        assertThat(TimePricing.priceAt(30_000, slots, vn("2026-12-21T11:00"), VN)).isEqualTo(30_000);
    }

    @Test
    void noMatchingSlotKeepsTheListPrice() {
        TimePricing.Applied a = TimePricing.apply(30_000, List.of(slot(3, "09:00", "11:00", 80, "T4")),
                vn("2026-12-21T10:00"), VN);
        assertThat(a).isEqualTo(TimePricing.Applied.plain(30_000L));
        assertThat(a.getLabel()).isNull();
        assertThat(TimePricing.apply(30_000, List.of(), vn("2026-12-21T10:00"), VN).getPriceVnd()).isEqualTo(30_000L);
    }

    @Test
    void roundsToTheNearestThousandWithAThousandFloor() {
        assertThat(TimePricing.scale(25_000, 85)).isEqualTo(21_000);  // 21.250 → 21.000
        assertThat(TimePricing.scale(25_000, 90)).isEqualTo(23_000);  // 22.500 → 23.000 (làm tròn nửa lên)
        assertThat(TimePricing.scale(1_000, 50)).isEqualTo(1_000);    // 500 → tối thiểu 1.000
    }

    @Test
    void halfAndDoublePriceAreTheLimits() {
        List<TimePricing.Slot> slots = List.of(slot(null, "00:00", "12:00", 50, "Nửa giá"),
                slot(null, "12:00", "24:00", 200, "Gấp đôi"));
        assertThat(TimePricing.priceAt(30_000, slots, vn("2026-12-21T07:00"), VN)).isEqualTo(15_000);
        assertThat(TimePricing.priceAt(30_000, slots, vn("2026-12-21T23:30"), VN)).isEqualTo(60_000);
    }

    @Test
    void usesTheStoreTimeZoneAcrossMidnight() {
        // 17:30 UTC Chủ nhật 20/12 = 00:30 thứ Hai 21/12 ở Việt Nam.
        Instant at = Instant.parse("2026-12-20T17:30:00Z");
        List<TimePricing.Slot> slots = List.of(slot(1, "00:00", "06:00", 70, "Đêm thứ Hai"),
                slot(7, "00:00", "24:00", 150, "Chủ nhật"));
        TimePricing.Applied a = TimePricing.apply(20_000, slots, at, VN);
        assertThat(a.getPriceVnd()).isEqualTo(14_000L);
        assertThat(a.getLabel()).isEqualTo("Đêm thứ Hai");
        assertThat(TimePricing.apply(20_000, slots, at, ZoneId.of("UTC")).getLabel()).isEqualTo("Chủ nhật");
    }

    @Test
    void overlapIsReportedForSameDayOrEveryDayButNotForTouchingSlots() {
        assertThat(TimePricing.overlap(List.of(slot(1, "06:00", "09:00", 80, null), slot(1, "09:00", "11:00", 90, null))))
                .isNull();
        assertThat(TimePricing.overlap(List.of(slot(1, "06:00", "09:00", 80, null), slot(2, "08:00", "10:00", 90, null))))
                .isNull();
        assertThat(TimePricing.overlap(List.of(slot(1, "06:00", "09:00", 80, null), slot(1, "08:00", "10:00", 90, null))))
                .isEqualTo("Khung thứ Hai 06:00–09:00 chồng với khung thứ Hai 08:00–10:00");
        assertThat(TimePricing.overlap(List.of(slot(null, "22:00", "24:00", 80, null), slot(6, "23:00", "23:30", 90, null))))
                .isEqualTo("Khung mọi ngày 22:00–24:00 chồng với khung thứ Bảy 23:00–23:30");
    }

    @Test
    void parsesHourMinuteAndMidnightEnd() {
        assertThat(TimePricing.parse("06:30")).isEqualTo(LocalTime.of(6, 30));
        assertThat(TimePricing.parse("24:00")).isEqualTo(TimePricing.END_OF_DAY);
        assertThat(TimePricing.hhmm(TimePricing.END_OF_DAY)).isEqualTo("24:00");
        assertThat(TimePricing.parse("6:30")).isNull();
        assertThat(TimePricing.parse("25:00")).isNull();
    }

    @Test
    void parseAcceptsTheFirstAndLastMinuteOfTheDayAndRefusesTheNextValue() {
        assertThat(TimePricing.parse("00:00")).isEqualTo(LocalTime.MIDNIGHT);
        assertThat(TimePricing.parse("23:59")).isEqualTo(LocalTime.of(23, 59));
        assertThat(TimePricing.parse("23:60")).isNull();
        assertThat(TimePricing.parse("24:01")).isNull();
    }
}
