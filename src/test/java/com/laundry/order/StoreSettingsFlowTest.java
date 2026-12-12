package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineService;
import com.laundry.machine.PriceProfileService;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.store.StoreDtos;
import com.laundry.store.StoreHour;
import com.laundry.store.StoreService;
import jakarta.persistence.EntityManager;
import jakarta.validation.Validator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** G39, G42, G61, G66, G69, G76: ngày nghỉ và sửa cấu hình trên PostgreSQL thật. */
class StoreSettingsFlowTest extends OrderFlowTestBase {

    @Autowired
    StoreService storeService;
    @Autowired
    PriceProfileService priceProfiles;
    @Autowired
    MachineService machineService;
    @Autowired
    PromotionService promotions;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    Validator validator;
    @Autowired
    EntityManager em;

    @BeforeEach
    void owner() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(customer, "owner@t.local", Set.of(Role.OWNER)), null, List.of()));
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    /** Đơn giặt hộ hẹn gửi sau {@code from} phút, hạn gửi {@code to} phút. */
    private Order laundry(String stage, int from, int to) {
        Order o = order(Order.Service.LAUNDRY, null);
        o.setStatus(Order.Status.CONFIRMED);
        o.setScheduledStartAt(in(from));
        orders.saveAndFlush(o);
        jdbc.update("insert into laundry_jobs (order_id, stage, drop_off_deadline_at, price_per_kg, minimum_amount)"
                + " values (?, ?, ?, 20000, 60000)", o.getId(), stage, java.sql.Timestamp.from(in(to)));
        return o;
    }

    // ---- G39 ----

    @Test
    void aClosureOverAPaidLaundryDropOffIsRefusedWithTheOrderCode() {
        Order o = laundry("AWAITING_DROP_OFF", 300, 360);
        em.flush();
        BusinessException e = catchThrowableOfType(BusinessException.class,
                () -> storeService.addClosure(in(330), in(900), "Nghỉ lễ"));
        assertThat(e.code()).isEqualTo(ErrorCode.CONFIG_BREAKS_ORDERS);
        assertThat(e.getMessage()).contains(o.getCode());
        assertThat(e.details()).isEqualTo(Map.of("orders", List.of(o.getCode())));
    }

    @Test
    void aClosureOutsideTheDropOffWindowOrAfterTheClothesArrivedIsAccepted() {
        laundry("AWAITING_DROP_OFF", 300, 360);
        laundry("RECEIVED", 500, 560);
        em.flush();
        assertThat(storeService.addClosure(in(360), in(900), "Nghỉ lễ").getId()).isNotNull();
    }

    // ---- G66, G69 ----

    @Test
    void thePublicViewCarriesTheAmountsTheDepositIsRoundedWith() {
        assertThat(storeService.publicView().getDepositRoundingVnd()).isEqualTo(storeService.settings().getDepositRoundingVnd());
        assertThat(storeService.publicView().getMinPaymentVnd()).isEqualTo(2_000);
        assertThat(StoreService.MIN_PAYMENT_VND).isEqualTo(VoucherService.MIN_PAYABLE_VND);
    }

    @Test
    void aZeroDepositIsNotAccepted() {
        assertThat(validator.validateValue(StoreDtos.UpdateSettings.class, "depositPercent", 0)).isNotEmpty();
        assertThat(validator.validateValue(StoreDtos.UpdateSettings.class, "depositPercent", 1)).isEmpty();
    }

    // ---- G42, G61, G76 ----

    private static final String STALE = "Dữ liệu vừa được người khác sửa. Tải lại rồi sửa tiếp.";

    private void refusedAsStale(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        BusinessException e = catchThrowableOfType(BusinessException.class, call);
        assertThat(e).isNotNull();
        assertThat(e.code()).isEqualTo(ErrorCode.CONFLICT);
        assertThat(e.getMessage()).isEqualTo(STALE);
    }

    private StoreDtos.UpdateSettings settings(String json) {
        return mapper.readValue(json, StoreDtos.UpdateSettings.class);
    }

    @Test
    void savingStoreSettingsFromAnOldVersionIsRefused() {
        long read = storeService.settings().getVersion();
        long next = storeService.update(settings("{\"address\":\"1 Test\",\"reason\":\"Đổi địa chỉ\",\"expectedVersion\":" + read + "}")).getVersion();
        assertThat(next).isEqualTo(read + 1);
        refusedAsStale(() -> storeService.update(settings("{\"phone\":\"0900000000\",\"reason\":\"Đổi số\",\"expectedVersion\":" + read + "}")));
        // Máy khách bản cũ không gửi phiên bản: vẫn lưu được.
        assertThat(storeService.update(settings("{\"phone\":\"0900000000\",\"reason\":\"Đổi số\"}")).getVersion()).isEqualTo(next + 1);
    }

    @Test
    void savingOpeningHoursReadBeforeSomeoneElseChangedThemIsRefused() {
        List<StoreDtos.HourSlot> read = new ArrayList<>();
        for (StoreDtos.HourView v : storeService.hours(StoreHour.Kind.STAFFED)) {
            read.add(new StoreDtos.HourSlot(v.getDayOfWeek(), v.getOpensAt(), v.getClosesAt()));
        }
        List<StoreDtos.HourSlot> mine = List.of(new StoreDtos.HourSlot(1, LocalTime.of(8, 0), LocalTime.of(9, 0)),
                new StoreDtos.HourSlot(2, LocalTime.of(8, 0), LocalTime.of(9, 30)));
        storeService.replaceHours(StoreHour.Kind.STAFFED, mine, "Đổi ca", read);
        refusedAsStale(() -> storeService.replaceHours(StoreHour.Kind.STAFFED, List.of(), "Đổi ca", read));
        storeService.replaceHours(StoreHour.Kind.STAFFED, List.of(), "Đổi ca", List.of(mine.get(1), mine.get(0)));
        assertThat(storeService.hours(StoreHour.Kind.STAFFED)).isEmpty();
    }

    private PriceProfileService.ProfileInput dryer(long price, int packMinutes) {
        return new PriceProfileService.ProfileInput("G79 sấy", null, Machine.Type.DRYER, price, 40,
                List.of(new PriceProfileService.PackView(packMinutes, 5_000, true)), null);
    }

    @Test
    void savingAPriceProfileFromAnOldVersionIsRefusedEvenWhenOnlyThePacksChanged() {
        PriceProfileService.ProfileView read = priceProfiles.create(dryer(30_000, 10));
        PriceProfileService.ProfileView packsOnly = priceProfiles.update(read.getId(), dryer(30_000, 15), "Đổi gói", read.getVersion());
        assertThat(packsOnly.getVersion()).isGreaterThan(read.getVersion());
        refusedAsStale(() -> priceProfiles.update(read.getId(), dryer(40_000, 10), "Đổi giá", read.getVersion()));
    }

    @Test
    void aPrivatePriceLeavesThePriceListEvenWhenTheAmountIsTheSame() {
        PriceProfileService.ProfileView p = priceProfiles.create(dryer(30_000, 10));
        priceProfiles.assign(d1.getId(), p.getId(), "Theo bảng giá");
        assertThat(d1.getPriceProfileId()).isEqualTo(p.getId());
        machineService.setPrice(d1.getId(), 30_000L, "Giá riêng");
        assertThat(d1.getPriceProfileId()).isNull();
        priceProfiles.update(p.getId(), dryer(40_000, 10), "Tăng giá", null);
        assertThat(d1.getPriceVnd()).isEqualTo(30_000L);
    }

    @Test
    void savingAPromotionFromAnOldVersionIsRefused() {
        PromotionService.PromotionView read = promotions.create(new PromotionService.CreateBody("G79TEST", terms(5_000), "Tạo mã"));
        PromotionService.PromotionView next = promotions.update(read.getId(),
                new PromotionService.UpdateBody(terms(6_000), "Tăng mức", read.getVersion()));
        assertThat(next.getVersion()).isEqualTo(read.getVersion() + 1);
        refusedAsStale(() -> promotions.update(read.getId(), new PromotionService.UpdateBody(terms(7_000), "Tăng mức", read.getVersion())));
    }

    private static PromotionService.Terms terms(long amount) {
        LocalDate today = LocalDate.now();
        return new PromotionService.Terms("Khai trương", Promotion.DiscountType.AMOUNT, amount, null, null, 0,
                today, today.plusDays(7), null, 1);
    }

    @Test
    void maintenanceOverABookedRunNamesTheOrders() {
        Order o = order(Order.Service.WASH, in(70));
        leg(o, 1, w1, OrderLeg.Status.SCHEDULED, 60, 120);
        em.flush();
        BusinessException e = catchThrowableOfType(BusinessException.class,
                () -> machineService.addMaintenance(w1.getId(), in(90), in(200), "Bảo trì"));
        assertThat(e.code()).isEqualTo(ErrorCode.SCHEDULE_CONFLICT);
        assertThat(e.getMessage()).contains(o.getCode());
    }
}
