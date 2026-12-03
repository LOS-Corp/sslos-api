package com.laundry.order;

import com.laundry.common.Phones;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Hoá đơn kiosk in sau khi đơn tự giặt / sấy trả xong (đặt ngay) hoặc check-in (đặt trước trên app): thông tin đơn, QR vé
 * để check-in / check-out, và mã giảm giá in sẵn ở trạng thái chờ ({@link VoucherService#pendingForReceipt}). Mã chỉ có
 * hiệu lực sau khi khách lấy hết đồ, quét lại QR ở kiosk và xác nhận lồng sạch. In lại nhiều lần vẫn là cùng một mã.
 */
@Service
@RequiredArgsConstructor
public class KioskReceiptService {

    private static final Set<Order.Status> PRINTABLE = Set.of(Order.Status.CONFIRMED, Order.Status.IN_PROGRESS,
            Order.Status.COMPLETED);

    private final OrderRepository orders;
    private final OrderViews views;
    private final VoucherService vouchers;
    private final UserRepository users;
    private final StoreService store;
    private final Clock clock;

    /**
     * {@code voucher} null: không in mã (chương trình tắt, đơn có đồ bỏ quên, mã đã bị thu hồi...).
     * {@code voucherValidDays} / {@code voucherMinOrderVnd}: điều kiện in kèm mã.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class KioskReceipt {
        private final OrderViews.OrderView order;
        private final String storeName;
        private final String storeAddress;
        private final String storePhone;
        private final String phoneLast4;
        private final VoucherService.VoucherView voucher;
        private final int voucherValidDays;
        private final long voucherMinOrderVnd;
        private final Instant printedAt;

        public KioskReceipt(OrderViews.OrderView order, String storeName, String storeAddress, String storePhone, String phoneLast4, VoucherService.VoucherView voucher, int voucherValidDays, long voucherMinOrderVnd, Instant printedAt) {
            this.order = order;
            this.storeName = storeName;
            this.storeAddress = storeAddress;
            this.storePhone = storePhone;
            this.phoneLast4 = phoneLast4;
            this.voucher = voucher;
            this.voucherValidDays = voucherValidDays;
            this.voucherMinOrderVnd = voucherMinOrderVnd;
            this.printedAt = printedAt;
        }
    }

    @Transactional
    public KioskReceipt receipt(UUID orderId) {
        Optional<Order> found = orders.lock(orderId);
        if (!found.isPresent()) {
            throw BusinessException.notFound("đơn");
        }
        Order o = found.get();
        if (o.getService() == Order.Service.LAUNDRY) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn giặt hộ không in hoá đơn ở bước này");
        }
        if (!PRINTABLE.contains(o.getStatus()) || o.getPaidAmount() <= 0) {
            throw new BusinessException(ErrorCode.ORDER_STATE, "Đơn chưa thanh toán nên chưa in hoá đơn");
        }
        Voucher v = vouchers.pendingForReceipt(o);
        StoreSettings s = store.settings();
        String phone = o.getGuestPhone();
        if (o.getCustomerId() != null) {
            // Khách có tài khoản: ưu tiên số điện thoại của tài khoản, không có thì dùng số khách vãng lai.
            Optional<User> user = users.findById(o.getCustomerId());
            if (user.isPresent() && user.get().getPhone() != null) {
                phone = user.get().getPhone();
            }
        }
        return new KioskReceipt(views.view(o, true), s.getName(), s.getAddress(), s.getPhone(),
                phone == null ? null : Phones.lastFour(phone), v == null ? null : vouchers.viewOf(v),
                s.getVoucherValidDays(), s.getVoucherMinOrderVnd(), clock.instant());
    }
}
