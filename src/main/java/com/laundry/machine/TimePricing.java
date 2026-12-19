package com.laundry.machine;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

/**
 * P4: giá theo khung giờ của profile giá (lớp thuần, không Spring). Lượt bắt đầu lúc {@code at} (giờ cửa hàng) rơi vào
 * khung [startsAt, endsAt) thì giá = giá gốc × percent / 100, làm tròn tới 1.000 đ (tối thiểu 1.000 đ). Khung đúng thứ
 * được ưu tiên hơn khung "mọi ngày"; không khung nào khớp thì giữ giá gốc.
 */
public final class TimePricing {

    public static final int MIN_PERCENT = 50;
    public static final int MAX_PERCENT = 200;

    private TimePricing() {
    }

    /** Một khung giờ. {@code dayOfWeek}: ISO 1 = thứ Hai … 7 = Chủ nhật; null = mọi ngày. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Slot {
        private final Integer dayOfWeek;
        private final LocalTime startsAt;
        private final LocalTime endsAt;
        private final int percent;
        private final String label;

        public Slot(Integer dayOfWeek, LocalTime startsAt, LocalTime endsAt, int percent, String label) {
            this.dayOfWeek = dayOfWeek;
            this.startsAt = startsAt;
            this.endsAt = endsAt;
            this.percent = percent;
            this.label = label;
        }

        boolean covers(int isoDay, LocalTime time) {
            return (dayOfWeek == null || dayOfWeek == isoDay) && !time.isBefore(startsAt) && time.isBefore(endsAt);
        }
    }

    /**
     * Giá áp dụng: {@code priceVnd} là giá khách trả, {@code listPriceVnd} là giá gốc của profile/máy, {@code label} là
     * nhãn khung khớp (null = không khung nào). {@code percent} = 100 khi không khớp khung. Máy chưa có giá: hai giá null.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Applied {
        private final Long priceVnd;
        private final Long listPriceVnd;
        private final String label;
        private final int percent;

        public Applied(Long priceVnd, Long listPriceVnd, String label, int percent) {
            this.priceVnd = priceVnd;
            this.listPriceVnd = listPriceVnd;
            this.label = label;
            this.percent = percent;
        }

        public static Applied plain(Long priceVnd) {
            return new Applied(priceVnd, priceVnd, null, 100);
        }
    }

    public static long priceAt(long basePrice, List<Slot> slots, Instant at, ZoneId zone) {
        return apply(basePrice, slots, at, zone).getPriceVnd();
    }

    public static Applied apply(long basePrice, List<Slot> slots, Instant at, ZoneId zone) {
        Slot slot = match(slots, at, zone);
        if (slot == null) return Applied.plain(basePrice);
        return new Applied(scale(basePrice, slot.getPercent()), basePrice, slot.getLabel(), slot.getPercent());
    }

    /** Khung khớp lúc {@code at}: khung đúng thứ trước, rồi khung mọi ngày; null = không khớp. */
    static Slot match(List<Slot> slots, Instant at, ZoneId zone) {
        if (slots == null || slots.isEmpty() || at == null) return null;
        ZonedDateTime local = at.atZone(zone);
        int isoDay = local.getDayOfWeek().getValue();
        LocalTime time = local.toLocalTime();
        Slot everyDay = null;
        for (Slot s : slots) {
            if (!s.covers(isoDay, time)) continue;
            if (s.getDayOfWeek() != null) return s;
            if (everyDay == null) everyDay = s;
        }
        return everyDay;
    }

    /** Giá × percent / 100, làm tròn tới 1.000 đ, tối thiểu 1.000 đ. */
    static long scale(long basePrice, int percent) {
        double raw = basePrice * (double) percent / 100.0;
        return Math.max(1000L, Math.round(raw / 1000.0) * 1000L);
    }

    /**
     * Khung chồng nhau trong cùng profile (cùng thứ, hoặc một bên là mọi ngày): trả câu báo lỗi; null = hợp lệ. Khung
     * chạm biên (một khung hết đúng lúc khung kia bắt đầu) không tính là chồng.
     */
    public static String overlap(List<Slot> slots) {
        for (int i = 0; i < slots.size(); i++) {
            for (int j = i + 1; j < slots.size(); j++) {
                Slot a = slots.get(i);
                Slot b = slots.get(j);
                boolean sameDay = a.getDayOfWeek() == null || b.getDayOfWeek() == null
                        || a.getDayOfWeek().equals(b.getDayOfWeek());
                if (sameDay && a.getStartsAt().isBefore(b.getEndsAt()) && b.getStartsAt().isBefore(a.getEndsAt())) {
                    return "Khung " + describe(a) + " chồng với khung " + describe(b);
                }
            }
        }
        return null;
    }

    /** Ví dụ "thứ Hai 06:00–09:00", "mọi ngày 22:00–24:00". */
    public static String describe(Slot s) {
        return dayName(s.getDayOfWeek()) + " " + hhmm(s.getStartsAt()) + "–" + hhmm(s.getEndsAt());
    }

    /** Hết ngày: "24:00" lưu thành 23:59:59 (kiểu TIME của Java không có 24:00). */
    public static final LocalTime END_OF_DAY = LocalTime.of(23, 59, 59);

    /** "HH:mm"; {@link #END_OF_DAY} hiện "24:00". */
    public static String hhmm(LocalTime t) {
        if (!t.isBefore(END_OF_DAY)) return "24:00";
        return String.format("%02d:%02d", t.getHour(), t.getMinute());
    }

    /** Đọc "HH:mm" (00:00–24:00); sai định dạng trả null. */
    public static LocalTime parse(String text) {
        if (text == null) return null;
        String v = text.trim();
        if (v.equals("24:00")) return END_OF_DAY;
        if (!v.matches("\\d{2}:\\d{2}")) return null;
        int h = Integer.parseInt(v.substring(0, 2));
        int m = Integer.parseInt(v.substring(3));
        if (h > 23 || m > 59) return null;
        return LocalTime.of(h, m);
    }

    public static String dayName(Integer isoDay) {
        if (isoDay == null) return "mọi ngày";
        switch (isoDay) {
            case 1: return "thứ Hai";
            case 2: return "thứ Ba";
            case 3: return "thứ Tư";
            case 4: return "thứ Năm";
            case 5: return "thứ Sáu";
            case 6: return "thứ Bảy";
            case 7: return "Chủ nhật";
            default: return "thứ " + isoDay;
        }
    }
}
