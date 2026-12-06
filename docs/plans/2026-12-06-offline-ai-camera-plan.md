# Kế hoạch triển khai: Xpan-Mode Offline AI Camera

1. **Bước 1:** Ghi tài liệu thiết kế và bản kế hoạch vào `docs/plans/`.
2. **Bước 2:** Cập nhật `app/build.gradle.kts`, `app/src/main/AndroidManifest.xml`, `.gitignore` và `.github/workflows/android.yml` (chạy `testDebugUnitTest assembleDebug`).
3. **Bước 3:** Tách `model/CameraModels.kt` (`AiEnhanceLevel`, `EnhanceParams`, `ColorFilter`, `CapturePipelineMode`) và mở rộng `LensInfo.kt` đọc `CameraExtensionCharacteristics`.
4. **Bước 4:** Xây dựng module `ai/`: `ImageEnhancer`, `MultiFrameMerger`, `HybridGpuEnhancer` (OpenGL ES 3.0 tiled shaders), `CpuFallbackEnhancer`.
5. **Bước 5:** Xây dựng module `processing/`: `ImageCropAndExif`, `CaptureJobStore` (thuần Kotlin không phụ thuộc `org.json`), `ProcessingQueueState`, `BackgroundCaptureService`.
6. **Bước 6:** Xây dựng `camera/CameraController.kt` hỗ trợ ColorOS Camera2 Extensions, fallback HQ ISP, và 3-frame burst.
7. **Bước 7:** Cập nhật `MainActivity.kt` tích hợp chọn mức AI (`Tắt / Nhẹ / Mạnh`), hiệu ứng màn trập, lưu nhanh MediaStore không giữ song song ảnh gốc, huy hiệu hàng đợi `✦ N` và mở nhanh ảnh vừa chụp.
8. **Bước 8:** Viết unit tests (`AiEnhanceParamsTest`, `ImageCropTest`, `MultiFrameMergerTest`, `CaptureJobStoreTest`).
9. **Bước 9:** Push lên `swatker/Xpan-Mode`, theo dõi GitHub Actions `testDebugUnitTest assembleDebug`, và tải artifact APK về `dist/app-debug.apk`.
