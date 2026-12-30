# 贡献指南

先用小样本复现问题。报告中注明 Android API、窗口大小、操作步骤和预期结果。请使用合成图片，不提交私人照片、内容 URI、设备标识、原始日志或签名材料。

## 本地验证

日常修改可只运行相关测试。提交前按 [README](README.md) 构建。JVM 报告位于 `app/build/reports/tests/testDebugUnitTest/index.html`，Lint 报告位于 `app/build/reports/lint-results-debug.html`。

启动专用测试 AVD。下例使用 Python 3 和 Android SDK 的 adb，按实际 AVD 名称和端口替换参数。脚本会在指定模拟器上覆盖安装两个 Debug APK，测试可能清理应用测试数据。

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
python tools/emulator_tests.py --serial emulator-5584 --avd ImageToPDF_QA35 --class-filter PdfExporterInstrumentedTest
```

移除 `--class-filter` 可按类顺序运行全部仪器测试。每类单独启动 AndroidJUnitRunner，默认上限 240 秒。脚本核验模拟器和 AVD，拒绝零用例、跳过、异常结束或计数不一致。原始结果保存在 `app/build/reports/emulator/<serial>/`，超时先看最后一条 test，再单跑该类。分组运行无法排除同进程整套运行的顺序依赖。

## 修改约定

- 页面身份使用条目 ID，URI 可以重复。修改恢复格式时保留旧版读取测试。
- 检测和增强的调整要附上可复现输入与对比结果。日常验证优先单张、多张、带阴影和低对比度样本。
- 涉及异步回调时，覆盖取消、迟到结果和资源释放。用明确的事件同步，避免固定延时。
- 发布前在目标设备检查相册选择、横竖屏切换、四角拖动、授权恢复、保存与取消。不要将签名密钥加入仓库。

## 反馈与开发

普通问题请选择 Bug 模板。功能建议请说明使用场景、现有操作的困难和期望结果。安全问题请先看 [安全反馈](SECURITY.md)。

按 [构建说明](README.md) 配置 JDK 25 与 Android SDK 37，在 Android Studio 同步 Gradle。保持现有 Kotlin 格式、四空格缩进和模块边界，避免混入无关格式化。

一个 PR 聚焦一个问题，说明动机、改动、关联 Issue（如有）、实际验证和未测范围。界面变化请附脱敏截图。提交前检查暂存差异，排除 local.properties、密钥、个人路径和构建产物。
