package com.laundry.audit;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface AuditLogRepository extends JpaRepository<AuditLog, Long> {

    Page<AuditLog> findByEntityTypeAndEntityId(String entityType, String entityId, Pageable pageable);

    List<AuditLog> findByEntityTypeAndActionAndEntityIdInOrderById(String entityType, String action, Collection<String> entityIds);

    List<AuditLog> findByEntityTypeAndActionInAndEntityIdInOrderById(String entityType, Collection<String> actions, Collection<String> entityIds);

    Page<AuditLog> findByEntityType(String entityType, Pageable pageable);
}
