# Triển khai LaundryOS lên máy chủ (Docker Compose + Cloudflare Tunnel)

`docker-compose.deploy.yml` chạy toàn bộ hệ thống trên một máy:

| Service | Vai trò | Ra ngoài bằng |
|---|---|---|
| `customer-web` | Web khách (nginx, bản build Vite) | Cloudflare Tunnel |
| `management-web` | Web quản lý (chủ cửa hàng, nhân viên, admin) | Cloudflare Tunnel |
| `kiosk` | Web kiosk tại cửa hàng | Cloudflare Tunnel |
| `backend` | Spring Boot API, job định kỳ, MQTT | Chỉ qua `/api`, `/ws` của ba web; cổng 8080 cho bo mạch |
| `postgres` | Cơ sở dữ liệu | Không mở cổng |
| `emqx` (+ `emqx-certs`) | Broker MQTT cho bo mạch | Cổng 8883 (MQTT TLS) |
| `cloudflared` | Nối máy chủ với Cloudflare | Kết nối ra ngoài, không cần mở cổng vào |

Mỗi web là một nginx: phục vụ bản build và chuyển `/api`, `/ws` tới `backend:8080` trong mạng Docker.
Trình duyệt chỉ gọi cùng origin nên ba web không cần tên miền API. App mobile (`sslos-mobile`) thì gọi thẳng backend
qua một hostname API riêng, vd `api.laundryos.store`.

Bo mạch (máy giặt, tủ locker) **không** đi qua tunnel. Tunnel chỉ chở HTTP(S), còn bo mạch cần:
- MQTT TLS cổng **8883** tới EMQX,
- HTTP cổng **8080** tới backend để đăng ký (`POST /api/devices/register`).

Vì vậy máy chủ nên đặt trong mạng LAN của cửa hàng. Nếu dùng VPS, bo phải nối được tới IP công khai của VPS (xem mục 7).

## 1. Chuẩn bị

- Docker Engine và Docker Compose **2.17 trở lên** (`docker compose version`).
- Một tên miền đã đưa DNS về Cloudflare.
- Bốn repository đặt cạnh nhau trong cùng một thư mục:

```bash
git clone https://github.com/LOS-Corp/sslos-api.git
git clone https://github.com/LOS-Corp/sslos-customer-web.git
git clone https://github.com/LOS-Corp/sslos-management-web.git
git clone https://github.com/LOS-Corp/sslos-kiosk.git
```

Checkout đúng nhánh cần triển khai cho từng repo trước khi build. Hiện code mới nhất của ba web nằm ở các nhánh
`feat/...-dev-refator`, chưa ở `main`.

Đặt repo web ở chỗ khác thì khai báo trong `.env`: `CUSTOMER_WEB_DIR`, `MANAGEMENT_WEB_DIR`, `KIOSK_DIR`.

## 2. Tạo Cloudflare Tunnel

1. Cloudflare dashboard → **Zero Trust** → **Networks** → **Tunnels** → **Create a tunnel** → chọn **Cloudflared**, đặt tên (vd `laundryos`).
2. Ở bước cài connector, chép chuỗi token đứng sau `--token`. Không cần chạy lệnh cài đặt Cloudflare đưa ra,
   container `cloudflared` sẽ dùng token này.
3. Thêm ba **Public hostname** (bản mới gọi là *Published application routes*), loại dịch vụ **HTTP**:

| Hostname (ví dụ) | Service |
|---|---|
| `app.example.com` | `http://customer-web:80` |
| `admin.example.com` | `http://management-web:80` |
| `kiosk.example.com` | `http://kiosk:80` |
| `api.laundryos.store` | `http://backend:8080` (cho app mobile) |

Tên `customer-web`, `management-web`, `kiosk`, `backend` là tên service trong mạng Docker, `cloudflared` gọi được trực tiếp.
Các hostname phải thuộc **cùng một tunnel** với token đặt trong `deploy/tunnel.env`.

App mobile build với địa chỉ này:

```bash
flutter run --dart-define=API_BASE_URL=https://api.laundryos.store
flutter build apk --release --dart-define=API_BASE_URL=https://api.laundryos.store
```

