-- UAT CUW-30: mức tối thiểu giặt hộ áp cho phần giặt; thiếu thì báo giá có dòng bù MINIMUM_TOPUP (không gắn mục giá).
ALTER TABLE laundry_job_items DROP CONSTRAINT laundry_job_items_line_type_check;
ALTER TABLE laundry_job_items ADD CONSTRAINT laundry_job_items_line_type_check
    CHECK (line_type IN ('WEIGHT', 'SPECIAL_ITEM', 'IRONING', 'EXPRESS_SURCHARGE', 'REJECTED_ITEM', 'MINIMUM_TOPUP'));
