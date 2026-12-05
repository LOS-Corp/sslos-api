package com.laundry.order;

import com.laundry.store.StoreSettings;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/**
 * Bản chụp tham số lúc đặt (orders.policy_snapshot): đổi cấu hình cửa hàng không ảnh hưởng đơn đã xác nhận (§16).
 *
 * @param depositPercent tối thiểu phải trả lúc đặt (20%, hoặc 100% khi khách đang bị phạt vi phạm lặp lại)
 * @param rescheduleBeforeMinutes đổi giờ miễn phí 1 lần, trước giờ bắt đầu bấy nhiêu phút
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
    private final int depositRoundingVnd;
    private final int rescheduleBeforeMinutes;
    private final int dryerExtensionMaxMinutes;

    public OrderPolicy(int earlyCheckinMinutes, int graceMinutes, int startWindowMinutes, int unloadMinutes, int cleanupMinutes, int transferMinutes, int transferExtensionMinutes, int depositPercent, int depositRoundingVnd, int rescheduleBeforeMinutes, int dryerExtensionMaxMinutes) {
        this.earlyCheckinMinutes = earlyCheckinMinutes;
        this.graceMinutes = graceMinutes;
        this.startWindowMinutes = startWindowMinutes;
        this.unloadMinutes = unloadMinutes;
        this.cleanupMinutes = cleanupMinutes;
        this.transferMinutes = transferMinutes;
        this.transferExtensionMinutes = transferExtensionMinutes;
        this.depositPercent = depositPercent;
        this.depositRoundingVnd = depositRoundingVnd;
        this.rescheduleBeforeMinutes = rescheduleBeforeMinutes;
        this.dryerExtensionMaxMinutes = dryerExtensionMaxMinutes;
    }

    public static OrderPolicy from(StoreSettings s, int depositPercent) {
        return new OrderPolicy(s.getEarlyCheckinMinutes(), s.getGraceMinutes(), s.getStartWindowMinutes(),
                s.getUnloadMinutes(), s.getCleanupMinutes(), s.getTransferMinutes(), s.getTransferExtensionMinutes(),
                depositPercent, s.getDepositRoundingVnd(), s.getRescheduleBeforeMinutes(), s.getDryerExtensionMaxMinutes());
    }
}
