package com.laundry.order;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PromotionRepository extends JpaRepository<Promotion, UUID> {

    /** Khóa mã khi áp cho đơn: các đơn cùng dùng một mã xếp hàng, đếm lượt không bị vượt. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Promotion p where p.code = :code")
    Optional<Promotion> lockByCode(String code);

    boolean existsByCode(String code);

    List<Promotion> findAllByOrderByCreatedAtDesc();
}
