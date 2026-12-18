-- UAT V2 (KIO-20): lần đầu công tắc cửa của ngăn báo "đóng". Chỉ khi đã có mốc này kiosk mới đối chiếu xác nhận bỏ / lấy đồ
-- với trạng thái cửa; ngăn chưa từng báo (công tắc hỏng, tủ chưa gửi snapshot) thì vẫn tin lời khách.
alter table locker_compartments add column door_seen_closed_at timestamptz null;
