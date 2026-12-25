# 8 Ball Pool Automation (Android)

Ứng dụng Android (Kotlin) tự động hóa thao tác game **8 Ball Pool** (`com.miniclip.eightballpool`) và đồng bộ hóa giữa **2 thiết bị trong cùng mạng LAN** bằng **OpenCV**, **Accessibility Service** và **MediaProjection**.

## Giao diện ứng dụng

<p align="center">
  <img src="docs/images/ui-screenshot.jpg" alt="Giao diện Quyền hệ thống và Ghép đôi LAN" width="280" />
  &nbsp;&nbsp;
  <img src="docs/images/ui-screenshot-2.jpg" alt="Giao diện Cài đặt trước khi chạy và Nhật ký hoạt động" width="280" />
</p>

## Tính năng chính

- **Nhận diện hình ảnh bằng OpenCV** (`VisionProcessor`): Sử dụng `org.opencv:opencv:4.10.0` với thuật toán `TM_CCOEFF_NORMED` (ngưỡng mặc định `0.7`) và hỗ trợ giới hạn vùng tìm kiếm (`ROI`) để tăng tốc độ quét. Kết hợp `ScreenCaptureService` (`MediaProjection`) tự thích ứng khi xoay màn hình dọc/ngang.
- **Tự động hóa thao tác hệ thống** (`BotAccessibilityService`):
  - Chạm (`tap`) và vuốt 3 chặng (`swipe`: giữ điểm đầu → kéo → giữ điểm cuối) để hạn chế quán tính.
  - Mở Deeplink trực tiếp vào game, hỗ trợ đọc/ghi Clipboard trên Android 10+ thông qua focus tạm thời từ `FloatingMenuService`.
  - Mở trang thông tin ứng dụng để tự động thao tác xóa dữ liệu game khi reset vòng chạy.
- **Ghép đôi & đồng bộ 2 thiết bị qua LAN** (`LanSyncManager`):
  - Phân vai trò **Máy 1 (`DEV1` - Gửi yêu cầu)** và **Máy 2 (`DEV2` - Nhận yêu cầu)**.
  - Tự động quét máy Host trong mạng LAN bằng **UDP Broadcast** (port `8990`).
  - Kết nối trực tiếp qua **TCP Socket** (port `8989`) có cơ chế **Heartbeat** (`PING`/`PONG`), đồng bộ trạng thái từng bước, trao đổi ID người chơi và tự động gửi lệnh `RESET_SYNC` khi một máy gặp lỗi hoặc timeout.
- **Menu nổi trong suốt** (`FloatingMenuService`): Hiển thị tiến độ vòng chạy ngay trên màn hình game, hỗ trợ kéo thả vị trí và các nút **DỪNG / TIẾP TỤC / ĐÓNG (×)**.
- **Điều khiển & báo cáo từ xa qua Telegram Bot** (`TelegramRemoteManager`, `RemoteListenerService`): Hỗ trợ nhiều cặp máy dùng chung 1 bot bằng mã `Host ID` (4 ký tự cuối của `ANDROID_ID` hoặc tên thiết bị). Tự động gửi thông báo khi mất kết nối LAN hoặc khi bot hoàn tất/dừng (kèm thống kê số vòng thành công và thời gian chạy). Các lệnh hỗ trợ:
  - `/devices` — xem danh sách các máy Host đang online
  - `/status [host_id]` — xem thông tin IP, vai trò, trạng thái LAN và tiến độ chạy
  - `/run <host_id> <deeplink> [số_vòng]` — khởi chạy cả cặp máy (mặc định `23` vòng)
  - `/stop [host_id]` — dừng cả cặp máy
- **Lưu trữ cấu hình & nhật ký** (`MainActivity`, `LogStore`): Tự động lưu IP máy Host, Deeplink, số vòng lặp và vai trò vào `SharedPreferences`; lưu nhật ký lần chạy gần nhất (`last_run_log.txt`) để theo dõi lại ngay trên giao diện chính.

## Công nghệ & Yêu cầu

- **Android**: tối thiểu Android 8.0 (`minSdk 26`, `compileSdk 34`, `targetSdk 34`)
- **Ngôn ngữ & Build**: Kotlin `1.9.24`, Android Gradle Plugin `8.5.2`, JDK `17`
- **Thư viện chính**:
  - `org.opencv:opencv:4.10.0`
  - `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1`
  - AndroidX Core/AppCompat/ConstraintLayout, Material Components & ViewBinding

## Cấu trúc dự án

