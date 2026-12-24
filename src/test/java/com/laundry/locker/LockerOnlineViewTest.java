package com.laundry.locker;

import com.laundry.assisted.LockerAssignmentRepository;
import com.laundry.audit.AuditService;
import com.laundry.device.DeviceCommandService;
import com.laundry.order.BookingSupport;
import com.laundry.realtime.RealtimePublisher;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** UAT A1b: danh sách tủ cho web quản lý biết bo của tủ còn kết nối không, để không hiện trạng thái cửa cũ như đang thật. */
class LockerOnlineViewTest {

    final LockerRepository lockers = mock(LockerRepository.class);
    final LockerCompartmentRepository compartments = mock(LockerCompartmentRepository.class);
    final DeviceCommandService devices = mock(DeviceCommandService.class);
    final LockerAdminController controller = new LockerAdminController(lockers, compartments, mock(AuditService.class), devices,
            mock(LockerAssignmentRepository.class), mock(BookingSupport.class), mock(RealtimePublisher.class), mock(org.springframework.jdbc.core.JdbcTemplate.class));

    static Locker locker(String code) {
        Locker l = new Locker();
        l.setCode(code);
        l.setAdminStatus("ACTIVE");
        return l;
    }

    @Test
    void listReportsWhetherEachLockerBoardIsConnected() {
        Locker on = locker("L-02");
        Locker off = locker("L-01");
        when(lockers.findAll()).thenReturn(List.of(on, off));
        when(compartments.findByLockerIdOrderByCompartmentNo(on.getId())).thenReturn(List.of());
        when(compartments.findByLockerIdOrderByCompartmentNo(off.getId())).thenReturn(List.of());
        when(devices.isLockerOnline(on.getId())).thenReturn(true);
        when(devices.isLockerOnline(off.getId())).thenReturn(false);

        List<LockerAdminController.LockerView> out = controller.list();

        assertThat(out).extracting(LockerAdminController.LockerView::getCode, LockerAdminController.LockerView::isOnline)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("L-02", true), org.assertj.core.groups.Tuple.tuple("L-01", false));
    }
}
