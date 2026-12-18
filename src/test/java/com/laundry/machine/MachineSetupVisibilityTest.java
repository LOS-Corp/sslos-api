package com.laundry.machine;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** UAT B9a: máy đang lắp đặt không "Sẵn sàng" và không hiện cho khách. */
class MachineSetupVisibilityTest {

    private static MachineDtos.MachineView view(String code, Machine.DeploymentStatus d) {
        return new MachineDtos.MachineView(UUID.randomUUID(), code, code, Machine.Type.WASHER, BigDecimal.TEN, 40, 50000L,
                false, Machine.AdminStatus.ACTIVE, null, MachineStatusResolver.DisplayStatus.READY, true, "ESP-1", null,
                null, 0, List.of(), null, null, d, null, null, null, 0L);
    }

    @Test
    void onlyActiveAndMaintenanceMachinesAreOpened() {
        assertThat(MachineStatusResolver.opened(Machine.DeploymentStatus.ACTIVE)).isTrue();
        assertThat(MachineStatusResolver.opened(Machine.DeploymentStatus.MAINTENANCE)).isTrue();
        for (Machine.DeploymentStatus d : List.of(Machine.DeploymentStatus.UNASSIGNED, Machine.DeploymentStatus.PROVISIONED,
                Machine.DeploymentStatus.TESTING, Machine.DeploymentStatus.TEST_FAILED, Machine.DeploymentStatus.TEST_PASSED)) {
            assertThat(MachineStatusResolver.opened(d)).as(d.name()).isFalse();
        }
    }

    @Test
    void publicListLeavesOutMachinesBeingSetUp() {
        List<MachineDtos.MachineView> out = MachineService.publicOnly(List.of(
                view("W-001", Machine.DeploymentStatus.ACTIVE),
                view("UAT-W1", Machine.DeploymentStatus.PROVISIONED),
                view("W-002", Machine.DeploymentStatus.MAINTENANCE),
                view("W-009", Machine.DeploymentStatus.TEST_PASSED)));
        assertThat(out).extracting(MachineDtos.MachineView::getCode).containsExactly("W-001", "W-002");
    }
}
