package com.laundry.kiosk;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface KioskRepository extends JpaRepository<Kiosk, UUID> {

    Optional<Kiosk> findByApiKeyHash(String apiKeyHash);

    boolean existsByCode(String code);

    Optional<Kiosk> findByCode(String code);

    /** Tạo kiosk dùng chung của chế độ không khóa nếu chưa có (không lỗi khi hai request cùng tạo). */
    @Modifying
    @Query(value = "insert into kiosks (id, code, name, api_key_hash) values (gen_random_uuid(), :code, :name, :hash)"
            + " on conflict (code) do nothing", nativeQuery = true)
    void insertIfMissing(String code, String name, String hash);

    /** Gắn khóa cho kiosk chưa có khóa; 0 = kiosk đang có khóa (đã ghép), không ghi đè. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Kiosk k set k.apiKeyHash = :hash where k.id = :id and k.apiKeyHash is null")
    int assignKeyIfUnpaired(UUID id, String hash);

    @Modifying
    @Query("update Kiosk k set k.lastSeenAt = :at where k.id = :id")
    void touch(UUID id, Instant at);
}
