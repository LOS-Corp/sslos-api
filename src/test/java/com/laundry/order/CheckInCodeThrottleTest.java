package com.laundry.order;

import com.laundry.assisted.LockerCodeThrottle;
import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.machine.MachineRepository;
import com.laundry.payment.PaymentService;
import com.laundry.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** KT-04, HT2-02: đoán mã đơn + 4 số cuối bị chặn theo từng mã đơn, chung bộ đếm với luồng giặt hộ. */
class CheckInCodeThrottleTest {
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-22T03:00:00Z"), ZoneOffset.UTC);
    private final OrderRepository orders = mock(OrderRepository.class);
    private final LockerCodeThrottle throttle = new LockerCodeThrottle(clock);
    private final CheckInService checkIn = new CheckInService(orders, mock(MachineRepository.class), mock(UserRepository.class),
            mock(BookingSupport.class), mock(ActivationService.class), mock(ReassignmentService.class), mock(PaymentService.class),
            mock(DeviceCommandService.class), mock(AuditService.class), mock(FoundItemRepository.class), mock(FoundItemLocker.class),
            mock(OrderEventLog.class), mock(DrumCheckService.class), clock, com.laundry.machine.TestPricing.flat(), throttle,
            com.laundry.issue.TestRefunds.saying(""));
    private final UUID kiosk = UUID.randomUUID();
    private final Order o = new Order();

    @BeforeEach
    void setUp() {
        o.setService(Order.Service.WASH);
        o.setGuestPhone("+84901234567");
        when(orders.findByCode("K6GY94")).thenReturn(Optional.of(o));
        when(orders.findByQrTokenHash(QrCodes.hash("ve"))).thenReturn(Optional.of(o));
    }

    private void refused(UUID at, String code, String last4, ErrorCode expected) {
        assertThatThrownBy(() -> checkIn.find(at, null, code, last4))
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(expected));
    }

    private String message(UUID at, String code, String last4) {
        try {
            checkIn.find(at, null, code, last4);
        } catch (BusinessException e) {
            return e.getMessage();
        }
        throw new AssertionError("accepted");
    }

    @Test
    void theSixthTryOfOneOrderIsBlockedOnEveryKioskButItsQrWorks() {
        for (int i = 0; i < 4; i++) refused(kiosk, "K6GY94", "000" + i, ErrorCode.NOT_FOUND);
        refused(kiosk, "K6GY94", "0004", ErrorCode.TOO_MANY_REQUESTS); // lần làm khóa đã là lỗi khóa (T9-01)
        refused(kiosk, "K6GY94", "4567", ErrorCode.TOO_MANY_REQUESTS);
        refused(UUID.randomUUID(), "k6gy94 ", "4567", ErrorCode.TOO_MANY_REQUESTS);
        assertThat(checkIn.find(kiosk, "ve", null, null)).isSameAs(o);
    }

    @Test
    void wrongTriesOfOneOrderNeverBlockAnotherOrder() {
        for (int i = 0; i < 4; i++) refused(kiosk, "ABC234", "4567", ErrorCode.NOT_FOUND);
        refused(kiosk, "ABC234", "4567", ErrorCode.TOO_MANY_REQUESTS);
        refused(kiosk, "ABC234", "4567", ErrorCode.TOO_MANY_REQUESTS);
        assertThat(checkIn.find(kiosk, null, "K6GY94", "4567")).isSameAs(o);
    }

    @Test
    void eachWrongTryTellsHowManyAreLeft() {
        assertThat(message(kiosk, "K6GY94", "0000")).contains("Còn 4 lần thử").contains("quét QR");
        for (int i = 0; i < 2; i++) message(kiosk, "K6GY94", "0000");
        assertThat(message(kiosk, "K6GY94", "0000")).contains("Còn 1 lần thử");
        assertThat(message(kiosk, "K6GY94", "0000"))
                .isEqualTo("Nhập sai mã đơn hoặc số điện thoại nhiều lần nên mã K6GY94 tạm khóa. "
                        + "Chờ 10 phút rồi thử lại, quét QR trên vé, hoặc gọi nhân viên.");
    }

    /** Đơn tự giặt gõ ở màn tủ: lần thứ năm gõ đúng vẫn tra được ở /lookup, vì màn tủ chỉ tìm đơn giặt hộ. */
    @Test
    void theRightCodeAsTheFifthTryAtTheLockerScreenStillWorks() {
        for (int i = 0; i < 4; i++) refused(kiosk, "K6GY94", "0000", ErrorCode.NOT_FOUND);
        assertThat(throttle.failedAtLocker(kiosk, "K6GY94", "4567")).isZero();
        assertThat(checkIn.find(kiosk, null, "K6GY94", "4567")).isSameAs(o);
        assertThat(checkIn.find(kiosk, null, "K6GY94", "4567")).isSameAs(o);
    }

    @Test
    void wrongQrIsNeverCounted() {
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> checkIn.find(kiosk, "khong-co", null, null)).isInstanceOf(BusinessException.class);
        }
        assertThat(checkIn.find(kiosk, null, "K6GY94", "4567")).isSameAs(o);
    }

    @Test
    void theRightCodeClearsTheCountEvenForALaundryOrder() {
        for (int i = 0; i < 4; i++) refused(kiosk, "K6GY94", "0000", ErrorCode.NOT_FOUND);
        o.setService(Order.Service.LAUNDRY);
        refused(kiosk, "K6GY94", "4567", ErrorCode.LAUNDRY_ORDER);
        for (int i = 0; i < 4; i++) refused(kiosk, "K6GY94", "0000", ErrorCode.NOT_FOUND);
        refused(kiosk, "K6GY94", "4567", ErrorCode.LAUNDRY_ORDER);
    }

    /** Kiosk tra màn tủ rồi tra tiếp /lookup cùng mã: một lần gõ chỉ tính một lần sai. */
    @Test
    void oneEntryTriedOnBothPathsCountsOnce() {
        for (int i = 0; i < 4; i++) {
            throttle.failedAtLocker(kiosk, "k6gy94", "0000");
            refused(kiosk, "K6GY94", "0000", ErrorCode.NOT_FOUND);
        }
        refused(kiosk, "K6GY94", "0000", ErrorCode.TOO_MANY_REQUESTS);
        refused(kiosk, "K6GY94", "4567", ErrorCode.TOO_MANY_REQUESTS);
    }

    /** Lần thứ năm sai ở màn tủ làm khóa; tra tiếp cùng mã ở /lookup cũng phải trả lỗi khóa, không trả "không đúng". */
    @Test
    void theLockingTryIsALockErrorOnBothPaths() {
        for (int i = 0; i < 4; i++) refused(kiosk, "K6GY94", "0000", ErrorCode.NOT_FOUND);
        assertThat(throttle.failedAtLocker(kiosk, "K6GY94", "0000")).isZero();
        refused(kiosk, "K6GY94", "0000", ErrorCode.TOO_MANY_REQUESTS);
    }
}
