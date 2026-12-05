-- Ảnh và tình trạng đồ giặt hộ (§13, phần không dùng AI của mục 7).
--  * attachments.note: chú thích từng ảnh (vd. "Vết ố sẵn ở cổ áo sơ mi trắng").
--  * purpose RETURN_PHOTO: ảnh đồ sạch lúc cất vào ngăn trả đồ (cùng INTAKE_PHOTO lúc nhận, DAMAGE_PHOTO hư hỏng có sẵn).
--  * attachments.storage_backend: tệp nằm ở đĩa máy chủ (LOCAL) hay Cloudflare R2 (R2); tệp cũ là LOCAL.
--  * laundry_jobs.condition_note: tình trạng đồ lúc nhận, khách xem được (khác staff_note là ghi chú nội bộ).

ALTER TABLE attachments ADD COLUMN note VARCHAR(300);
ALTER TABLE attachments ADD COLUMN storage_backend VARCHAR(10) NOT NULL DEFAULT 'LOCAL'
    CHECK (storage_backend IN ('LOCAL', 'R2'));

ALTER TABLE attachments DROP CONSTRAINT IF EXISTS attachments_purpose_check;
ALTER TABLE attachments ADD CONSTRAINT attachments_purpose_check
    CHECK (purpose IN ('INTAKE_PHOTO', 'DAMAGE_PHOTO', 'ITEM_PHOTO', 'RETURN_PHOTO', 'TRANSFER_PROOF', 'EVIDENCE'));

ALTER TABLE laundry_jobs ADD COLUMN condition_note VARCHAR(1000);

ALTER TABLE notifications DROP CONSTRAINT IF EXISTS notifications_type_check;
ALTER TABLE notifications ADD CONSTRAINT notifications_type_check
    CHECK (type IN ('ORDER_CONFIRMED', 'PAYMENT_RECEIVED', 'REMIND_BEFORE_START', 'REMIND_AT_START',
                    'GRACE_ENDING', 'MACHINE_REASSIGNED', 'CYCLE_ENDING', 'CYCLE_DONE',
                    'UNLOAD_OVERDUE', 'ORDER_CANCELLED', 'REFUND_ISSUED', 'LAUNDRY_QUOTED',
                    'LAUNDRY_READY', 'FOUND_ITEM_NOTICE', 'WITHDRAWAL_UPDATED',
                    'LAUNDRY_DROPPED_OFF', 'ISSUE_UPDATED', 'LAUNDRY_CONDITION_NOTED'));
