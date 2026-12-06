# Thiết kế tính năng AI Offline & Xử lý ngầm cho Xpan-Mode

**Ngày:** 2026-12-06  
**Thiết bị mục tiêu:** OPPO Find X9s (ColorOS, Android API 35)  
**Kiến trúc chọn:** Phương án 3 (Pipeline Computational Photography lai 3 tầng + Interface mở `ImageEnhancer`) kèm xử lý ngầm Zero-Shutter-Wait.

## 1. Mục tiêu
- Cải thiện chất lượng ảnh chụp từ Xpan-Mode để ảnh **mịn sạch, ít hạt nhiễu, sắc nét và nổi khối** gần với trải nghiệm camera gốc trên ColorOS.
- Hoạt động **100% Offline** trên thiết bị, không phụ thuộc mạng hay API trả phí.
- Cho phép người dùng chọn nhanh 3 mức AI ngay trên màn hình chụp: **`Tắt` / `Nhẹ` / `Mạnh`** (mặc định `Nhẹ`).
- **Xử lý ngầm (Zero-Shutter-Wait):** Chụp xong lưu ngay vào thư viện `DCIM/Xpan-Mode` để người dùng chụp liên tiếp các tấm tiếp theo không cần chờ; xử lý AI hoàn thiện ở tiến trình nền rồi ghi đè trực tiếp vào đúng tấm ảnh đó (giữ nguyên EXIF, **không** giữ song song file `_ORIGINAL.jpg`).

## 2. Kiến trúc 3 tầng & Cổng mở rộng AI
1. **Tầng 1 – Camera2 Extensions (ColorOS AI ISP) & HQ ISP:**
   - Tự động kiểm tra `CameraExtensionCharacteristics` (API 31+) theo thứ tự ưu tiên `AUTOMATIC` -> `HDR` -> `NIGHT` khi bật AI (`Nhẹ` hoặc `Mạnh`).
   - Tự động fallback về `CameraCaptureSession` tiêu chuẩn với các cờ ISP chất lượng cao (`NOISE_REDUCTION_MODE_HIGH_QUALITY`, `EDGE_MODE_HIGH_QUALITY`, `COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY`, `HOT_PIXEL_MODE_HIGH_QUALITY`, `LENS_OPTICAL_STABILIZATION_MODE_ON`) nếu ống kính/ROM không hỗ trợ Extension.
2. **Tầng 2 – Gộp đa khung chống bóng ma (`MultiFrameMerger`):**
   - Kích hoạt ở mức **`Mạnh`** khi sử dụng Camera2 tiêu chuẩn: chụp nhanh 3 khung JPEG (`captureBurst`), chọn khung nét nhất làm tham chiếu, so khớp sai lệch độ sáng theo ngưỡng `ghostThreshold` để chỉ gộp các vùng tĩnh và loại trừ bóng ma vật thể chuyển động.
3. **Tầng 3 – Xử lý GPU OpenGL ES 3.0 (`HybridGpuEnhancer`):**
   - Triển khai qua interface chuẩn `ImageEnhancer` (dễ dàng gắn thêm model TFLite/ONNX về sau).
   - Xử lý theo tile (tối đa 2048px kèm padding 16px) để an toàn với ảnh 12MP–50MP.
   - Pass 1: Khử nhiễu YCbCr (Chroma Bilateral + Luma Edge-Preserving Bilateral).
   - Pass 2: Tăng nét thích ứng theo mặt nạ biên (`detailMask`), micro-contrast có kẹp chống halo, cân chỉnh nhẹ vùng tối/sáng và áp `ColorFilter`.
   - Có `CpuFallbackEnhancer` dự phòng nếu thiết bị không khởi tạo được EGL/GLES 3.0.

## 3. Luồng Xử lý ngầm (Zero-Shutter-Wait)
1. Người dùng bấm chụp -> `CameraController` thu 1 hoặc 3 frame -> mở khóa nút chụp ngay.
2. `MainActivity` lưu nhanh ảnh xem trước (đã crop nhẹ nếu bật 2.39:1) vào `DCIM/Xpan-Mode` qua `MediaStore` và ghi các frame thô vào `cacheDir/xpan_queue/`.
3. Đẩy `CaptureJob` vào `CaptureJobStore` và khởi chạy `BackgroundCaptureService` (Foreground Service `dataSync`).
4. Service xử lý tuần tự từng job -> giữ EXIF gốc -> ghi đè kết quả AI hoàn thiện vào đúng `Uri` trong `MediaStore` (fallback tạo entry mới nếu người dùng đã xóa ảnh) -> dọn file tạm -> tự dừng khi hết hàng đợi.
