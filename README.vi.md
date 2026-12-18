# Mini-Y2mate Pro (Y2A)

[English](README.md) · **Tiếng Việt**

Tải video và âm thanh từ YouTube, Facebook, TikTok ngay trên điện thoại Android. yt-dlp và FFmpeg chạy trực tiếp trên máy, không cần server, không cần Termux.

---

## Dành cho người dùng

### Cài đặt
1. Tải APK mới nhất ở trang [Releases](../../releases).
2. Mở file và cho phép "Cài đặt từ nguồn này" khi Android hỏi.
3. Các lần sau có thể cập nhật ngay trong app (xem [Cập nhật](#cập-nhật)).

Yêu cầu Android 10 trở lên, điện thoại 64-bit (arm64).

### Cách dùng
1. Sao chép link rồi dán vào app, hoặc dùng **Chia sẻ → Mini-Y2mate** từ app YouTube, Facebook, TikTok. App tự chọn đúng tab nền tảng.
2. Xem trước ảnh bìa, tiêu đề, kênh, thời lượng.
3. Chọn **Video** hoặc **Âm thanh**, định dạng, chất lượng rồi bấm tải.

| | Tùy chọn |
|---|---|
| Video | mp4, webm, mkv, avi, mov, flv · 360p đến 2160p (Facebook, TikTok có ít mức hơn) |
| Âm thanh | mp3, m4a, aac, flac, ogg, wav, opus · chọn được bitrate |
| iPhone Compatible | H.264 + AAC trong mp4, phát được trên iPhone |

File lưu ở `Download/Mini-Y2mate`. Không cần cấp quyền bộ nhớ.

### Playlist
- **Tắt công tắc Playlist** (mặc định): chỉ tải một video. Nếu bạn dán link playlist thuần, chỉ video đầu tiên của playlist được tải.
- **Bật công tắc Playlist**: tải cả playlist vào một thư mục riêng, đánh số theo thứ tự.

### Tính năng hữu ích
- Hiển thị tiến độ, tốc độ, thời gian còn lại; có thông báo và nút Hủy; tải tiếp tục khi chạy nền.
- **Thử lại** để tải tiếp phần dang dở.
- Lịch sử tải, có nút mở và chia sẻ từng file.
- Nhập **cookies.txt** cho video giới hạn tuổi hoặc dành cho thành viên.
- Bảng output hiển thị log yt-dlp, tiện khi báo lỗi.

### Cập nhật
Mở bảng **Cookies & yt-dlp**:
- **Kiểm tra cập nhật yt-dlp**: cho biết yt-dlp đi kèm đã mới nhất chưa.
- **Kiểm tra cập nhật app**: tải APK mới, lưu một bản vào `Download/` và mở màn hình cài đặt. Kết quả hiện ngay trong bảng.

### Xử lý sự cố
| Hiện tượng | Gợi ý |
|---|---|
| Thiếu một số mức chất lượng | Cập nhật app. Nếu vẫn thiếu, gửi log trong bảng output. |
| Lần tải đầu tiên chậm | YouTube yêu cầu giải một thử thách cho mỗi phiên bản player rồi được lưu cache. Các lần sau nhanh hơn nhiều. |
| Chọn webm nhưng ra mkv hoặc mp4 | Cập nhật lên bản mới nhất. |
| Không cài được bản cập nhật | Bật "Cài đặt từ nguồn này" cho app. File APK cũng nằm trong `Download/`. |
| Video giới hạn tuổi hoặc cần đăng nhập | Nhập `cookies.txt`. |

Chỉ tải nội dung bạn có quyền tải và tuân thủ điều khoản của từng nền tảng.

---

## Dành cho nhà phát triển

### Công nghệ
| Thành phần | Công nghệ |
|---|---|
| Giao diện | Kotlin, Jetpack Compose (Material 3) |
| Chạy yt-dlp | [Chaquopy](https://chaquo.com/chaquopy/) 17.2.0, Python 3.13. `yt-dlp`, `yt-dlp-ejs`, `certifi`, `cffi` và `curl_cffi` (giả lập trình duyệt) được cài bằng pip lúc build, dùng `--no-deps` vì `curl_cffi` đòi `cffi` mới hơn bản có trong kho Chaquopy. |
| Kotlin ↔ Python | `app/src/main/python/yt_dlp_bridge.py` nhận options dạng JSON, trả tiến độ và log. |
| FFmpeg | Binary arm64 của Termux cùng mọi thư viện phụ thuộc, tải lúc build bằng `scripts/fetch-termux-ffmpeg.sh`, chạy qua JNI (`app/src/main/cpp`). |
| Impersonation | `curl_cffi` (wheel Android từ PyPI). Thư viện phụ thuộc libc++ được đặt vào `jniLibs` bằng `scripts/fetch-curl-cffi-libs.sh`; bridge import nó trước yt-dlp và ghi lỗi import thật vào log nếu thất bại. Dùng cho TikTok. |
| JS runtime | quickjs-ng (mặc định v0.18.0), build bằng `scripts/build-quickjs.sh`, đóng gói thành `libqjs.so`. |
| Cập nhật | `UpdateChecker.kt` đọc `docs/update.json` (GitHub Pages) hoặc GitHub Releases. |

`applicationId` `com.nam2006.y2mate`, `minSdk` 29, `targetSdk` 34, `abiFilters` `arm64-v8a`.

### Build
Workflow **Build APK** (`.github/workflows/build-apk.yml`, chạy thủ công bằng `workflow_dispatch`) làm lần lượt:
1. Tính version code kế tiếp từ `versioncode.txt`. Chỉ commit số mới khi build thành công.
2. `scripts/fetch-termux-ffmpeg.sh` tải FFmpeg và giải thư viện đệ quy theo `NEEDED`. Thiếu thư viện nào thì tự tìm gói Termux chứa nó và tải thêm. Build lỗi nếu cuối cùng vẫn không tìm được.
3. `scripts/build-quickjs.sh` build quickjs-ng cho arm64.
4. Ký bằng `release.keystore`, rồi chạy `gradle :app:assembleRelease`.
5. Tạo GitHub Release `v<versionCode>` và cập nhật `docs/update.json`.

Build cục bộ cần JDK 17, Python 3.13 (Chaquopy 17 yêu cầu build Python trùng bản với app), Android SDK và NDK. Chạy hai script trên rồi `gradle :app:assembleRelease`.

### Dung lượng APK
- Thư viện FFmpeg khoảng 95 MB chưa nén, nằm trong `assets/ffmpeg/lib`. Không đưa `so` vào `noCompress` trong `app/build.gradle.kts`, nếu không chúng bị lưu không nén.
- Thư viện Termux đã được strip sẵn nên strip thêm không giảm.
- Muốn APK nhỏ hơn nhiều phải tự build FFmpeg gọn, ít codec.

### Chi tiết cần biết
- **Thứ tự client (YouTube).** Thử client mặc định của yt-dlp trước, rồi đến `tv`, `web_safari`, `web_embedded` làm dự phòng (đều không cần PO token). Đã bỏ `android_vr` vì cần PO token và gây lỗi cho video/âm thanh, nặng nhất là playlist.
- **Cache challenge.** yt-dlp mặc định tắt cache player đã tiền xử lý (`_ENABLE_PREPROCESSED_PLAYER_CACHE`). Bridge bật nó và lưu ở `filesDir/yt-dlp-cache` (tham số của yt-dlp là `cachedir`, không phải `cache_dir`). Chỉ giữ 2 player mới nhất. Dòng log `[cache] … player đã tiền xử lý: N file` cho biết cache có hoạt động không.
- **Timeout QuickJS.** Bridge chạy QuickJS với timeout 180 giây, bản gốc của yt-dlp không có. Nếu giải lỗi, hết giờ, hoặc trả kết quả lỗi khi đang dùng player đã cache thì bridge xóa cache player đó và giải lại một lần, đồng thời ghi cảnh báo `[jsc] …` vào log.
- **Thư mục tạm.** Chaquopy đặt `TMPDIR` vào một thư mục có thể chưa tồn tại. Bridge tạo nó trước khi chạy yt-dlp. Thiếu thì QuickJS báo `No usable temporary directory`.
- **Playlist.** yt-dlp không có tùy chọn `yes_playlist`. Bridge đặt `noplaylist` rõ ràng. Với link playlist thuần (không có video id) thì `noplaylist` không có tác dụng, nên khi công tắc tắt bridge thêm `playlist_items=1`.
- **Webm.** Bộ chọn định dạng ưu tiên stream VP9/AV1 + Opus để ghép thẳng. Nếu kết quả không phải webm, `FFmpegVideoConvertor` sẽ encode lại, chậm trên điện thoại.
- **Mốc thời gian trong log.** Các dòng log chính có `[phút:giây]`, giúp biết bước nào chậm.

### Cấu trúc thư mục
```
app/src/main/java/com/nam2006/y2mate/   Kotlin: giao diện, Downloader, DownloadService, UpdateChecker, stores
app/src/main/python/yt_dlp_bridge.py    cầu nối yt-dlp
app/src/main/cpp/                       JNI chạy ffmpeg
scripts/                                fetch-termux-ffmpeg.sh, build-quickjs.sh (các script còn lại thuộc pipeline build wheel, không nằm trong build APK)
docs/                                   GitHub Pages: update.json
.github/workflows/                      build-apk.yml, build-wheels.yml
versioncode.txt                         do CI tự tăng
```

`release.keystore` trong repo là khoá công khai. Chỉ tin APK tải từ Releases của repo này.
