package com.laundry.store;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;

/**
 * Số điện thoại của cửa hàng (VC-03): khách gọi từ kiosk, hóa đơn, web nên ngoài di động còn nhận số bàn và tổng đài. Khác
 * {@link com.laundry.common.Phones} (chỉ di động, lưu +84…): lưu dạng số trong nước như chủ cửa hàng gõ. Web quản lý chép lại quy
 * tắc và câu báo lỗi này.
 */
final class StorePhone {

    static final String INVALID = "Số điện thoại cửa hàng không hợp lệ. Nhận số di động 10 số (đầu 03, 05, 07, 08, 09),"
            + " số bàn 10 hoặc 11 số (đầu 02), tổng đài 8 đến 10 số (đầu 1800, 1900).";

    private static final String VALID = "0[35789]\\d{8}|02\\d{8,9}|1[89]00\\d{4,6}";

    private StorePhone() {
    }

    /** Bỏ khoảng trắng, dấu chấm, gạch; để trống được (xóa số). */
    static String normalize(String raw) {
        String digits = raw.replaceAll("[\\s.\\-]", "");
        if (!digits.isEmpty() && !digits.matches(VALID)) throw new BusinessException(ErrorCode.VALIDATION_FAILED, INVALID);
        return digits;
    }
}
