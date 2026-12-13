package com.laundry.common;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;

/** Thao tác nhạy cảm bắt buộc ghi lý do (§2). */
public final class Reasons {

    /** Theo cột lý do ngắn nhất trong cơ sở dữ liệu; dài hơn thì cả thao tác bị từ chối với câu không rõ nguyên nhân. */
    public static final int MAX = 255;

    private Reasons() {
    }

    public static String require(String reason) {
        if (reason == null || reason.strip().length() < 3) throw new BusinessException(ErrorCode.REASON_REQUIRED);
        String r = reason.strip();
        if (r.length() > MAX) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Lý do tối đa " + MAX + " ký tự, bạn đang nhập " + r.length() + " ký tự. Rút ngắn rồi thử lại.");
        }
        return r;
    }
}
