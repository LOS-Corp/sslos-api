package com.laundry.kiosk;

import com.laundry.audit.AuditService;
import com.laundry.common.Reasons;
import com.laundry.common.Tokens;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Ghép kiosk bằng mã 6 số (kiểu đăng nhập TV), thay cho việc gõ khóa dài trên màn hình kiosk:
 * <ol>
 *   <li>Kiosk chưa cài gọi {@link #start()}: nhận mã 6 số (hiện to trên màn hình) và poll token (giữ trong máy).</li>
 *   <li>Quản trị viên nhập mã trên trang quản lý, chọn kiosk: {@link #approve} cấp khóa mới cho kiosk đó.</li>
 *   <li>Kiosk hỏi {@link #poll} bằng poll token: nhận khóa rồi lưu như trước. Mạng rớt đúng lúc nhận thì hỏi lại vẫn có khóa, tới
 *       khi mã hết hạn.</li>
 * </ol>
 * Mã chỉ để Quản trị viên chỉ ra "màn hình kiosk này"; không ai lấy được khóa nếu không giữ poll token, và mã không
 * tự cấp quyền gì khi chưa có người duyệt. Mã hết hạn sau {@link #TTL}.
 */
@Service
@RequiredArgsConstructor
public class KioskPairingService {

    static final Duration TTL = Duration.ofMinutes(10);
    /** Chặn spam tạo mã từ mạng nội bộ (mỗi màn kiosk chỉ cần một mã). */
    static final int MAX_PENDING = 50;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final NamedParameterJdbcTemplate jdbc;
    private final KioskRepository kiosks;
    private final AuditService audit;
    private final Clock clock;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Started {
        private final UUID pairingId;
        private final String code;
        private final String pollToken;
        private final Instant expiresAt;

        public Started(UUID pairingId, String code, String pollToken, Instant expiresAt) {
            this.pairingId = pairingId;
            this.code = code;
            this.pollToken = pollToken;
            this.expiresAt = expiresAt;
        }
    }

    /** Trạng thái cho kiosk: PENDING / EXPIRED / APPROVED (kèm khóa, tới khi mã hết hạn) / CLAIMED (khóa đã bị thu hồi). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Status {
        private final String status;
        private final Instant expiresAt;
        private final String apiKey;
        private final String kioskCode;
        private final String kioskName;

        public Status(String status, Instant expiresAt, String apiKey, String kioskCode, String kioskName) {
            this.status = status;
            this.expiresAt = expiresAt;
            this.apiKey = apiKey;
            this.kioskCode = kioskCode;
            this.kioskName = kioskName;
        }
    }

    @Transactional
    public Started start() {
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);
        // Dọn mã hết hạn (giữ lại 1 giờ để kiosk còn đọc được trạng thái EXPIRED) và khóa chưa ai nhận.
        jdbc.update("delete from kiosk_pairings where expires_at < :cutoff",
                Map.of("cutoff", Timestamp.from(now.minus(Duration.ofHours(1)))));
        jdbc.update("update kiosk_pairings set issued_key = null where issued_key is not null and expires_at < :now",
                Map.of("now", nowTs));
        Integer pending = jdbc.queryForObject("select count(*) from kiosk_pairings where status = 'PENDING' and expires_at > :now",
                Map.of("now", nowTs), Integer.class);
        if (pending != null && pending >= MAX_PENDING) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS);
        }

        String pollToken = "kpt_" + Tokens.random(32);
        Instant expiresAt = now.plus(TTL);
        for (int attempt = 0; attempt < 10; attempt++) {
            String code = String.format("%06d", RANDOM.nextInt(1_000_000));
            // Mã PENDING đã hết hạn vẫn giữ chỗ trong unique index: nhả trước khi dùng lại.
            jdbc.update("delete from kiosk_pairings where code = :code and status = 'PENDING' and expires_at < :now",
                    Map.of("code", code, "now", nowTs));
            UUID id = UUID.randomUUID();
            // Trùng mã đang chờ thì bỏ qua (không ném lỗi, để không hỏng transaction) và thử mã khác.
            int inserted = jdbc.update("insert into kiosk_pairings (id, code, poll_token_hash, expires_at)\n"
                    + "values (:id, :code, :hash, :expires)\n"
                    + "on conflict (code) where status = 'PENDING' do nothing\n",
                    new MapSqlParameterSource("id", id).addValue("code", code)
                    .addValue("hash", Tokens.sha256Hex(pollToken)).addValue("expires", Timestamp.from(expiresAt)));
            if (inserted == 1) {
                return new Started(id, code, pollToken, expiresAt);
            }
        }
        throw new BusinessException(ErrorCode.CONFLICT, "Chưa tạo được mã ghép, vui lòng thử lại");
    }

    /** Kiosk hỏi trạng thái; đã duyệt thì lần nào hỏi cũng kèm khóa cho tới khi mã hết hạn hoặc khóa bị thu hồi. */
    @Transactional
    public Status poll(UUID pairingId, String pollToken) {
        List<Map<String, Object>> rows = jdbc.queryForList("select p.poll_token_hash, p.status, p.expires_at, p.issued_key, k.api_key_hash, k.code as kiosk_code, k.name as kiosk_name\n"
                + "from kiosk_pairings p left join kiosks k on k.id = p.kiosk_id\n"
                + "where p.id = :id for update of p\n", Map.of("id", pairingId));
        if (rows.isEmpty() || pollToken == null || !sameHash((String) rows.get(0).get("poll_token_hash"), Tokens.sha256Hex(pollToken))) {
            throw BusinessException.notFound("mã ghép");
        }
        Map<String, Object> row = rows.get(0);
        String status = (String) row.get("status");
        Instant expiresAt = ((Timestamp) row.get("expires_at")).toInstant();
        boolean expired = !expiresAt.isAfter(clock.instant());
        String kioskCode = (String) row.get("kiosk_code");
        String kioskName = (String) row.get("kiosk_name");
        if ("APPROVED".equals(status) && row.get("issued_key") != null && !expired) {
            String key = (String) row.get("issued_key");
            if (!Tokens.sha256Hex(key).equals(row.get("api_key_hash"))) {
                // Khóa đã bị thu hồi trước khi mã hết hạn: không đưa lại khóa cũ.
                jdbc.update("update kiosk_pairings set status = 'CLAIMED', issued_key = null where id = :id",
                        Map.of("id", pairingId));
                return new Status("CLAIMED", expiresAt, null, kioskCode, kioskName);
            }
            jdbc.update("update kiosk_pairings set claimed_at = coalesce(claimed_at, :now) where id = :id",
                    Map.of("id", pairingId, "now", Timestamp.from(clock.instant())));
            return new Status("APPROVED", expiresAt, key, kioskCode, kioskName);
        }
        if ("CLAIMED".equals(status)) {
            return new Status("CLAIMED", expiresAt, null, kioskCode, kioskName);
        }
        if (expired) {
            return new Status("EXPIRED", expiresAt, null, null, null);
        }
        return new Status("PENDING", expiresAt, null, null, null);
    }

    /**
     * Quản trị viên duyệt mã đang hiện trên kiosk: cấp khóa cho {@code kioskId}. Chỉ ghép được kiosk chưa có khóa; kiosk đang
     * có khóa (đang được một máy dùng) phải thu hồi khóa trước, để không ai lấy mất kiosk đang chạy bằng một lần ghép.
     */
    @Transactional
    public KioskAuthService.KioskView approve(UUID kioskId, String code, String reason) {
        String why = Reasons.require(reason);
        String normalized = code == null ? "" : code.replaceAll("\\s", "");
        if (!normalized.matches("\\d{6}")) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Mã ghép gồm 6 chữ số");
        }
        Optional<Kiosk> foundKiosk = kiosks.findById(kioskId);
        if (!foundKiosk.isPresent()) {
            throw BusinessException.notFound("kiosk");
        }
        Kiosk k = foundKiosk.get();
        if (!k.isActive()) {
            throw new BusinessException(ErrorCode.CONFLICT, "Kiosk đang tắt; bật kiosk trước khi ghép");
        }
        if (k.getApiKeyHash() != null) {
            throw new BusinessException(ErrorCode.CONFLICT, "Kiosk " + k.getCode() + " đang có khóa (đã ghép). Thu hồi khóa trước khi ghép lại.");
        }
        List<UUID> found = jdbc.queryForList("select id from kiosk_pairings\n"
                + "where code = :code and status = 'PENDING' and expires_at > :now for update\n",
                Map.of("code", normalized, "now", Timestamp.from(clock.instant())), UUID.class);
        if (found.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Mã ghép không đúng hoặc đã hết hạn. Xem lại mã đang hiện trên kiosk.");
        }
        String key = "kio_" + Tokens.random(32);
        // Gắn khóa có điều kiện: hai lần duyệt cùng lúc cho một kiosk thì chỉ một lần thắng.
        if (kiosks.assignKeyIfUnpaired(kioskId, Tokens.sha256Hex(key)) == 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "Kiosk " + k.getCode() + " vừa được ghép. Thu hồi khóa trước khi ghép lại.");
        }
        jdbc.update("update kiosk_pairings set status = 'APPROVED', kiosk_id = :kiosk, issued_key = :key, approved_at = :now\n"
                + "where id = :id\n", new MapSqlParameterSource("kiosk", kioskId).addValue("key", key)
                .addValue("now", Timestamp.from(clock.instant())).addValue("id", found.get(0)));
        audit.user("KIOSK_PAIRED", "kiosk", kioskId.toString(), why, null, Map.of("code", k.getCode()));
        return KioskAuthService.KioskView.of(kiosks.findById(kioskId).get());
    }

    private static boolean sameHash(String a, String b) {
        return a != null && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
