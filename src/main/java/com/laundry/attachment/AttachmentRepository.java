package com.laundry.attachment;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface AttachmentRepository extends JpaRepository<Attachment, UUID> {

    List<Attachment> findByOwnerTypeAndOwnerIdOrderByCreatedAt(String ownerType, UUID ownerId);

    List<Attachment> findByOwnerTypeAndOwnerIdInOrderByCreatedAt(String ownerType, Collection<UUID> ownerIds);
}
