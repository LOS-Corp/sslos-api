package com.laundry.order;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface PromotionRedemptionRepository extends JpaRepository<PromotionRedemption, UUID> {

    long countByPromotionId(UUID promotionId);

    Optional<PromotionRedemption> findByOrderId(UUID orderId);
}