```text
.
├── .env.example                          # File mẫu cấu hình biến môi trường Telegram
├── app/
│   ├── build.gradle.kts                  # Đọc .env vào BuildConfig và cấu hình dependencies
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/caches/                # Ảnh mẫu (.png) phục vụ OpenCV template matching
│       ├── java/com/eightbp/automation/
│       │   ├── core/                     # BotController, BotEngine, VisionProcessor
│       │   ├── network/                  # LanSyncManager, TelegramRemoteManager
│       │   ├── service/                  # Accessibility, ScreenCapture, FloatingMenu, RemoteListener
│       │   └── ui/                       # MainActivity
│       └── res/                          # Layout, theme, strings, accessibility config
├── docs/images/                          # Ảnh minh họa giao diện ứng dụng
├── build.gradle.kts
├── settings.gradle.kts
├── gradle/wrapper/
├── gradlew
└── gradlew.bat
```

## Hướng dẫn cài đặt & Build

1. **Clone repository**
   ```bash
   git clone <repo-url>
   cd android_app_auto_8bp
   ```

2. **(Tùy chọn) Cấu hình Telegram Bot**
   - Sao chép `.env.example` thành `.env`:
     ```bash
     cp .env.example .env
     ```
     (Trên Windows PowerShell: `Copy-Item .env.example .env`)
   - Điền `TELEGRAM_BOT_TOKEN` (lấy từ `@BotFather`) và `TELEGRAM_CHAT_ID` của bạn vào file `.env`.
   - Khi build, `app/build.gradle.kts` sẽ tự đọc `.env` và nạp vào `BuildConfig`. File `.env` đã được đưa vào `.gitignore` để tránh lộ khóa bảo mật.
   - Nếu không cần điều khiển từ xa qua Telegram, bạn có thể bỏ qua bước này.

3. **Build ứng dụng**
   - Mở dự án bằng **Android Studio** và build/cài trực tiếp lên thiết bị, **hoặc** chạy lệnh:
     - **Windows (PowerShell/CMD)**:
       ```powershell
       .\gradlew.bat assembleDebug
       ```
     - **Linux / macOS**:
       ```bash
       ./gradlew assembleDebug
       ```
   - File APK sau khi build nằm tại `app/build/outputs/apk/debug/app-debug.apk`.

## Hướng dẫn sử dụng nhanh

1. Cài đặt APK và mở ứng dụng trên **2 thiết bị Android** kết nối cùng mạng Wi-Fi/LAN.
2. Trong mục **1. Quyền hệ thống**, cấp đủ 3 quyền trên cả 2 máy:
   - **Hỗ trợ** (Accessibility Service)
   - **Menu nổi** (Overlay / Hiển thị trên ứng dụng khác)
   - **Chụp MH** (MediaProjection)
3. Trong mục **2. Ghép đôi LAN & Vai trò**:
   - Chọn **Máy 1 (`DEV1`)** trên một máy và **Máy 2 (`DEV2`)** trên máy còn lại (không chọn trùng vai trò).
   - Một máy bấm **Tạo phòng (Host)**; máy kia bấm **Quét LAN** hoặc nhập địa chỉ IP của máy Host rồi bấm **Kết nối**.
4. Trong mục **3. Cài đặt trước khi chạy**:
   - Nhập **Đường dẫn Deeplink** và **Số lượng vòng lặp** (mặc định `25`).
   - (Tùy chọn) Bật công tắc **Nhận lệnh Deeplink từ xa qua Telegram (23 vòng)** nếu đã cấu hình `.env`.
   - Bấm **BẮT ĐẦU CHẠY** — ứng dụng sẽ tự thu nhỏ và hiển thị menu nổi trong suốt trên màn hình.

## Lưu ý quan trọng

- Các tọa độ chạm/vuốt, vùng quét (`ROI`) trong `BotEngine.kt` và ảnh mẫu trong `app/src/main/assets/caches/` được tinh chỉnh cho độ phân giải màn hình thiết bị thử nghiệm. Nếu chạy trên thiết bị có tỷ lệ hoặc độ phân giải màn hình khác, bạn cần cập nhật lại tọa độ và ảnh mẫu tương ứng.
- Quy trình tự động xóa dữ liệu trong màn hình *Thông tin ứng dụng* tìm nút theo từ khóa tiếng Việt/tiếng Anh phổ biến (`Lưu trữ`, `Bộ nhớ`, `Storage`, `Xóa dữ liệu`, `Clear data`, ...); giao diện có thể khác nhau tùy hãng/phiên bản Android.
- **Tuyên bố miễn trừ trách nhiệm**: Dự án được chia sẻ nhằm mục đích học tập và nghiên cứu về tự động hóa, xử lý ảnh với OpenCV và giao tiếp mạng LAN trên Android. Người dùng tự chịu trách nhiệm khi sử dụng ứng dụng và cần tuân thủ điều khoản dịch vụ của các ứng dụng liên quan.
