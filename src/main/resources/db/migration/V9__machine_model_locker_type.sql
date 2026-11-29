-- LaundryOS · V9: danh mục model cho phép loại tủ đồ (LOCKER), để gắn hãng / model / giá mua / bảo hành cho tủ locker.
ALTER TABLE machine_models DROP CONSTRAINT IF EXISTS machine_models_machine_type_check;
ALTER TABLE machine_models ADD CONSTRAINT machine_models_machine_type_check
    CHECK (machine_type IN ('WASHER', 'DRYER', 'LOCKER'));
