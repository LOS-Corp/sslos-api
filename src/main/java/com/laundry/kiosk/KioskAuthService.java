package com.laundry.kiosk;

import com.laundry.audit.AuditService;
import com.laundry.common.Reasons;
import com.laundry.common.Tokens;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.security.Actor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Khóa kiosk: sinh một lần, chỉ trả bản gốc lúc tạo/đổi; DB lưu SHA-256. */
@Service
@RequiredArgsConstructor
public class KioskAuthService {

    private static final long TOUCH_EVERY_MS = 60_000;
    /** Kiosk dùng chung khi tắt khóa ({@code app.kiosk.require-key=false}): đơn tạo ở kiosk gắn vào bản ghi này. */
    public static final String OPEN_KIOSK_CODE = "KIOSK";

    /**
     * true (mặc định): bắt buộc X-Kiosk-Key, kiosk nhận khóa qua ghép bằng mã 6 số do Quản trị viên duyệt, để người lạ
     * gọi thẳng ip:port không thao tác được kiosk. false (chỉ dùng thử nghiệm): mọi request /api/kiosk/** không kèm khóa
     * được coi là kiosk dùng chung {@link #OPEN_KIOSK_CODE}.
     */
    @Value("${app.kiosk.require-key:true}")
    private boolean requireKey;

    private final KioskRepository kiosks;
    private final AuditService audit;
    private final Clock clock;
    private final Map<UUID, Long> lastTouch = new ConcurrentHashMap<>();

    public boolean keyRequired() {
        return requireKey;
    }

    @Transactional
    public Actor.Kiosk authenticate(String apiKey) {
        Optional<Kiosk> found = kiosks.findByApiKeyHash(Tokens.sha256Hex(apiKey));
        if (!found.isPresent()) {
            return null;
        }
        Kiosk kiosk = found.get();
        if (!kiosk.isActive()) {
            return null;
        }
        touch(kiosk);
        return new Actor.Kiosk(kiosk.getId(), kiosk.getCode());
    }

    /**
     * Chế độ không khóa: kiosk dùng chung (tự tạo lần đầu). Rỗng khi đang bắt buộc khóa, hoặc khi Quản trị viên đã tắt
     * kiosk dùng chung.
     */
    @Transactional
    public Actor.Kiosk openKiosk() {
        if (requireKey) {
            return null;
        }
        Optional<Kiosk> found = kiosks.findByCode(OPEN_KIOSK_CODE);
        if (!found.isPresent()) {
            // Khóa ngẫu nhiên không ai biết: kiosk này chỉ dùng được qua chế độ không khóa (hoặc ghép mã khi bật lại khóa).
            kiosks.insertIfMissing(OPEN_KIOSK_CODE, "Kiosk tại cửa hàng", Tokens.sha256Hex("kio_" + Tokens.random(32)));
            found = kiosks.findByCode(OPEN_KIOSK_CODE);
        }
        if (!found.isPresent()) {
            return null;
        }
        Kiosk kiosk = found.get();
        if (!kiosk.isActive()) {
            return null;
        }
        touch(kiosk);
        return new Actor.Kiosk(kiosk.getId(), kiosk.getCode());
    }

    /**
     * Kiosk mà khóa này thuộc về (hoặc kiosk dùng chung ở chế độ không khóa) đang bị Quản trị viên tắt. Khác với khóa sai:
     * khóa vẫn còn hiệu lực, bật lại là kiosk dùng tiếp nên kiosk không được xóa khóa.
     */
    @Transactional(readOnly = true)
    public boolean disabled(String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            Optional<Kiosk> owner = kiosks.findByApiKeyHash(Tokens.sha256Hex(apiKey.trim()));
            if (owner.isPresent()) return !owner.get().isActive();
        }
        if (requireKey) return false;
        Optional<Kiosk> shared = kiosks.findByCode(OPEN_KIOSK_CODE);
        return shared.isPresent() && !shared.get().isActive();
    }

    private void touch(Kiosk k) {
        long now = clock.millis();
        Long last = lastTouch.get(k.getId());
        if (last == null || now - last > TOUCH_EVERY_MS) {
            lastTouch.put(k.getId(), now);
            kiosks.touch(k.getId(), Instant.ofEpochMilli(now));
        }
    }

    /** {@code paired}: kiosk đang có khóa (đã ghép); chưa ghép hoặc đã thu hồi thì false. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class KioskView {
        private final UUID id;
        private final String code;
        private final String name;
        private final String status;
        private final Instant lastSeenAt;
        private final boolean paired;

        public KioskView(UUID id, String code, String name, String status, Instant lastSeenAt, boolean paired) {
            this.id = id;
            this.code = code;
            this.name = name;
            this.status = status;
            this.lastSeenAt = lastSeenAt;
            this.paired = paired;
        }

        static KioskView of(Kiosk k) {
            return new KioskView(k.getId(), k.getCode(), k.getName(), k.getStatus(), k.getLastSeenAt(), k.getApiKeyHash() != null);
        }
    }

    public List<KioskView> list() {
        List<KioskView> views = new ArrayList<>();
        for (Kiosk k : kiosks.findAll()) {
            views.add(KioskView.of(k));
        }
        return views;
    }

    /** Tạo kiosk chưa có khóa; kiosk nhận khóa khi Quản trị viên ghép bằng mã 6 số trên màn hình kiosk. */
    @Transactional
    public KioskView create(String code, String name) {
        if (kiosks.existsByCode(code)) {
            throw new BusinessException(ErrorCode.CONFLICT, "Mã kiosk đã tồn tại");
        }
        Kiosk k = new Kiosk();
        k.setCode(code);
        k.setName(name);
        kiosks.save(k);
        audit.user("KIOSK_CREATED", "kiosk", k.getId().toString(), "Tạo kiosk " + code, null, Map.of("code", code));
        return KioskView.of(k);
    }

    /**
     * Thu hồi khóa: máy kiosk đang dùng khóa bị từ chối ngay và về màn ghép. Chỉ sau khi thu hồi mới ghép kiosk này với
     * máy khác (hoặc ghép lại) được.
     */
    @Transactional
    public KioskView revokeKey(UUID id, String reason) {
        Optional<Kiosk> found = kiosks.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("kiosk");
        }
        Kiosk k = found.get();
        String why = Reasons.require(reason);
        if (k.getApiKeyHash() == null) {
            throw new BusinessException(ErrorCode.CONFLICT, "Kiosk chưa ghép, không có khóa để thu hồi");
        }
        k.setApiKeyHash(null);
        lastTouch.remove(id);
        audit.user("KIOSK_KEY_REVOKED", "kiosk", id.toString(), why, null, null);
        return KioskView.of(k);
    }

    @Transactional
    public KioskView setStatus(UUID id, boolean active, String reason) {
        Optional<Kiosk> found = kiosks.findById(id);
        if (!found.isPresent()) {
            throw BusinessException.notFound("kiosk");
        }
        Kiosk k = found.get();
        String before = k.getStatus();
        k.setStatus(active ? "ACTIVE" : "DISABLED");
        audit.user("KIOSK_STATUS", "kiosk", id.toString(), Reasons.require(reason),
                Map.of("status", before), Map.of("status", k.getStatus()));
        return KioskView.of(k);
    }
}
