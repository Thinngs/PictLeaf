<p align="center"><img src="branding/pictleaf-512.png" width="112" alt="PictLeaf"></p>
<h1 align="center">PictLeaf · 图转</h1>
<p align="center"><strong>让图片成页。</strong><br>From pictures to pages.</p>
<p align="center">
  <strong><a href="https://github.com/Thinngs/PictLeaf/releases/latest">下载最新版 · Download Latest Release</a></strong><br>
  <a href="https://github.com/Thinngs/PictLeaf/releases/download/v1.0.0/PictLeaf-v1.0.0.apk">下载 v1.0.0 APK · Download v1.0.0 APK</a>
</p>
<p align="center"><code>Android 8.0+</code> <code>Kotlin</code> <code>Jetpack Compose</code> <code>Apache-2.0</code></p>

把课件截图、手写笔记和拍下的纸质资料整理成一份 PDF。图片处理和 PDF 生成都在 Android 设备上完成。免费开源，无需账号，没有广告或订阅。

Turn slides, handwritten notes and photos of paper documents into a single PDF on your Android device. Free and open source, with no accounts, ads or subscriptions.

## 应用截图 · Screenshots

<p align="center"><img src="docs/images/screenshots/home.png" width="31%" alt="首页 Home">
<img src="docs/images/screenshots/order.png" width="31%" alt="排序 Reorder">
<img src="docs/images/screenshots/grid.png" width="31%" alt="扫描 Scan"></p>

<p align="center"><img src="docs/images/screenshots/editor.png" width="31%" alt="裁切 Crop">
<img src="docs/images/screenshots/auto.png" width="31%" alt="增强 Enhance">
<img src="docs/images/screenshots/saved.png" width="31%" alt="已保存 Saved"></p>

<details>
<summary>横屏编辑 · Landscape editor</summary>

![横屏编辑器 · Landscape editor](docs/images/screenshots/wide.png)

</details>

## 功能 · Features

- **整理页面**　每次最多选择 99 张，分批添加至 256 页。先点要移动的图片，再点目标位置。重复图片可分别移动或删除。
- **普通 PDF**　保留完整画面，按 EXIF 调整方向，透明区域铺白。
- **文档扫描**　自动寻找纸张，支持四角裁切、透视矫正、旋转、亮度和对比度调节。宽屏下预览和控件并排显示。
- **导出与恢复**　可取消 PDF 生成。重新打开时可恢复已保存的扫描会话。未应用的草稿可能丢失。

- **Arrange pages.** Pick up to 99 images at a time and add batches up to 256 pages. Tap a page and then its destination to move it. Each copy of a repeated image can be moved or removed independently.
- **Standard PDF.** Keep the full frame, honor EXIF orientation and flatten transparency onto white.
- **Document scan.** Detect the page, refine all four corners, correct perspective, rotate and adjust brightness or contrast. Wide screens show the preview beside the controls.
- **Export and resume.** Cancel PDF generation or resume a saved scan session later. Unapplied edits may be lost.

## 扫描效果 · Scan results

同一张合成讲义，同一组裁切点。从左到右为原图、彩色增强、灰度、黑白。下图截自应用预览，仅裁切和等比缩放。原图模式也会应用透视矫正。浅色笔迹建议对照原图和灰度。

One synthetic worksheet, one set of corners. From left to right, **Original · Auto Color · Grayscale · Black and White**. These are cropped, proportionally scaled previews from the app. Original keeps perspective correction. For faint marks, compare Original with Grayscale.

<p align="center"><img src="docs/images/comparisons/original.png" width="23%" alt="原图 Original">
<img src="docs/images/comparisons/auto.png" width="23%" alt="彩色增强 Auto Color">
<img src="docs/images/comparisons/grayscale.png" width="23%" alt="灰度 Grayscale">
<img src="docs/images/comparisons/mono.png" width="23%" alt="黑白 Black and White"></p>

## 快速开始 · Getting started

