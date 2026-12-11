package com.laundry.common;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;

/**
 * Số điện thoại lưu dạng E.164: "0901234567" -> "+84901234567".
 *
 * <p>Quy tắc chung cho mọi số được lưu (kiosk, đăng ký, sửa hồ sơ, tạo tài khoản; UAT B8a): số Việt Nam (+84, hoặc gõ
 * bắt đầu bằng 0) phải là số di động 10 số, đầu 03, 05, 07, 08, 09; số nước khác (gõ 00 hoặc +) theo dạng quốc tế
 * 8–15 chữ số. Web khách, web quản lý và kiosk chép lại đúng quy tắc và câu báo lỗi này để báo sớm.
 */
public final class Phones {

    /** Câu báo lỗi chung; giao diện dùng cùng câu này. */
    public static final String INVALID = "Số điện thoại không hợp lệ. Số di động Việt Nam gồm 10 số, bắt đầu bằng 03, 05, 07, 08 hoặc 09.";

    private static final String INTERNATIONAL = "^\\+[1-9][0-9]{7,14}$";
    private static final String VIETNAM_MOBILE = "^\\+84[35789][0-9]{8}$";

    private Phones() {
    }

    /** Chuẩn hóa và kiểm tra theo quy tắc chung; dùng cho mọi số sẽ được lưu. */
    public static String normalize(String raw) {
        String e164 = toE164(raw);
        if (e164 == null) return null;
        if (!e164.matches(INTERNATIONAL) || (e164.startsWith("+84") && !e164.matches(VIETNAM_MOBILE))) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, INVALID);
        }
        return e164;
    }

    /**
     * Chỉ để tra cứu đơn đã có (TrackLookup): chấp nhận cả số cũ lưu trước quy tắc chung (ví dụ +84123456789), miễn đúng
     * dạng quốc tế.
     */
    public static String normalizeForLookup(String raw) {
        String e164 = toE164(raw);
        if (e164 == null) return null;
        if (!e164.matches(INTERNATIONAL)) throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Số điện thoại không hợp lệ");
        return e164;
    }

    private static String toE164(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String digits = raw.replaceAll("[\\s.\\-()]", "");
        if (digits.startsWith("00")) digits = "+" + digits.substring(2);
        if (digits.startsWith("0")) digits = "+84" + digits.substring(1);
        if (!digits.startsWith("+")) digits = "+" + digits;
        return digits;
    }

    /** 4 số cuối, dùng khi check-in bằng mã đơn (mất điện thoại). */
    public static String lastFour(String e164) {
        return e164 == null || e164.length() < 4 ? "" : e164.substring(e164.length() - 4);
    }

    /** "+84901234567" -> "+84*****4567" cho màn hình kiosk / nhật ký. */
    public static String mask(String e164) {
        if (e164 == null || e164.length() < 7) return e164;
        return e164.substring(0, 3) + "*".repeat(e164.length() - 7) + e164.substring(e164.length() - 4);
    }
}