Lỗi Cloudflare **1033** khi mở một hostname nghĩa là tunnel chưa có connector nào đang chạy
(container `cloudflared` chưa lên, hoặc token thuộc tunnel khác).
Cloudflare tự tạo bản ghi DNS và chứng chỉ HTTPS. WebSocket (`/ws`) đi qua tunnel mà không cần cấu hình thêm.

## 3. Cấu hình

```bash
cd sslos-api
cp .env.example .env
cp deploy/tunnel.env.example deploy/tunnel.env
```

`deploy/tunnel.env`: dán token vào `TUNNEL_TOKEN=`.

`.env`: thay mọi giá trị `change-me` bằng chuỗi ngẫu nhiên dài (vd `openssl rand -base64 32`), rồi điền:

| Biến | Giá trị |
|---|---|
| `PUBLIC_CUSTOMER_URL`, `PUBLIC_MANAGEMENT_URL`, `PUBLIC_KIOSK_URL` | `https://` + ba hostname ở bước 2, không có `/` ở cuối |
| `EMQX_TLS_SAN` | IP LAN hoặc tên của máy chủ mà bo mạch dùng để nối tới, vd `DNS:localhost,IP:192.168.1.10` |
| `BOOTSTRAP_ADMIN_EMAIL`, `BOOTSTRAP_ADMIN_PASSWORD` | Tài khoản quản trị đầu tiên |
| `PAYMENT_GATEWAY` và khóa payOS / SePay | Để trống `PAYMENT_GATEWAY` là **giả lập thanh toán**, không dùng khi chạy thật |
| `EMAIL_ENABLED`, `SMTP_*` | Gửi email thông báo, đặt lại mật khẩu |
| `STORAGE_TYPE`, `R2_*` | `local` lưu ảnh trong volume `backend_uploads`; `r2` lưu trên Cloudflare R2 |

Không cần sửa `CUSTOMER_WEB_URL`, `CORS_ALLOWED_ORIGINS`, `DB_URL`, `MQTT_HOST`: compose tự đặt từ các biến trên.

`PUBLIC_MANAGEMENT_URL` và `PUBLIC_CUSTOMER_URL` được ghi vào bản build kiosk (mã QR ghép kiosk và QR theo dõi đơn).
Đổi hai biến này thì phải build lại kiosk.

## 4. Khởi chạy

```bash
docker compose -f docker-compose.deploy.yml up -d --build
docker compose -f docker-compose.deploy.yml ps
docker compose -f docker-compose.deploy.yml logs -f backend cloudflared
```

Lần đầu build mất vài phút. Nếu `npm ci` báo lỗi mạng (`npm error network`), chạy lại lệnh, hoặc build từng web:
`docker compose -f docker-compose.deploy.yml build customer-web`.

Khi `cloudflared` báo `Registered tunnel connection`, mở ba địa chỉ `PUBLIC_*` để kiểm tra.

Lấy dấu SHA-256 chứng chỉ broker (bo mạch ghim dấu này ở lần nối đầu):

```bash
docker compose -f docker-compose.deploy.yml logs emqx-certs
```

## 5. Cổng thanh toán

Khai báo URL nhận thông báo ở trang quản trị của cổng thanh toán, dùng hostname của web khách:

- SePay IPN: `https://app.example.com/api/payments/sepay/ipn`
- payOS webhook: `https://app.example.com/api/payments/payos/webhook`

## 6. Ghép kiosk

Máy kiosk mở `PUBLIC_KIOSK_URL` và hiện mã ghép 6 số kèm QR. Quản trị viên (ADMIN) quét QR bằng điện thoại,
hoặc mở web quản lý → Kiosk → **Ghép kiosk**, nhập mã và chọn kiosk.
Camera quét QR chỉ chạy trên HTTPS, tunnel đã lo phần này.

## 7. Bo mạch và tường lửa

| Cổng | Dịch vụ | Mở cho |
|---|---|---|
| 8883/tcp | MQTT TLS (EMQX) | Bo mạch |
| 8080/tcp | Backend, bo đăng ký | Bo mạch (bind theo `BOARD_HTTP_BIND`) |
| 18083 | Dashboard EMQX | Chỉ `127.0.0.1`; xem bằng `ssh -L 18083:127.0.0.1:18083 <máy chủ>` |

