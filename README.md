# Rust CHM Reader (Android arm64-v8a)

Ứng dụng đọc file `.chm` siêu nhẹ, tốc độ cao trên Android với lõi giải mã **Rust thuần (`libchm`)** không giải nén toàn bộ ra đĩa (đọc on-demand, mở tức thì file dung lượng lớn).

## Tính năng nổi bật
- **Lõi Rust (`libchm_core.so`)**: Mở trực tiếp file `.chm` lớn (hàng trăm MB) qua ITSF/LZX on-demand, tự động nhận diện bảng mã & chuyển đổi sang UTF-8 chuẩn.
- **MHTML trong CHM (`.mht/.mhtml`)**: Tách MIME multipart hoặc single-part, giải mã quoted-printable/base64, hiển thị HTML gốc và ánh xạ tài nguyên `Content-ID`/`Content-Location` (ảnh, CSS, JavaScript) cho WebView.
- **JavaScript trong MHT**: Hỗ trợ script inline, script đính kèm theo MIME và tệp `.js/.mjs` riêng trong CHM; bật xử lý `alert`, `confirm`, `prompt` và ghi log console.
- **Tìm kiếm MHT**: Lõi Rust trích xuất phần HTML gốc của `.mht/.mhtml` để đưa vào tìm kiếm toàn văn, thay vì chỉ quét `.htm/.html`.
- **Sửa trạng thái tải vô hạn**: Theo dõi mỗi lần mở/tải trang, hủy callback cũ, ẩn tiến trình khi trang đã hiển thị hoặc gặp lỗi; có timeout dự phòng cho tài nguyên/script lỗi.
- **Full Screen & Low Light Mode**: Ẩn thanh hệ thống, chế độ đọc ban đêm, giữ sáng màn hình, tùy chọn Fixed Table Layout Style, Desktop View, Disable JavaScript.
- **Reflow Text + Pinch-to-Zoom 2 ngón**: Vuốt 2 ngón kéo ra để Zoom In, kéo lại để Zoom Out, tự động ngắt dòng (text reflow) gọn trong màn hình; có thêm nút Zoom In/Out trong menu và nút nổi tùy chọn.
- **Bookmarks Marquee UTF-8**: Hiển thị đầy đủ tiêu đề tiếng Việt/UTF-8 theo dạng chạy vòng liên tục từ phải sang trái đến hết chữ rồi quay lại từ mép phải (`MarqueeTextView`), lưu kèm vị trí cuộn (`scrollY`).
- **Tìm kiếm nhanh toàn văn trong CHM**: Quét trực tiếp bằng lõi Rust, hỗ trợ tùy chọn `Whole Word` và `Search in Page`.
- **File Browser tích hợp & File Association**: Duyệt thư mục lọc `.chm`, lưu danh sách file mở gần đây, và đăng ký mở mặc định file `.chm` từ mọi trình quản lý file Android.

## Cách build APK bằng GitHub Actions (arm64-v8a)
1. Giải nén toàn bộ thư mục này và push lên một GitHub Repository mới (nhánh `main` hoặc `master`).
2. Vào tab **Actions** trên GitHub -> chọn workflow **Build Rust CHM Reader APK (arm64-v8a)** (tự động chạy khi push hoặc bấm **Run workflow**).
3. Chờ hoàn tất (~2-4 phút), tải artifact **`RustCHMReader-arm64-v8a-APK`** về điện thoại Android và cài đặt trực tiếp (APK đã được tự động ký sẵn).
