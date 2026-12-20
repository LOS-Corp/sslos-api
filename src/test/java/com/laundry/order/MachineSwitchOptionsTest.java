package com.laundry.order;

import com.laundry.device.DeviceCommandService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import com.laundry.machine.MachineReservation;
import com.laundry.notification.NotificationService;
import com.laundry.payment.PaymentService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Đổi máy cho lượt chưa chạy (BR-34): máy hư chỉ đổi miễn phí sang máy cùng loại cùng giá hoặc rẻ hơn; muốn máy lớn
 * hơn thì trả phần chênh; không còn máy phù hợp đang trống thì danh sách rỗng.
 */
class MachineSwitchOptionsTest {

    static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");

    final OrderRepository orders = mock(OrderRepository.class);
    final OrderLegRepository legs = mock(OrderLegRepository.class);
    final MachineRepository machines = mock(MachineRepository.class);
    final BookingSupport support = mock(BookingSupport.class);
    final DeviceCommandService devices = mock(DeviceCommandService.class);
    final ScheduleSnapshot schedule = mock(ScheduleSnapshot.class);
    final ReassignmentService reassignment = mock(ReassignmentService.class);
    final MachineSwitchService switches = new MachineSwitchService(mock(MachineSwitchRepository.class), orders, legs,
            machines, support, reassignment, devices, mock(PaymentService.class),
            mock(NotificationService.class), mock(com.laundry.issue.IssueReportRepository.class),
            mock(OrderEventLog.class), mock(BookingService.class), mock(MachineRunService.class), Clock.fixed(NOW, ZoneOffset.UTC),
            com.laundry.machine.TestPricing.flat());

    final UUID customer = UUID.randomUUID();
    final Order o = new Order();
    final OrderLeg leg = new OrderLeg();
    final Machine current = washer("W01", 30_000, "8");
    final Machine sameCheaper = washer("W02", 25_000, "8");
    final Machine bigger = washer("W03", 40_000, "12");
    final MachineSwitchService.Requester who = new MachineSwitchService.Requester(customer, null);

    static Machine washer(String code, long price, String kg) {
        Machine m = new Machine();
        m.setCode(code);
        m.setMachineType(Machine.Type.WASHER);
        m.setDeploymentStatus(Machine.DeploymentStatus.ACTIVE);
        m.setPriceVnd(price);
        m.setCapacityKg(new BigDecimal(kg));
        return m;
    }

    MachineSwitchOptionsTest() {
        o.setCode("GGGGGG");
        o.setCustomerId(customer);
        o.setService(Order.Service.WASH);
        o.setStatus(Order.Status.CONFIRMED);
        leg.setOrderId(o.getId());
        leg.setLegNo(1);
        leg.setMachineId(current.getId());
        leg.setMachineType(Machine.Type.WASHER);
        leg.setCapacityKg(new BigDecimal("8"));
        leg.setPriceAmount(30_000);
        leg.setStatus(OrderLeg.Status.SCHEDULED);
        MachineReservation r = new MachineReservation();
        r.setStartsAt(NOW.plusSeconds(1800));
        r.setEndsAt(NOW.plusSeconds(5400));
        when(orders.findById(o.getId())).thenReturn(Optional.of(o));
        when(legs.findByOrderIdOrderByLegNo(o.getId())).thenReturn(List.of(leg));
        when(machines.findByMachineTypeOrderByDisplayOrderAscCodeAsc(Machine.Type.WASHER))
                .thenReturn(List.of(current, sameCheaper, bigger));
        when(support.reservation(leg)).thenReturn(r);
        when(reassignment.endOn(any(), any(), any(), any(), any())).thenReturn(r.getEndsAt());
        when(support.snapshot(any(), any(), any())).thenReturn(schedule);
        when(devices.isOnline(any())).thenReturn(true);
        when(schedule.free(any(), any(), any(), any())).thenReturn(true);
    }

    private List<String> codes(List<MachineSwitchService.Option> options) {
        return options.stream().map(MachineSwitchService.Option::getCode).toList();
    }

    /** Máy hư (BROKEN): chỉ máy cùng loại cùng giá hoặc rẻ hơn, không có máy đắt hơn, không có chính máy đang giữ. */
    @Test
    void brokenMachineOffersOnlySameOrCheaperMachinesForFree() {
        List<MachineSwitchService.Option> options = switches.options(o.getId(), 1, MachineSwitch.Reason.BROKEN, who);
        assertThat(codes(options)).containsExactly("W02");
        assertThat(options.get(0).getPriceDiff()).isNegative();
    }

    /** Muốn máy lớn hơn (UPSIZE): chỉ máy tải trọng lớn hơn, kèm phần chênh phải trả thêm. */
    @Test
    void upsizeOffersOnlyLargerMachinesWithThePriceDifference() {
        List<MachineSwitchService.Option> options = switches.options(o.getId(), 1, MachineSwitch.Reason.UPSIZE, who);
        assertThat(codes(options)).containsExactly("W03");
        assertThat(options.get(0).getPriceDiff()).isEqualTo(10_000);
        // Không khung giờ: giá gốc = giá áp, không nhãn (H7).
        assertThat(options.get(0).getListPriceVnd()).isEqualTo(40_000L);
        assertThat(options.get(0).getPriceLabel()).isNull();
    }

    /** H7: máy mới đang trong khung giờ giảm giá: giá áp, giá gốc và nhãn khung tại giờ bắt đầu mới của chặng. */
    @Test
    void optionsCarryTheListPriceAndLabelOfTheTimeSlot() {
        UUID offPeak = UUID.randomUUID();
        bigger.setPriceProfileId(offPeak);
        // Giờ bắt đầu mới = giờ đã giữ, 10:30 giờ Việt Nam.
        MachineSwitchService priced = new MachineSwitchService(mock(MachineSwitchRepository.class), orders, legs,
                machines, support, reassignment, devices, mock(PaymentService.class),
                mock(NotificationService.class), mock(com.laundry.issue.IssueReportRepository.class),
                mock(OrderEventLog.class), mock(BookingService.class), mock(MachineRunService.class),
                Clock.fixed(NOW, ZoneOffset.UTC), com.laundry.machine.TestPricing.with(List.of(
                        com.laundry.machine.TestPricing.slot(offPeak, null, "10:00", "12:00", 50, "Thấp điểm")),
                        "Asia/Ho_Chi_Minh"));

        List<MachineSwitchService.Option> options = priced.options(o.getId(), 1, MachineSwitch.Reason.UPSIZE, who);

        assertThat(codes(options)).containsExactly("W03");
        assertThat(options.get(0).getPriceVnd()).isEqualTo(20_000);
        assertThat(options.get(0).getListPriceVnd()).isEqualTo(40_000L);
        assertThat(options.get(0).getPriceLabel()).isEqualTo("Thấp điểm");
        assertThat(options.get(0).getPriceDiff()).isEqualTo(-10_000);
    }

    /** Mọi máy cùng loại đều bận hoặc mất kết nối thì không còn máy nào để đổi. */
    @Test
    void noFreeMachineOfTheSameTypeLeavesNothingToSwitchTo() {
        when(schedule.free(any(), any(), any(), any())).thenReturn(false);
        assertThat(switches.options(o.getId(), 1, MachineSwitch.Reason.BROKEN, who)).isEmpty();
        when(schedule.free(any(), any(), any(), any())).thenReturn(true);
        when(devices.isOnline(any())).thenReturn(false);
        assertThat(switches.options(o.getId(), 1, MachineSwitch.Reason.UPSIZE, who)).isEmpty();
    }
}
