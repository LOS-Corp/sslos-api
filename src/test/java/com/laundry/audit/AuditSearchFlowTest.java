package com.laundry.audit;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.kiosk.Kiosk;
import com.laundry.store.StoreService;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** VC-06, VQ-03 trên PostgreSQL thật: nhật ký lọc theo ngày của cửa hàng, người làm, loại thao tác. */
@SpringBootTest(properties = {"app.mqtt.enabled=false", "app.jobs.enabled=false"})
@Transactional
class AuditSearchFlowTest {

    private static final LocalDate DAY = LocalDate.of(2031, 5, 10);

    @MockitoBean
    DeviceCommandService devices;
    @Autowired
    AuditController controller;
    @Autowired
    AuditLogRepository logs;
    @Autowired
    UserRepository users;
    @Autowired
    StoreService store;
    @Autowired
    EntityManager em;

    Long early, byUser, late, byKiosk, bySystem;

    @BeforeEach
    void entries() {
        User u = new User();
        u.setEmail("nk-" + UUID.randomUUID() + "@test.local");
        u.setFullName("Đặng Thử Nhật Ký");
        u.setPhone("+84" + (910_000_000L + new java.util.Random().nextInt(9_999_999)));
        u.setPasswordHash("x");
        users.saveAndFlush(u);
        Kiosk k = new Kiosk();
        k.setCode("KNK9");
        k.setName("Quầy Nhật Ký");
        em.persist(k);
        early = log("USER", u.getId(), null, "ORDER_CANCELLED_BY_STAFF", 0, 0);
        byUser = log("USER", u.getId(), null, "MACHINE_UPDATED", 0, 1);
        late = log("USER", u.getId(), null, "MACHINE_UPDATED", 24 * 60, -1);
        byKiosk = log("KIOSK", null, k.getId().toString(), "REFUND_ACCOUNT_SET", 24 * 60, 0);
        bySystem = log("SYSTEM", null, null, "MACHINE_STATUS_CHANGED", 24 * 60, 1);
    }

    /** Một dòng lúc 00:00 ngày {@link #DAY} theo giờ cửa hàng cộng thêm số phút. */
    private Long log(String actorType, UUID userId, String ref, String action, int minutes, int more) {
        AuditLog l = new AuditLog();
        l.setActorType(actorType);
        l.setActorUserId(userId);
        l.setActorRef(ref);
        l.setAction(action);
        l.setEntityType("machine");
        l.setEntityId("nk-test");
        l.setReason("Thử lọc");
        l.setOccurredAt(DAY.atStartOfDay(store.settings().zone()).toInstant().plusSeconds(60L * (minutes + more)));
        return logs.saveAndFlush(l).getId();
    }

    private List<Long> found(LocalDate from, LocalDate to, String actor, String... actions) {
        return controller.search("machine", "nk-test", from, to, actor, List.of(actions), 0, 50).getItems().stream()
                .map(AuditController.AuditView::getId).toList();
    }

    @Test
    void daysAreStoreDaysAndBothEndsCount() {
        assertThat(found(DAY, DAY, null)).containsExactly(late, byUser, early);
        assertThat(found(DAY.plusDays(1), null, null)).containsExactly(bySystem, byKiosk);
        assertThat(found(null, DAY.minusDays(1), null)).isEmpty();
        assertThat(found(null, null, null)).hasSize(5);
        assertThatThrownBy(() -> found(DAY, DAY.minusDays(1), null)).isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    void actorMatchesPartOfTheNameWithoutAccents() {
        assertThat(found(null, null, "dang thu")).containsExactly(late, byUser, early);
        assertThat(found(null, null, "Nhật ký")).containsExactly(byKiosk, late, byUser, early);
        assertThat(found(null, null, "knk9")).containsExactly(byKiosk);
        assertThat(found(null, null, "Hệ thống")).containsExactly(bySystem);
        assertThat(found(null, null, "khongco")).isEmpty();
    }

    @Test
    void actionsCombineWithTheOtherFilters() {
        assertThat(found(null, null, null, "MACHINE_UPDATED")).containsExactly(late, byUser);
        assertThat(found(null, null, null, "MACHINE_UPDATED", "REFUND_ACCOUNT_SET")).containsExactly(byKiosk, late, byUser);
        assertThat(found(DAY, DAY, "đặng", "ORDER_CANCELLED_BY_STAFF")).containsExactly(early);
    }

    /** Không lọc theo đối tượng: trang nhật ký của Chủ và Quản trị viên. */
    @Test
    void worksWithoutAnEntity() {
        assertThat(controller.search(null, null, DAY, DAY, "dang thu nhat ky", null, 0, 50).getItems())
                .extracting(AuditController.AuditView::getId).containsExactly(late, byUser, early);
        assertThat(controller.search(null, null, null, null, null, null, 0, 5).getItems()).hasSize(5);
    }
}
