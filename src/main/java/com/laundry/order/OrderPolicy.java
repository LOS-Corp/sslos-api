package com.laundry.order;

import com.laundry.store.StoreSettings;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/**
 * Bản chụp tham số lúc đặt (orders.policy_snapshot): đổi cấu hình cửa hàng không ảnh hưởng đơn đã xác nhận (§16).
 *
 * @param depositPercent tối thiểu phải trả lúc đặt (20%, hoặc 100% khi khách đang bị phạt vi phạm lặp lại)
 * @param forfeitPercent bị giữ khi hủy muộn / không đến: luôn là % tiền giữ chỗ của cửa hàng (§11.1 "vẫn chỉ mất 20%")
 */
@Getter
@EqualsAndHashCode
@ToString
public final class OrderPolicy {
    private final int earlyCheckinMinutes;
    private final int graceMinutes;
    private final int startWindowMinutes;
    private final int unloadMinutes;
    private final int cleanupMinutes;
    private final int transferMinutes;
    private final int transferExtensionMinutes;
    private final int depositPercent;
    private final int forfeitPercent;
    private final int depositRoundingVnd;
    private final int freeCancelBeforeMinutes;
    private final int freeCancelAfterBookingMinutes;
    private final int dryerExtensionMaxMinutes;

    public OrderPolicy(int earlyCheckinMinutes, int graceMinutes, int startWindowMinutes, int unloadMinutes, int cleanupMinutes, int transferMinutes, int transferExtensionMinutes, int depositPercent, int forfeitPercent, int depositRoundingVnd, int freeCancelBeforeMinutes, int freeCancelAfterBookingMinutes, int dryerExtensionMaxMinutes) {
        this.earlyCheckinMinutes = earlyCheckinMinutes;
        this.graceMinutes = graceMinutes;
        this.startWindowMinutes = startWindowMinutes;
        this.unloadMinutes = unloadMinutes;
        this.cleanupMinutes = cleanupMinutes;
        this.transferMinutes = transferMinutes;
        this.transferExtensionMinutes = transferExtensionMinutes;
        this.depositPercent = depositPercent;
        this.forfeitPercent = forfeitPercent;
        this.depositRoundingVnd = depositRoundingVnd;
        this.freeCancelBeforeMinutes = freeCancelBeforeMinutes;
        this.freeCancelAfterBookingMinutes = freeCancelAfterBookingMinutes;
        this.dryerExtensionMaxMinutes = dryerExtensionMaxMinutes;
    }

    public static OrderPolicy from(StoreSettings s, int depositPercent) {
        return new OrderPolicy(s.getEarlyCheckinMinutes(), s.getGraceMinutes(), s.getStartWindowMinutes(),
                s.getUnloadMinutes(), s.getCleanupMinutes(), s.getTransferMinutes(), s.getTransferExtensionMinutes(),
                depositPercent, s.getDepositPercent(), s.getDepositRoundingVnd(), s.getFreeCancelBeforeMinutes(),
                s.getFreeCancelAfterBookingMinutes(), s.getDryerExtensionMaxMinutes());
    }
}
