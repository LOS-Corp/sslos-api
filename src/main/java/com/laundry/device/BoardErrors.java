package com.laundry.device;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mã lỗi bo mạch gửi lên ({@code DOOR_OPEN}...) nói bằng câu khách và nhân viên hiểu được (HT6-13, L1-02). Mã lạ giữ nguyên, kèm
 * chữ "mã" để nhân viên đọc cho kỹ thuật.
 */
public final class BoardErrors {

    /** Các mã firmware LaundryOS_GA25 / LaundryOS_DRYER / LaundryOS_RETROFIT đang gửi. */
    private static final Map<String, String> TEXT = Map.of(
            "DOOR_OPEN", "cửa máy bị mở giữa chừng",
            "NO_RUN_SIGNAL", "máy không báo đang chạy",
            "RUN_TOO_LONG", "máy chạy quá lâu mà chưa xong",
            "SERIAL_STOP", "máy bị dừng bằng lệnh kỹ thuật");

    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)*");
    /** "Máy báo lỗi: DOOR_OPEN" đã lưu trước khi có bảng dịch. */
    private static final Pattern STORED = Pattern.compile("^((?:Máy báo lỗi|Máy tự báo lỗi): )(" + CODE.pattern() + ")$");

    private BoardErrors() {
    }

    /** Câu cho một mã lỗi; rỗng khi bo không gửi mã. */
    public static String text(String code) {
        if (code == null || code.isBlank()) return "";
        String c = code.strip();
        String known = TEXT.get(c);
        if (known != null) return known;
        return CODE.matcher(c).matches() ? "mã " + c : c;
    }

    /** Lý do đã lưu, dịch phần mã nếu còn là mã gốc; câu khác giữ nguyên. */
    public static String reason(String stored) {
        if (stored == null) return null;
        Matcher m = STORED.matcher(stored);
        return m.matches() ? m.group(1) + text(m.group(2)) : stored;
    }
}
