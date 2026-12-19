package com.laundry.machine;

import com.laundry.audit.AuditService;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** P4: PriceProfileService thật trên repository giả cho test đơn: không khung giờ nào thì giá lượt = giá riêng của máy. */
public final class TestPricing {

    private TestPricing() {
    }

    /** Không khung giờ: mọi máy giữ giá riêng. */
    public static PriceProfileService flat() {
        return with(List.of(), "Asia/Ho_Chi_Minh");
    }

    /** Các khung giờ cho sẵn (mọi profile), múi giờ cửa hàng {@code timezone}. */
    public static PriceProfileService with(List<PriceProfileSlot> slots, String timezone) {
        PriceProfileSlotRepository slotRepo = mock(PriceProfileSlotRepository.class);
        when(slotRepo.listAll()).thenReturn(slots);
        when(slotRepo.findByProfileIdOrderByDisplayOrderAsc(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> {
            Object id = inv.getArgument(0);
            return slots.stream().filter(s -> s.getProfileId().equals(id)).toList();
        });
        StoreService store = mock(StoreService.class);
        StoreSettings settings = new StoreSettings();
        settings.setTimezone(timezone);
        when(store.settings()).thenReturn(settings);
        return new PriceProfileService(mock(PriceProfileRepository.class), mock(PriceProfilePackRepository.class),
                mock(DryerTimePackRepository.class), mock(MachineRepository.class), mock(AuditService.class), slotRepo, store);
    }

    public static PriceProfileSlot slot(java.util.UUID profileId, Integer dayOfWeek, String from, String to, int percent,
                                        String label) {
        PriceProfileSlot s = new PriceProfileSlot();
        s.setProfileId(profileId);
        s.setDayOfWeek(dayOfWeek == null ? null : dayOfWeek.shortValue());
        s.setStartsAt(TimePricing.parse(from));
        s.setEndsAt(TimePricing.parse(to));
        s.setPercent((short) percent);
        s.setLabel(label);
        return s;
    }
}
