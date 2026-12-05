-- Bảng giá giặt hộ theo nhóm đồ (quyết định 04/12/2026):
--   * Nhiều nhóm tính theo kg, mỗi nhóm một giá (quần áo thường, khăn, chăn mỏng, ga gối...). Nhân viên phân loại, cân
--     từng nhóm khi báo giá; mỗi nhóm làm tròn lên theo bước cân của cửa hàng.
--   * Thêm đơn vị "theo bộ" (PER_SET); SPECIAL_ITEM là "theo chiếc". Nhóm "kg hoặc chiếc" là hai dòng giá riêng.
--   * Một nhóm theo kg là giá cơ bản (base): khoản trả trước lúc đặt = mức tối thiểu (kg) x giá cơ bản. Giá cuối không
--     thấp hơn khoản đã trả.
--   * Giặt nhanh: phụ phí là số tiền cố định mỗi đơn (thay cho % trên tiền giặt).

-- ---- Bảng giá -------------------------------------------------------------------------------------
alter table laundry_price_items drop constraint if exists laundry_price_items_category_check;
alter table laundry_price_items
    add constraint laundry_price_items_category_check
        check (category in ('PER_KG', 'SPECIAL_ITEM', 'PER_SET', 'IRONING'));

-- Trước đây chỉ một mục theo kg được dùng; giờ nhiều nhóm theo kg cùng dùng.
drop index if exists ux_laundry_price_per_kg;

alter table laundry_price_items add column base boolean not null default false;
alter table laundry_price_items
    add constraint laundry_price_items_base_per_kg check (not base or category = 'PER_KG');
create unique index ux_laundry_price_base on laundry_price_items (base) where base;

-- Mục theo kg đang dùng (trước đây duy nhất) thành giá cơ bản.
update laundry_price_items set base = true
where id = (select id from laundry_price_items where category = 'PER_KG' and active
            order by display_order, name limit 1);

-- Nhóm mẫu theo bảng giá mới, tạm ngừng: chủ cửa hàng sửa giá rồi bật. Mã đã có thì giữ nguyên.
insert into laundry_price_items (code, name, category, unit_price, active, display_order) values
    ('QUAN-AO',        'Quần áo thường',         'PER_KG',       18000, false, 10),
    ('KHAN',           'Khăn',                   'PER_KG',       20000, false, 20),
    ('CHAN-MONG-KG',   'Chăn mỏng (theo kg)',    'PER_KG',       25000, false, 30),
    ('CHAN-MONG',      'Chăn mỏng (theo chiếc)', 'SPECIAL_ITEM', 40000, false, 31),
    ('CHAN-BONG',      'Chăn bông, chăn lông vũ', 'SPECIAL_ITEM', 80000, false, 40),
    ('GA-GOI-KG',      'Ga giường, vỏ gối (theo kg)', 'PER_KG',  25000, false, 50),
    ('GA-GOI-BO',      'Ga giường, vỏ gối (theo bộ)', 'PER_SET', 35000, false, 51),
    ('GAU-BONG',       'Gấu bông',               'SPECIAL_ITEM', 50000, false, 60)
on conflict (code) do nothing;

-- Chưa có giá cơ bản nào (cửa hàng chưa đặt giá theo kg): "Quần áo thường" là giá cơ bản (đang ngừng, bật lên là dùng).
update laundry_price_items set base = true
where code = 'QUAN-AO' and not exists (select 1 from laundry_price_items where base);

-- ---- Giặt nhanh: số tiền cố định mỗi đơn -----------------------------------------------------------
alter table store_settings
    add column laundry_express_fee_vnd bigint not null default 20000 check (laundry_express_fee_vnd >= 0);
alter table store_settings drop column laundry_express_surcharge_percent;

-- Đơn đặt từ nay chụp phụ phí cố định; đơn cũ giữ % đã chụp (express_surcharge_percent) để báo giá lại vẫn đúng.
alter table laundry_jobs
    add column express_fee_amount bigint not null default 0 check (express_fee_amount >= 0);