- **Máy chủ ở cửa hàng:** giữ `BOARD_HTTP_BIND=0.0.0.0`. Không chuyển tiếp (port forward) 8080 trên router ra Internet.
- **VPS:** cổng 8080 mở ra Internet là API chạy HTTP thường, đi vòng qua Cloudflare. Nếu không có bo mạch nối thẳng,
  đặt `BOARD_HTTP_BIND=127.0.0.1`. Nếu có, chỉ cho IP của cửa hàng vào 8080 và 8883 bằng tường lửa
  (Docker ghi luật iptables riêng nên `ufw` không chặn được cổng do Docker mở, phải dùng chuỗi `DOCKER-USER`
  hoặc tường lửa của nhà cung cấp VPS).

## 8. Cập nhật phiên bản

```bash
git -C ../sslos-customer-web pull
git -C ../sslos-management-web pull
git -C ../sslos-kiosk pull
git pull
docker compose -f docker-compose.deploy.yml up -d --build
```

Backend tự chạy migration Flyway khi khởi động. Dữ liệu nằm trong volume nên không mất khi build lại.

## 9. Sao lưu và khôi phục

Dịch vụ `postgres-backup` tự sao lưu mỗi ngày, không cần thao tác:

- Ghi vào thư mục `backups/` cạnh `docker-compose.deploy.yml` (đổi bằng `BACKUP_DIR` trong `.env`):
  `sslos-YYYYMMDD-HHMM.dump` (toàn bộ cơ sở dữ liệu) và `uploads-YYYYMMDD-HHMM.tgz` (ảnh tải lên).
- Giữ 14 bản mới nhất mỗi loại (`BACKUP_KEEP`), mỗi 24 giờ một bản (`BACKUP_EVERY_HOURS`).
- Máy chủ tắt qua đêm: bật lên là có bản mới trong 10 phút.
- `docker compose -f docker-compose.deploy.yml ps` hiện `unhealthy` khi 26 giờ không có bản nào;
  xem lý do bằng `docker compose -f docker-compose.deploy.yml logs postgres-backup`.

**Đồng bộ thư mục `backups/` ra ngoài máy chủ** (ổ mạng, Google Drive...). Hỏng máy chủ thì bản sao lưu nằm cùng máy cũng mất.

```bash
# Khôi phục thử bản mới nhất vào cơ sở dữ liệu tạm rồi so số bảng, số dòng (không chạm dữ liệu đang chạy)
docker compose -f docker-compose.deploy.yml exec postgres-backup sh /usr/local/bin/restore-check.sh

# Khôi phục thật: dừng backend, nạp lại từ một bản, bật lại. Dữ liệu sau thời điểm sao lưu sẽ mất.
docker compose -f docker-compose.deploy.yml stop backend
docker compose -f docker-compose.deploy.yml exec -e CONFIRM=yes postgres-backup sh /usr/local/bin/restore.sh sslos-20261222-0240.dump
docker compose -f docker-compose.deploy.yml start backend

# Ảnh tải lên: giải nén một bản uploads-*.tgz vào volume
docker run --rm -v sslos_backend_uploads:/data -v "$PWD/backups":/backup alpine tar xzf /backup/uploads-20261222-0240.tgz -C /data

# Chứng chỉ broker (sao lưu tay một lần, không đổi theo thời gian)
docker run --rm -v sslos_emqx_certs:/data -v "$PWD":/backup alpine tar czf /backup/emqx-certs.tgz -C /data .
```

Trên Windows chạy các lệnh `exec` trong PowerShell (Git Bash đổi đường dẫn `/usr/local/bin/...` thành đường dẫn Windows).

Giữ bản sao `emqx_certs`: mất chứng chỉ này thì mọi bo mạch phải cài lại Wi-Fi.
**Không** chạy `docker compose ... down -v`, lệnh này xóa toàn bộ volume.

## Lưu ý

- `docker-compose.yml` (môi trường dev) và `docker-compose.deploy.yml` cùng tên project `sslos` nên dùng chung volume.
  Máy chủ đang chạy bản dev có thể chuyển sang bản deploy mà giữ dữ liệu. Ngược lại, **không** chạy bản deploy trên máy dev
  nếu không muốn nó thay các container dev; khi cần thử thì thêm `-p sslos-deploytest`.
- `.env` và `deploy/tunnel.env` chứa secret, đã có trong `.gitignore`.
