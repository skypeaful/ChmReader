# Ghi chú bản sửa ChmReader – MHT, JavaScript và loading

## Những thay đổi chính

- Nhận diện `.mht` và `.mhtml` là tài liệu điều hướng được; Rust chọn MHT làm trang mặc định khi CHM không có HTML truyền thống.
- `MhtmlConverter` xử lý MIME multipart và single-part, chọn phần `text/html`/`application/xhtml+xml`, giải mã Base64 và Quoted-Printable, ánh xạ `Content-ID`/`Content-Location` cho ảnh, CSS và JavaScript.
- Giữ đường dẫn URI đã percent-encode khi WebView yêu cầu tài nguyên; tránh giải mã/encode lặp khiến tên file chứa dấu cách hoặc ký tự tiếng Việt bị sai.
- `MainActivity` xử lý `alert()`, `confirm()`, `prompt()` và ghi JavaScript console ra logcat (`ChmReader-JS`).
- Quản lý token cho các lần mở CHM, ngăn kết quả của lần mở cũ ghi đè lần mở mới; đóng handle/PFD khi mở thất bại hoặc Activity bị hủy.
- Thanh tiến trình có callback theo token, được ẩn khi trang commit, kết thúc, lỗi hoặc hết thời gian dự phòng.
- Tìm kiếm toàn văn Rust quét cả `.mht/.mhtml`; thêm giải mã MIME cơ bản cho phần HTML gốc.
- Tắt quyền truy cập file/content trực tiếp từ WebView; sách được phục vụ qua virtual HTTPS host `chm.local`.

## Kiểm thử đã thực hiện

- Chạy smoke test Kotlin độc lập cho bộ chuyển đổi MHT: multipart có HTML, JavaScript, CSS, ảnh CID và quoted-printable; single-part HTML MHT. Cả hai lượt đều qua.
- Bổ sung JUnit test cho single-part MHT.
- Bổ sung Rust unit tests cho trích xuất HTML quoted-printable và giải mã Base64.

## Giới hạn xác minh

Môi trường hiện tại không có Android SDK/Gradle và Rust toolchain, vì vậy chưa thể biên dịch APK hoặc `libchm_core.so` tại đây. Cần chạy GitHub Actions trên repository để xác nhận build native arm64-v8a và APK. Cũng cần cài APK trên Android để kiểm tra trực tiếp toàn bộ 25 trang MHT trong sách mẫu và hành vi JavaScript riêng của từng trang.
