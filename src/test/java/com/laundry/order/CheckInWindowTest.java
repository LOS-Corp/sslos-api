package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.machine.MachineRepository;
import com.laundry.payment.PaymentService;
import com.laundry.user.UserRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Cửa sổ làm thủ tục (BR-07): trước giờ mở check-in thì mời quay lại, quá ân hạn thì đóng; vé của đơn đã kết thúc hoặc
 * chưa trả không kích hoạt được máy. Đi qua đường nhân viên kích hoạt để không phụ thuộc vé QR.
 */
class CheckInWindowTest {

    static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");
    final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    final OrderRepository orders = mock(OrderRepository.class);
    final BookingSupport support = mock(BookingSupport.class);
    final ActivationService activation = mock(ActivationService.class);
    final ReassignmentService reassignment = mock(ReassignmentService.class);
    final CheckInService checkIn = new CheckInService(orders, mock(MachineRepository.class), mock(UserRepository.class), support,
            activation, reassignment, mock(PaymentService.class), mock(DeviceCommandService.class),
            mock(AuditService.class), mock(FoundItemRepository.class), mock(FoundItemLocker.class), mock(OrderEventLog.class), mock(DrumCheckService.class), clock,
            com.laundry.machine.TestPricing.flat(), new com.laundry.assisted.LockerCodeThrottle(clock),
            com.laundry.issue.TestRefunds.saying(""));

    final Order o = new Order();
    final OrderLeg leg = new OrderLeg();

    CheckInWindowTest() {
        o.setCode("DDDDDD");
        o.setChannel(Order.Channel.APP);
        o.setService(Order.Service.WASH);
        o.setStatus(Order.Status.CONFIRMED);
        o.setCheckinOpensAt(NOW.minus(Duration.ofMinutes(5)));
        o.setCheckinDeadlineAt(NOW.plus(Duration.ofMinutes(10)));
        leg.setOrderId(o.getId());
        leg.setLegNo(1);
        leg.setMachineId(UUID.randomUUID());
        leg.setStatus(OrderLeg.Status.SCHEDULED);
        when(orders.lock(o.getId())).thenReturn(Optional.of(o));
        when(support.legs(o.getId())).thenReturn(List.of(leg));
        when(support.policy(o)).thenReturn(new OrderPolicy(10, 3, 15, 5, 5, 10, 20, 1000, 60, 30));
    }

    /** Biên dưới: trước giờ bắt đầu một giây thì TOO_EARLY, máy không được kích hoạt. */
    @Test
    void oneSecondBeforeTheWindowOpensIsTooEarly() {
        o.setCheckinOpensAt(NOW.plusSeconds(1));
        CheckInService.Result r = checkIn.staffActivate(o.getId(), "Kiosk lỗi, khách tới quầy");
        assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.TOO_EARLY);
        assertThat(r.getUntil()).isEqualTo(NOW.plusSeconds(1));
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        verify(activation, never()).activate(any(), any(), any(), any(), any(), anyInt());
    }

    /** Biên trên: quá hạn check-in (T+10) một giây thì CHECKIN_CLOSED, máy không được kích hoạt. */
    @Test
    void oneSecondAfterTheDeadlineIsClosed() {
        o.setCheckinDeadlineAt(NOW.minusSeconds(1));
        CheckInService.Result r = checkIn.staffActivate(o.getId(), "Kiosk lỗi, khách tới quầy");
        assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.CHECKIN_CLOSED);
        assertThat(leg.getStatus()).isEqualTo(OrderLeg.Status.SCHEDULED);
        verify(activation, never()).activate(any(), any(), any(), any(), any(), anyInt());
    }

    /** L1-04: khách đã tới và chờ dọn lồng, hạn giữ vừa hết mà đơn chưa kịp đóng: không nói khách hết giờ check-in. */
    @Test
    void anOrderHeldForTheDrumIsClosingNotLate() {
        o.setCheckinDeadlineAt(NOW.minusSeconds(1));
        o.setPaidAmount(20_000);
        when(reassignment.heldForDrum(o, leg)).thenReturn(true);
        CheckInService.Result r = checkIn.staffActivate(o.getId(), "Kiosk lỗi, khách tới quầy");
        assertThat(r.getOutcome()).isEqualTo(CheckInService.Outcome.CLOSING);
        assertThat(r.getMessage()).contains("Đã hết giờ chờ dọn lồng", "không tính vi phạm", "mã phiếu hoàn tiền")
                .doesNotContain("check-in");
        verify(activation, never()).activate(any(), any(), any(), any(), any(), anyInt());
    }

    /** Vé của đơn đã hoàn tất, hủy, không đến hoặc hết hạn giữ chỗ không còn hiệu lực; đơn chưa trả cũng bị từ chối. */
    @Test
    void ticketOfAClosedOrUnpaidOrderIsRejected() {
        for (Order.Status closed : List.of(Order.Status.COMPLETED, Order.Status.CANCELLED, Order.Status.NO_SHOW,
                Order.Status.EXPIRED, Order.Status.HOLD)) {
            o.setStatus(closed);
            assertThatThrownBy(() -> checkIn.staffActivate(o.getId(), "Kiosk lỗi, khách tới quầy"))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.ORDER_STATE);
        }
        verify(activation, never()).activate(any(), any(), any(), any(), any(), anyInt());
    }

    /** Kích hoạt tay của nhân viên bắt buộc lý do. */
    @Test
    void staffActivationNeedsAReason() {
        assertThatThrownBy(() -> checkIn.staffActivate(o.getId(), "  "))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.REASON_REQUIRED);
    }
}
