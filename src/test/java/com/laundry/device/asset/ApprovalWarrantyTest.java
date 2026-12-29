package com.laundry.device.asset;

import com.laundry.common.error.BusinessException;
import com.laundry.device.DeviceAdminService;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** UAT B9d: duyệt bo không nhận hạn bảo hành đã qua. */
class ApprovalWarrantyTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 11);

    @Test
    void pastWarrantyIsRefused() {
        assertThatThrownBy(() -> DeviceAssetService.requireWarrantyNotPast(LocalDate.of(2020, 1, 1), TODAY))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Ngày hết bảo hành đã qua");
    }

    @Test
    void todayFutureOrNoWarrantyPass() {
        assertThatCode(() -> DeviceAssetService.requireWarrantyNotPast(TODAY, TODAY)).doesNotThrowAnyException();
        assertThatCode(() -> DeviceAssetService.requireWarrantyNotPast(TODAY.plusYears(1), TODAY)).doesNotThrowAnyException();
        assertThatCode(() -> DeviceAssetService.requireWarrantyNotPast(null, TODAY)).doesNotThrowAnyException();
    }

    @Test
    void approveChecksBeforeApprovingTheDevice() {
        DeviceAdminService devices = mock(DeviceAdminService.class);
        DeviceAssetService service = new DeviceAssetService(null, devices, null, null);
        var input = new DeviceAssetService.AssetInput(UUID.randomUUID(), 8_500_000L, LocalDate.of(2020, 1, 1), null);
        assertThatThrownBy(() -> service.approve("ESP-1", "fp", input)).isInstanceOf(BusinessException.class);
        verify(devices, never()).approve(any(), any());
    }

    @Test
    void warrantyThatEndedYesterdayIsRefused() {
        assertThatThrownBy(() -> DeviceAssetService.requireWarrantyNotPast(TODAY.minusDays(1), TODAY))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Ngày hết bảo hành đã qua");
    }
}
