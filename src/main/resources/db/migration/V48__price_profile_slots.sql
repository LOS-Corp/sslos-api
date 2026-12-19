-- P4: khung giờ trên profile giá. Giá một lượt = giá profile × percent / 100 tại giờ bắt đầu dự kiến của lượt (giờ cửa
-- hàng), làm tròn 1.000 đ. day_of_week theo ISO (1 = thứ Hai … 7 = Chủ nhật), NULL = mọi ngày; khung trong ngày
-- [starts_at, ends_at). Khung cùng profile không chồng nhau (kiểm ở PriceProfileService). Lượt đã đặt giữ giá đã chốt.
CREATE TABLE price_profile_slots (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    profile_id    UUID        NOT NULL REFERENCES price_profiles (id) ON DELETE CASCADE,
    day_of_week   SMALLINT    CHECK (day_of_week BETWEEN 1 AND 7),
    starts_at     TIME        NOT NULL,
    ends_at       TIME        NOT NULL,
    percent       SMALLINT    NOT NULL CHECK (percent BETWEEN 50 AND 200),
    label         VARCHAR(40),
    display_order INTEGER     NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (ends_at > starts_at)
);
CREATE INDEX ix_price_profile_slots_profile ON price_profile_slots (profile_id);
