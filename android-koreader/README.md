# Fit3 KOReader Bridge (Android)

App Android trung gian độc lập (không cần Chaquopy/Python) lắng nghe lệnh BLE từ app **KOReader** trên Samsung Galaxy Fit3 ([`src/watch/apps/koreader.c`](../src/watch/apps/koreader.c)) và gọi HTTP tới KOReader.

## Tính năng
- Cài đặt và lưu **IP / Host**, **Cổng (Port)** (mặc định `192.168.0.114:8080`), và tùy chọn đường dẫn API (`GotoViewRel/1` và `GotoViewRel/-1`).
- Nút **Tiếp (+1) →** và **← Lùi (-1)** để test thẳng HTTP KOReader trước khi kết nối Fit3.
- Chạy **Foreground Service** (read-only BLE notify trên service `0x1A1A`, characteristic `797ae4e9-2e58-4fe8-b48d-b5c79599fb9b`), hoạt động song song với Galaxy Wearable.
- Tự động kết nối lại khi rớt BLE, giữ chạy khi tắt màn hình điện thoại.
- Nhật ký thời gian thực các lệnh nhận từ Fit3 và mã phản hồi HTTP.

## Giao thức BLE
- Service `7` (`0x07`), reserved `seq_id = 0xFFFFFFFC` (LE: `FC FF FF FF`)
- `KR:NEXT` → `GET http://<ip>:<port>/koreader/event/GotoViewRel/1`
- `KR:PREV` → `GET http://<ip>:<port>/koreader/event/GotoViewRel/-1`

## Build & chạy
Mở thư mục `android-koreader/` bằng **Android Studio** (JDK 17, Android SDK 35), hoặc dùng Gradle:

```sh
cd android-koreader
./gradlew testDebugUnitTest assembleDebug
```

File APK debug nằm ở `android-koreader/app/build/outputs/apk/debug/app-debug.apk`.
(Trên Android 9+, app đã bật `android:usesCleartextTraffic="true"` để gọi `http://` trong mạng LAN.)

## Cách dùng
1. Ghép nối Galaxy Fit3 với điện thoại qua Galaxy Wearable như bình thường.
2. Mở **Fit3 KOReader**, nhập IP và cổng của máy chạy KOReader (bấm **Lưu cài đặt**).
3. Bấm **Tiếp (+1)** / **Lùi (-1)** để chắc chắn KOReader phản hồi `HTTP 200`.
4. Bấm **Chọn Fit3** → chọn đồng hồ → bấm **Bắt đầu**.
5. Mở app **KOReader** trên Fit3 và chạm để lật trang (giữ 2s hoặc nút `Prev` để lùi trang).
