package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Check-out tại kiosk: khách giặt / sấy xong quét lại QR đơn, xác nhận đã lấy hết đồ và lồng máy đã sạch. Máy nhường ngay
 * cho khách sau (như "Đã lấy hết đồ") và khách nhận mã giảm giá cho lần sau ({@link VoucherService#rewardCheckout}).
 * Bấm "Đã lấy hết đồ" trên app / trang theo dõi đơn vẫn nhường máy nhưng không có mã: phải ra tận máy và kiosk.
 */
@Service
@RequiredArgsConstructor
public class CheckoutService {

    private final MachineRunService runs;
    private final VoucherService vouchers;
    private final OrderRepository orders;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Result {
        private final Order order;
        private final Voucher voucher;
        private final String noRewardReason;
        private final boolean printed;

        public Result(Order order, Voucher voucher, String noRewardReason, boolean printed) {
            this.order = order;
            this.voucher = voucher;
            this.noRewardReason = noRewardReason;
            this.printed = printed;
        }
    }

    @Transactional
    public Result checkout(UUID orderId, boolean itemsTaken, boolean drumClean) {
        if (!itemsTaken || !drumClean) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Xác nhận đã lấy hết đồ và lồng máy đã sạch");
        }
        runs.unloadedByCustomer(orderId);
        Order o = orders.lock(orderId).orElseThrow();
        VoucherService.Reward reward = vouchers.rewardCheckout(o);
        return new Result(o, reward.getVoucher(), reward.getReason(), reward.isPrinted());
    }
}
