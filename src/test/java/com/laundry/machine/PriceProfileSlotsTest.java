package com.laundry.machine;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.store.StoreService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P4: khung giờ trên profile giá: kiểm hợp lệ, không chồng nhau, ghi đè cả danh sách khi sửa, giá theo giờ của máy. */
class PriceProfileSlotsTest {

    final PriceProfileRepository profiles = mock(PriceProfileRepository.class);
    final PriceProfileSlotRepository slots = mock(PriceProfileSlotRepository.class);
    final MachineRepository machines = mock(MachineRepository.class);
    final StoreService store = mock(StoreService.class);
    final PriceProfileService service = new PriceProfileService(profiles, mock(PriceProfilePackRepository.class),
            mock(DryerTimePackRepository.class), machines, mock(AuditService.class), slots, store);

    final PriceProfile profile = new PriceProfile();

    PriceProfileSlotsTest() {
        profile.setName("Giặt 9 kg");
        profile.setMachineType(Machine.Type.WASHER);
        profile.setPriceVnd(30_000);
        profile.setCycleMinutes(30);
        when(profiles.lock(profile.getId())).thenReturn(Optional.of(profile));
        when(profiles.findAll()).thenReturn(List.of(profile));
        when(slots.save(any())).thenAnswer(inv -> inv.getArgument(0));
        com.laundry.store.StoreSettings settings = new com.laundry.store.StoreSettings();
        settings.setTimezone("Asia/Ho_Chi_Minh");
        when(store.settings()).thenReturn(settings);
    }

    private static PriceProfileService.SlotView slot(Integer day, String from, String to, int percent, String label) {
        return new PriceProfileService.SlotView(day, from, to, percent, label);
    }

    private PriceProfileService.ProfileInput input(List<PriceProfileService.SlotView> list) {
        return new PriceProfileService.ProfileInput("Giặt 9 kg", null, Machine.Type.WASHER, 30_000, 30, List.of(), null, list);
    }

    @Test
    void overlappingSlotsAreRefusedWithAClearMessage() {
        BusinessException e = catchThrowableOfType(BusinessException.class, () -> service.update(profile.getId(),
                input(List.of(slot(null, "06:00", "09:00", 80, "Sáng"), slot(2, "08:30", "10:00", 90, "Thứ Ba"))),
                "Thêm khung", null));
        assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(e.getMessage()).isEqualTo("Khung mọi ngày 06:00–09:00 chồng với khung thứ Ba 08:30–10:00");
        verify(slots, never()).save(any());
    }

    @Test
    void invalidSlotFieldsAreRefused() {
        assertThat(catchThrowableOfType(BusinessException.class,
                () -> PriceProfileService.validSlots(List.of(slot(null, "09:00", "08:00", 80, null)))).getMessage())
                .isEqualTo("Khung 09:00–08:00: giờ kết thúc phải sau giờ bắt đầu, trong cùng ngày");
        assertThat(catchThrowableOfType(BusinessException.class,
                () -> PriceProfileService.validSlots(List.of(slot(null, "09:00", "10:00", 40, null)))).getMessage())
                .isEqualTo("Hệ số giá từ 50% đến 200%");
        assertThat(catchThrowableOfType(BusinessException.class,
                () -> PriceProfileService.validSlots(List.of(slot(8, "09:00", "10:00", 80, null)))).getMessage())
                .isEqualTo("Thứ của khung giờ không hợp lệ");
        assertThat(catchThrowableOfType(BusinessException.class,
                () -> PriceProfileService.validSlots(List.of(slot(null, "9h", "10:00", 80, null)))).getMessage())
                .isEqualTo("Giờ của khung phải dạng HH:mm");
    }

    @Test
    void updateReplacesTheWholeSlotListAndReturnsIt() {
        PriceProfileSlot old = TestPricing.slot(profile.getId(), 1, "06:00", "07:00", 90, "Cũ");
        when(slots.findByProfileIdOrderByDisplayOrderAsc(profile.getId())).thenReturn(List.of(old));

        PriceProfileService.ProfileView view = service.update(profile.getId(),
                input(List.of(slot(6, "13:00", "17:00", 80, " Thấp điểm "), slot(null, "22:00", "24:00", 70, ""))),
                "Đặt khung", null);

        verify(slots).deleteAll(List.of(old));
        ArgumentCaptor<PriceProfileSlot> saved = ArgumentCaptor.forClass(PriceProfileSlot.class);
        verify(slots, atLeastOnce()).save(saved.capture());
        assertThat(saved.getAllValues()).hasSize(2);
        assertThat(saved.getAllValues().get(1).getEndsAt()).isEqualTo(TimePricing.END_OF_DAY);
        assertThat(view.getSlots()).containsExactly(slot(6, "13:00", "17:00", 80, "Thấp điểm"),
                slot(null, "22:00", "24:00", 70, null));
        assertThat(saved.getAllValues().get(0).getStartsAt()).isEqualTo(LocalTime.of(13, 0));
    }

    @Test
    void machinePriceFollowsTheSlotOfItsProfileAndAMachineWithoutProfileKeepsItsOwnPrice() {
        Machine attached = new Machine();
        attached.setPriceProfileId(profile.getId());
        attached.setPriceVnd(30_000L);
        when(slots.findByProfileIdOrderByDisplayOrderAsc(profile.getId()))
                .thenReturn(List.of(TestPricing.slot(profile.getId(), 1, "06:00", "09:00", 80, "Sáng sớm")));
        Instant mondayMorning = Instant.parse("2026-12-21T00:30:00Z"); // 07:30 thứ Hai giờ Việt Nam
        TimePricing.Applied a = service.quote(attached, mondayMorning);
        assertThat(a.getPriceVnd()).isEqualTo(24_000L);
        assertThat(a.getListPriceVnd()).isEqualTo(30_000L);
        assertThat(a.getLabel()).isEqualTo("Sáng sớm");

        Machine own = new Machine();
        own.setPriceVnd(35_000L);
        assertThat(service.priceAt(own, mondayMorning)).isEqualTo(35_000L);
    }

    @Test
    void percentIsAcceptedFrom50To200Only() {
        for (int percent : new int[]{50, 200}) {
            assertThat(PriceProfileService.validSlots(List.of(slot(null, "09:00", "10:00", percent, null))))
                    .extracting(TimePricing.Slot::getPercent).containsExactly(percent);
        }
        for (int percent : new int[]{49, 201}) {
            assertThat(catchThrowableOfType(BusinessException.class,
                    () -> PriceProfileService.validSlots(List.of(slot(null, "09:00", "10:00", percent, null)))).getMessage())
                    .isEqualTo("Hệ số giá từ 50% đến 200%");
        }
    }

    @Test
    void weekdayIsAcceptedFrom1To7Only() {
        for (int day : new int[]{1, 7}) {
            assertThat(PriceProfileService.validSlots(List.of(slot(day, "09:00", "10:00", 80, null))))
                    .extracting(TimePricing.Slot::getDayOfWeek).containsExactly(day);
        }
        assertThat(catchThrowableOfType(BusinessException.class,
                () -> PriceProfileService.validSlots(List.of(slot(0, "09:00", "10:00", 80, null)))).getMessage())
                .isEqualTo("Thứ của khung giờ không hợp lệ");
    }
}
