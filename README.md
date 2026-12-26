# ZipPicViewer（压缩包看图）

跨平台免解压压缩包看图工具，包含 **Android 手机端（Kotlin）** 与 **Windows 桌面端（Rust + egui）** 两套完整原生实现。

## 核心功能

- **免解压直接浏览图片**：支持 `ZIP / CBZ`、`7Z / CB7`、`RAR / CBR`、`TAR / TAR.GZ / TGZ`，自动识别 ZIP 中文文件名编码（UTF-8 / GB18030），自动校正 EXIF 方向，支持双指/滚轮/双击缩放与平滑平移。
- **分卷压缩包解析**：支持 `.7z.001`、`.zip.001`、`.tar.001`、`.z01/.z02/.zip`、`.part1.rar`、`.rar/.r00` 等分卷格式；桌面端单选任意分卷自动寻卷，手机端支持「从文件夹打开」自动合卷与多选分卷。
- **多压缩包识别追加连看**：一次选择多个压缩包（如 `文件01.zip`、`文件02.zip` 或 `文件第一章.zip`、`文件第二章.zip`）自动按中英文自然顺序（支持中文数字）合并连看，并支持看图中途随时「+ 追加」压缩包。
- **加密压缩包 + 密码本**：支持 ZipCrypto、WinZip AES-128/256、7Z AES-256 与加密 RAR 解密；内置**密码本**可批量管理常用密码，打开加密压缩包时先自动尝试密码本，不匹配再提示手动输入。
- **多种浏览视图与沉浸式交互**：
  - 支持 **单页翻页**、**多列瀑布流**、**竖向瀑布流（连看）** 一键切换。
  - 支持 **音量键翻页**（顶部可开关）、单击屏幕隐藏/显示菜单、底部横向缩略图条左右滑动快览与进度条跳转、按名称/时间升序降序排序。
- **智能分集**：7 层自动识别（子目录 / 压缩包名、中英日章节关键词、文件名日期、双段编号、语义前缀、修改日期、大包自动分段），带封面缩略图目录、单集专注浏览与上一集/下一集衔接。
- **隐蔽加密空间**：默认界面无明显入口，**3 秒内连续点击「历史记录」5 次**触发密码 / 指纹（Android Biometric / Windows Hello）解锁；记录与普通历史完全隔离显示，仅在退出应用或切后台 ≥ 20 秒时自动锁定。

---

## 目录结构

```text
.
├── app/                # Android 应用源码（Kotlin + Material 3 + ViewPager2）
├── desktop-rs/         # Windows 桌面端源码（Rust + eframe/egui）
├── gradle/             # Gradle Wrapper
├── build.gradle.kts
└── settings.gradle.kts
```

## 构建说明

### Android 手机版
需要 JDK 17 与 Android SDK (API 34)：
```bash
./gradlew testDebugUnitTest assembleRelease
```
输出 APK 位于 `app/build/outputs/apk/release/app-release.apk`。

### Windows 桌面版（Rust）
需要 Rust toolchain (`x86_64-pc-windows-msvc`) 与 MSVC Build Tools：
```bash
cd desktop-rs
cargo test
cargo build --release
```
输出独立原生可执行文件位于 `desktop-rs/target/release/ZipPicViewer-Desktop.exe`。