在 Android 8.0（API 26）及以上设备上，从 [GitHub Releases](https://github.com/Thinngs/PictLeaf/releases/latest) 下载并安装 APK，无需编译或注册。应用可离线使用，英文名为 PictLeaf，操作界面以中文为主。请勿安装来源不明的 APK。

旧调试版与正式版签名不同，可能无法直接覆盖安装。如需卸载调试版，请先导出重要文档并备份需要保留的数据。

添加图片、整理顺序，选择普通 PDF 或文档扫描。检查预览，生成 PDF 后在系统文件选择器中指定保存位置。

On Android 8.0 (API 26) or later, install the APK from [GitHub Releases](https://github.com/Thinngs/PictLeaf/releases/latest). No build or account is required. The app works offline. Its English name is PictLeaf, and most controls are in Chinese. Avoid APKs from unknown sources.

An older debug build uses a different signing key, so Android may block an in-place update. Export important documents and back up any data you need before uninstalling it.

Add images, arrange the pages and choose standard PDF or document scan. Review the preview, generate the PDF and select a destination in the system file picker.

## 隐私 · Privacy

应用未申请联网或全盘存储权限，未集成广告或统计 SDK。应用尝试保留所选 URI 的读取授权，使用私有偏好设置保存扫描图片引用、页序和已应用的参数。该记录排除在系统云备份和设备迁移之外。删除原图或撤销授权可能影响恢复。

PDF 先在应用私有目录生成，再复制到所选位置。相册和保存位置可能来自会联网的第三方文件提供程序。

The app requests neither Internet nor all-files access and includes no advertising or analytics SDKs. It tries to retain read access to selected URIs. Private preferences store scan references, page order and applied settings, excluded from cloud backup and device transfer. Deleted originals or revoked access can prevent recovery.

The PDF is staged in private storage before it is copied to your chosen destination. Photo and file providers you select may use the network.

## 技术栈 · Tech stack

Kotlin、协程、AndroidX、Jetpack Compose 与 Material 3 构成应用基础。扫描管线使用 Bitmap、灰度边缘检测、四边形评分和分条色调统计。PDFBox Android 负责写入 PDF。详见[工程说明](docs/engineering.md)。

Built with Kotlin, coroutines, AndroidX, Jetpack Compose and Material 3. The bitmap pipeline uses grayscale edges, quadrilateral scoring and strip-based tone statistics. PDFBox Android writes the PDF. See the [engineering notes in Chinese](docs/engineering.md).

## 构建 · Build

```sh
git clone https://github.com/Thinngs/PictLeaf.git
cd PictLeaf
```

在 Windows、JDK 25、Android SDK Platform 37 和 Gradle Wrapper 9.6.0 上验证。用 Android Studio 打开仓库根目录，配置 SDK 和 Gradle JDK 后同步，或设置 JAVA_HOME 与 ANDROID_HOME。首次构建需联网获取依赖。

Verified on Windows with JDK 25, Android SDK Platform 37 and Gradle Wrapper 9.6.0. Open the repository root in Android Studio, select the SDK and Gradle JDK and sync, or set JAVA_HOME and ANDROID_HOME. The first build needs network access for dependencies.

**Windows**

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleRelease
```

**Linux / macOS**（未实测 · unverified）

```sh
sh gradlew :app:assembleDebug :app:assembleRelease
```

调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。本地构建的 Release 默认未签名，GitHub 发布的 v1.0.0 APK 已签名。

Install the debug APK at `app/build/outputs/apk/debug/app-debug.apk`. Local release builds are unsigned by default. The v1.0.0 APK on GitHub is signed.

## 测试 · Testing

先启动专用测试模拟器。以下示例使用 API 35、Python 3 和 Android SDK Platform Tools。请替换为实际模拟器名称和序列号。脚本安装调试包并按类运行全部仪器测试，可能清除测试数据。

Start a dedicated emulator first. This example uses API 35, Python 3 and Android SDK Platform Tools. Substitute your emulator name and serial. The runner installs both debug APKs and runs instrumentation tests class by class. Test data may be cleared.

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
python tools/emulator_tests.py --serial emulator-5584 --avd ImageToPDF_QA35
```

## 已知限制 · Known limitations

系统选择器可能限制选图数量。大量高分辨率照片需要更多内存和时间。阴影、反光、低对比度或复杂背景可能影响检测和增强，请手动检查四角。PDF 为图片页，没有 OCR 文字层。应用名称已本地化，操作界面仍以中文为主。

System pickers may impose lower limits. Large batches of high-resolution photos take more memory and time. Shadows, glare, low contrast and busy backgrounds can affect detection and enhancement. Check the corners manually. PDFs contain images without an OCR text layer. The app name is localized, while most controls are in Chinese.

[更新记录 · Changelog](CHANGELOG.md)

## 参与项目 · Contributing

提交问题或修改前请阅读[贡献指南](CONTRIBUTING.md)。安全问题请参阅[安全反馈](SECURITY.md)。

See the [contribution guide](CONTRIBUTING.md) and [security policy](SECURITY.md) before reporting issues or submitting changes.

## 许可证 · License

项目代码采用 [Apache License 2.0](LICENSE)。另见[第三方声明](THIRD_PARTY_NOTICES.md)与[品牌说明](branding/README.md)。

The code is licensed under the [Apache License 2.0](LICENSE). See [third-party notices](THIRD_PARTY_NOTICES.md) and [brand guidelines](branding/README.md).

Copyright 2026 Eidric

## 作者 · Author

Eidric
