# 第三方声明 · Third-party notices

本清单对应 PictLeaf v1.0.0 正式版的 releaseRuntimeClasspath。分发 APK 时请保留 [assets/licenses](app/src/main/assets/licenses) 全部文件和制品自带声明。复制组件源文件时请一并保留原有版权、许可、归属及修改说明。上游声明中的项目名和年份按各自版本保留。

## 随应用分发 · Runtime

- [AndroidX](https://android.googlesource.com/platform/frameworks/support/)（含 Compose、Material 3、ExifInterface）、[Kotlin](https://github.com/JetBrains/kotlin)、[协程](https://github.com/Kotlin/kotlinx.coroutines)、[序列化](https://github.com/Kotlin/kotlinx.serialization)、[JetBrains 注解](https://github.com/JetBrains/java-annotations)、[JSpecify](https://github.com/jspecify/jspecify) 和 [Guava ListenableFuture](https://repo.maven.apache.org/maven2/com/google/guava/guava-parent/26.0-android/guava-parent-26.0-android.pom) 适用 [Apache-2.0](LICENSE)。Guava 的许可见父 POM。
- [PdfBox-Android 2.0.27.0](https://github.com/TomRoush/PdfBox-Android/tree/v2.0.27.0) 采用 Apache-2.0。保留该版本的 LICENSE 和 NOTICE，以及 [Apache PDFBox、FontBox 2.0.27](https://repo.maven.apache.org/maven2/org/apache/pdfbox/) 的对应文本。包括 Apache Software Foundation、原 PDFBox 和 FontBox 作者、Atos Worldline、Adobe 和 Unicode 的声明，涉及 AFM、CMap 和字形表等资源。具体归属、免责声明及条件见目录内同名文件。
- AAR 内 Liberation Sans Regular 2.1.5 的字体元数据标明 Digitized data copyright (c) 2010 Google Corporation 和 Copyright (c) 2012 Red Hat, Inc.。完整 SIL Open Font License 1.1 与保留字体名称见 [PDFBox-LICENSE](app/src/main/assets/licenses/PDFBox-LICENSE.txt)。请保留字体许可，修改字体时复核命名条件。
- PDFBox 间接引入 [Bouncy Castle Java 1.87](https://github.com/bcgit/bc-java/tree/r1rv87)。Copyright (c) 2000-2023 The Legion of the Bouncy Castle Inc.。保留 [Bouncy Castle 许可全文](app/src/main/assets/licenses/BouncyCastle.txt)，取自该版 bcprov 的 org.bouncycastle.LICENSE。

### 解析版本 · Resolved artifacts

每项链接指向实际版本的 POM。除 org.bouncycastle 三项适用 Bouncy Castle Licence 外，组件主许可均为 Apache-2.0。资源例外见上文。平台约束和无独立制品的重定向模块不重复计入。

- [`androidx.activity:activity-compose:1.8.2`](https://dl.google.com/dl/android/maven2/androidx/activity/activity-compose/1.8.2/activity-compose-1.8.2.pom)
- [`androidx.activity:activity-ktx:1.8.2`](https://dl.google.com/dl/android/maven2/androidx/activity/activity-ktx/1.8.2/activity-ktx-1.8.2.pom)
- [`androidx.activity:activity:1.8.2`](https://dl.google.com/dl/android/maven2/androidx/activity/activity/1.8.2/activity-1.8.2.pom)
- [`androidx.annotation:annotation-experimental:1.4.1`](https://dl.google.com/dl/android/maven2/androidx/annotation/annotation-experimental/1.4.1/annotation-experimental-1.4.1.pom)
- [`androidx.annotation:annotation-jvm:1.9.1`](https://dl.google.com/dl/android/maven2/androidx/annotation/annotation-jvm/1.9.1/annotation-jvm-1.9.1.pom)
- [`androidx.arch.core:core-common:2.2.0`](https://dl.google.com/dl/android/maven2/androidx/arch/core/core-common/2.2.0/core-common-2.2.0.pom)
- [`androidx.arch.core:core-runtime:2.2.0`](https://dl.google.com/dl/android/maven2/androidx/arch/core/core-runtime/2.2.0/core-runtime-2.2.0.pom)
- [`androidx.autofill:autofill:1.0.0`](https://dl.google.com/dl/android/maven2/androidx/autofill/autofill/1.0.0/autofill-1.0.0.pom)
- [`androidx.collection:collection-jvm:1.5.0`](https://dl.google.com/dl/android/maven2/androidx/collection/collection-jvm/1.5.0/collection-jvm-1.5.0.pom)
- [`androidx.collection:collection-ktx:1.5.0`](https://dl.google.com/dl/android/maven2/androidx/collection/collection-ktx/1.5.0/collection-ktx-1.5.0.pom)
- [`androidx.compose.animation:animation-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/animation/animation-android/1.10.4/animation-android-1.10.4.pom)
- [`androidx.compose.animation:animation-core-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/animation/animation-core-android/1.10.4/animation-core-android-1.10.4.pom)
- [`androidx.compose.foundation:foundation-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/foundation/foundation-android/1.10.4/foundation-android-1.10.4.pom)
- [`androidx.compose.foundation:foundation-layout-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/foundation/foundation-layout-android/1.10.4/foundation-layout-android-1.10.4.pom)
- [`androidx.compose.material3:material3-android:1.4.0`](https://dl.google.com/dl/android/maven2/androidx/compose/material3/material3-android/1.4.0/material3-android-1.4.0.pom)
- [`androidx.compose.material:material-ripple-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/material/material-ripple-android/1.10.4/material-ripple-android-1.10.4.pom)
- [`androidx.compose.runtime:runtime-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/runtime/runtime-android/1.10.4/runtime-android-1.10.4.pom)
- [`androidx.compose.runtime:runtime-annotation-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/runtime/runtime-annotation-android/1.10.4/runtime-annotation-android-1.10.4.pom)
- [`androidx.compose.runtime:runtime-retain-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/runtime/runtime-retain-android/1.10.4/runtime-retain-android-1.10.4.pom)
- [`androidx.compose.runtime:runtime-saveable-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/runtime/runtime-saveable-android/1.10.4/runtime-saveable-android-1.10.4.pom)
- [`androidx.compose.ui:ui-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/ui/ui-android/1.10.4/ui-android-1.10.4.pom)
- [`androidx.compose.ui:ui-geometry-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/ui/ui-geometry-android/1.10.4/ui-geometry-android-1.10.4.pom)
- [`androidx.compose.ui:ui-graphics-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/ui/ui-graphics-android/1.10.4/ui-graphics-android-1.10.4.pom)
- [`androidx.compose.ui:ui-text-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/ui/ui-text-android/1.10.4/ui-text-android-1.10.4.pom)
- [`androidx.compose.ui:ui-tooling-preview-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/ui/ui-tooling-preview-android/1.10.4/ui-tooling-preview-android-1.10.4.pom)
- [`androidx.compose.ui:ui-unit-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/ui/ui-unit-android/1.10.4/ui-unit-android-1.10.4.pom)
- [`androidx.compose.ui:ui-util-android:1.10.4`](https://dl.google.com/dl/android/maven2/androidx/compose/ui/ui-util-android/1.10.4/ui-util-android-1.10.4.pom)
- [`androidx.concurrent:concurrent-futures:1.1.0`](https://dl.google.com/dl/android/maven2/androidx/concurrent/concurrent-futures/1.1.0/concurrent-futures-1.1.0.pom)
- [`androidx.core:core-ktx:1.16.0`](https://dl.google.com/dl/android/maven2/androidx/core/core-ktx/1.16.0/core-ktx-1.16.0.pom)
- [`androidx.core:core-viewtree:1.0.0`](https://dl.google.com/dl/android/maven2/androidx/core/core-viewtree/1.0.0/core-viewtree-1.0.0.pom)
- [`androidx.core:core:1.16.0`](https://dl.google.com/dl/android/maven2/androidx/core/core/1.16.0/core-1.16.0.pom)
- [`androidx.customview:customview-poolingcontainer:1.0.0`](https://dl.google.com/dl/android/maven2/androidx/customview/customview-poolingcontainer/1.0.0/customview-poolingcontainer-1.0.0.pom)
- [`androidx.documentfile:documentfile:1.0.0`](https://dl.google.com/dl/android/maven2/androidx/documentfile/documentfile/1.0.0/documentfile-1.0.0.pom)
- [`androidx.dynamicanimation:dynamicanimation:1.0.0`](https://dl.google.com/dl/android/maven2/androidx/dynamicanimation/dynamicanimation/1.0.0/dynamicanimation-1.0.0.pom)
- [`androidx.emoji2:emoji2:1.4.0`](https://dl.google.com/dl/android/maven2/androidx/emoji2/emoji2/1.4.0/emoji2-1.4.0.pom)
- [`androidx.exifinterface:exifinterface:1.3.7`](https://dl.google.com/dl/android/maven2/androidx/exifinterface/exifinterface/1.3.7/exifinterface-1.3.7.pom)
- [`androidx.graphics:graphics-path:1.0.1`](https://dl.google.com/dl/android/maven2/androidx/graphics/graphics-path/1.0.1/graphics-path-1.0.1.pom)
- [`androidx.interpolator:interpolator:1.0.0`](https://dl.google.com/dl/android/maven2/androidx/interpolator/interpolator/1.0.0/interpolator-1.0.0.pom)
- [`androidx.legacy:legacy-support-core-utils:1.0.0`](https://dl.google.com/dl/android/maven2/androidx/legacy/legacy-support-core-utils/1.0.0/legacy-support-core-utils-1.0.0.pom)
- [`androidx.lifecycle:lifecycle-common-java8:2.9.4`](https://dl.google.com/dl/android/maven2/androidx/lifecycle/lifecycle-common-java8/2.9.4/lifecycle-common-java8-2.9.4.pom)
- [`androidx.lifecycle:lifecycle-common-jvm:2.9.4`](https://dl.google.com/dl/android/maven2/androidx/lifecycle/lifecycle-common-jvm/2.9.4/lifecycle-common-jvm-2.9.4.pom)
- [`androidx.lifecycle:lifecycle-livedata-core-ktx:2.9.4`](https://dl.google.com/dl/android/maven2/androidx/lifecycle/lifecycle-livedata-core-ktx/2.9.4/lifecycle-livedata-core-ktx-2.9.4.pom)
- [`androidx.lifecycle:lifecycle-livedata-core:2.9.4`](https://dl.google.com/dl/android/maven2/androidx/lifecycle/lifecycle-livedata-core/2.9.4/lifecycle-livedata-core-2.9.4.pom)
- [`androidx.lifecycle:lifecycle-livedata:2.9.4`](https://dl.google.com/dl/android/maven2/androidx/lifecycle/lifecycle-livedata/2.9.4/lifecycle-livedata-2.9.4.pom)
- [`androidx.lifecycle:lifecycle-process:2.9.4`](https://dl.google.com/dl/android/maven2/androidx/lifecycle/lifecycle-process/2.9.4/lifecycle-process-2.9.4.pom)
- [`androidx.lifecycle:lifecycle-runtime-android:2.9.4`](https://dl.google.com/dl/android/maven2/androidx/lifecycle/lifecycle-runtime-android/2.9.4/lifecycle-runtime-android-2.9.4.pom)
- [`androidx.lifecycle:lifecycle-runtime-compose-android:2.9.4`](https://dl.google.com/dl/android/maven2/androidx/lifecycle/lifecycle-runtime-compose-android/2.9.4/lifecycle-runtime-compose-android-2.9.4.pom)
- [`androidx.lifecycle:lifecycle-runtime-ktx-android:2.9.4`](https://dl.google.com/dl/android/maven2/androidx/lifecycle/lifecycle-runtime-ktx-android/2.9.4/lifecycle-runtime-ktx-android-2.9.4.pom)
- [`androidx.lifecycle:lifecycle-viewmodel-android:2.9.4`](https://dl.google.com/dl/android/maven2/androidx/lifecycle/lifecycle-viewmodel-android/2.9.4/lifecycle-viewmodel-android-2.9.4.pom)
- [`androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.4`](https://dl.google.com/dl/android/maven2/androidx/lifecycle/lifecycle-viewmodel-ktx/2.9.4/lifecycle-viewmodel-ktx-2.9.4.pom)
- [`androidx.lifecycle:lifecycle-viewmodel-savedstate-android:2.9.4`](https://dl.google.com/dl/android/maven2/androidx/lifecycle/lifecycle-viewmodel-savedstate-android/2.9.4/lifecycle-viewmodel-savedstate-android-2.9.4.pom)
- [`androidx.lifecycle:lifecycle-viewmodel:2.9.4`](https://dl.google.com/dl/android/maven2/androidx/lifecycle/lifecycle-viewmodel/2.9.4/lifecycle-viewmodel-2.9.4.pom)
- [`androidx.loader:loader:1.0.0`](https://dl.google.com/dl/android/maven2/androidx/loader/loader/1.0.0/loader-1.0.0.pom)
- [`androidx.localbroadcastmanager:localbroadcastmanager:1.0.0`](https://dl.google.com/dl/android/maven2/androidx/localbroadcastmanager/localbroadcastmanager/1.0.0/localbroadcastmanager-1.0.0.pom)
- [`androidx.print:print:1.0.0`](https://dl.google.com/dl/android/maven2/androidx/print/print/1.0.0/print-1.0.0.pom)
- [`androidx.profileinstaller:profileinstaller:1.4.0`](https://dl.google.com/dl/android/maven2/androidx/profileinstaller/profileinstaller/1.4.0/profileinstaller-1.4.0.pom)
- [`androidx.savedstate:savedstate-android:1.3.2`](https://dl.google.com/dl/android/maven2/androidx/savedstate/savedstate-android/1.3.2/savedstate-android-1.3.2.pom)
- [`androidx.savedstate:savedstate-compose-android:1.3.2`](https://dl.google.com/dl/android/maven2/androidx/savedstate/savedstate-compose-android/1.3.2/savedstate-compose-android-1.3.2.pom)
- [`androidx.savedstate:savedstate-ktx:1.3.2`](https://dl.google.com/dl/android/maven2/androidx/savedstate/savedstate-ktx/1.3.2/savedstate-ktx-1.3.2.pom)
- [`androidx.startup:startup-runtime:1.1.1`](https://dl.google.com/dl/android/maven2/androidx/startup/startup-runtime/1.1.1/startup-runtime-1.1.1.pom)
- [`androidx.tracing:tracing:1.2.0`](https://dl.google.com/dl/android/maven2/androidx/tracing/tracing/1.2.0/tracing-1.2.0.pom)
- [`androidx.transition:transition:1.6.0`](https://dl.google.com/dl/android/maven2/androidx/transition/transition/1.6.0/transition-1.6.0.pom)
- [`androidx.versionedparcelable:versionedparcelable:1.1.1`](https://dl.google.com/dl/android/maven2/androidx/versionedparcelable/versionedparcelable/1.1.1/versionedparcelable-1.1.1.pom)
- [`androidx.window:window-core-android:1.5.0`](https://dl.google.com/dl/android/maven2/androidx/window/window-core-android/1.5.0/window-core-android-1.5.0.pom)
- [`androidx.window:window:1.5.0`](https://dl.google.com/dl/android/maven2/androidx/window/window/1.5.0/window-1.5.0.pom)
- [`com.google.guava:listenablefuture:1.0`](https://repo.maven.apache.org/maven2/com/google/guava/listenablefuture/1.0/listenablefuture-1.0.pom)
- [`com.tom-roush:pdfbox-android:2.0.27.0`](https://repo.maven.apache.org/maven2/com/tom-roush/pdfbox-android/2.0.27.0/pdfbox-android-2.0.27.0.pom)
- [`org.bouncycastle:bcpkix-jdk15to18:1.87`](https://repo.maven.apache.org/maven2/org/bouncycastle/bcpkix-jdk15to18/1.87/bcpkix-jdk15to18-1.87.pom)
- [`org.bouncycastle:bcprov-jdk15to18:1.87`](https://repo.maven.apache.org/maven2/org/bouncycastle/bcprov-jdk15to18/1.87/bcprov-jdk15to18-1.87.pom)
- [`org.bouncycastle:bcutil-jdk15to18:1.87`](https://repo.maven.apache.org/maven2/org/bouncycastle/bcutil-jdk15to18/1.87/bcutil-jdk15to18-1.87.pom)
- [`org.jetbrains.kotlin:kotlin-stdlib:2.2.10`](https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.2.10/kotlin-stdlib-2.2.10.pom)
- [`org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0`](https://repo.maven.apache.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-android/1.9.0/kotlinx-coroutines-android-1.9.0.pom)
- [`org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.9.0`](https://repo.maven.apache.org/maven2/org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.9.0/kotlinx-coroutines-core-jvm-1.9.0.pom)
- [`org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.7.3`](https://repo.maven.apache.org/maven2/org/jetbrains/kotlinx/kotlinx-serialization-core-jvm/1.7.3/kotlinx-serialization-core-jvm-1.7.3.pom)
- [`org.jetbrains:annotations:23.0.0`](https://repo.maven.apache.org/maven2/org/jetbrains/annotations/23.0.0/annotations-23.0.0.pom)
- [`org.jspecify:jspecify:1.0.0`](https://repo.maven.apache.org/maven2/org/jspecify/jspecify/1.0.0/jspecify-1.0.0.pom)

## 开发与验收 · Development only

- 构建使用 [Gradle](https://gradle.org/) 9.6.0、Android Gradle Plugin 9.4.1、Compose 编译插件 2.2.10（Apache-2.0）。仓库内 Wrapper 的上游许可和脚本头应保留。JDK、Android SDK 和模拟器按各自条款另行安装。
- JVM 测试使用 JUnit 4.13.2（EPL-1.0）。仪器测试使用 AndroidX Test、Espresso 3.7.0 和 Compose UI Test（Apache-2.0）。UI Tooling 与测试 manifest 仅用于调试。声明版本见 [版本目录](gradle/libs.versions.toml)。
- [S7](validation/s7/README.md) 用 Python、Pillow 和 NumPy 合成样张和校准卡。字体由生成环境提供。首页讲义为合成内容，截图来自 Android 模拟器。仓库未随讲义附带系统字体文件。[品牌来源](branding/README.md) 单独记录。

发布前请按最终 APK 复核移植版与上游资源的差异、嵌套声明的适用范围，以及展示素材所用系统字体的使用条件。此处记录工程核查结果，不能替代法律意见。
