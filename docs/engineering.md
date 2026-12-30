# 工程说明

## 页面与任务

MainActivity 负责 Compose 宿主、停止时刷新会话和内存回调。MainScreen 协调系统选择器和模式。SelectedImagesState 是选择与排序的来源，移动条目在一次 Compose 快照中完成。ScannerViewModel.bindImages 按 ID 对齐页面，扫描任务串行处理。编辑器使用独立互斥锁和会话标识，允许在队列运行中调整已有页面。发布前重新校验页面、任务代次与草稿。

ImageUriAccess 使用应用上下文，按提交顺序在后台处理持久读授权。重复 URI 仅在最后一个引用移除后释放。Compose 保存非空列表为 id:uri，明确清空时保存一个无冒号标记。首次加载中的空列表仍可接受磁盘会话。ScanSessionStore 使用私有 scan_session 首选项，排除云备份和设备迁移。会话格式 v1，页面规格写 v33，读取 v32 时补中性调节值。持久化有 256 页及序列化长度上限，超限时可能省略尾部设置或页面。

## 像素与文件

1. ImagePreprocessor 先读边界与 EXIF，再采样解码，按需变换并铺白。普通缩略图最多并行解码 3 张。
2. ScanPipeline 通过灰度边缘、四边形候选和置信度选择裁切。中等置信度需复核，未找到时保留全幅。透视矫正后分条统计色调。DraftSpecResolver 复用同一编辑会话内匹配裁切和统计参数的结果。变更裁切仍需为后续模式切换记录统计。
3. 同一张 Bitmap 可能由原图、整幅或零旋转路径原样返回。替换时按对象身份回收。派发取消时清理未交付结果。已交 Compose 显示的图片只释放引用，避免渲染线程访问已回收像素。
4. PdfExportViewModel 冻结页面列表。PdfExporter 按序消费 URI 或 Prepared 渲染器，每页写入后释放位图。PDFBox 使用混合临时存储，32 MiB 是其内存配置，应用总内存另计。文件完成后替换私有暂存文件，再通过 SAF 复制。启动清理完成前其他导出等待。系统提供程序无法保证原子写入，失败时尝试删除刚创建的残件。

## 输出参数

普通模式默认长边上限 3000 像素，扫描工作图上限 2560 像素。页面随图片比例变化，默认按 150 DPI 换算尺寸，JPEG 质量参数为 0.85。原图模式跳过色调增强，仍可能缩放、旋转和重新编码。

## 主要依赖

| 组件 | 用途 | 许可 |
| --- | --- | --- |
| Kotlin、kotlinx.coroutines | 语言、任务调度 | Apache-2.0 |
| AndroidX Activity、Core、Lifecycle、Compose、Material 3、ExifInterface | UI、状态、图片方向 | Apache-2.0 |
| PdfBox-Android 2.0.27.0 | PDF 生成 | Apache-2.0 |
| Bouncy Castle Java 1.72，bcprov、bcpkix、bcutil | PDFBox 间接依赖 | Bouncy Castle License，MIT 风格 |
| JUnit 4.13.2 | 测试 | EPL-1.0 |
| AndroidX Test、Espresso | 仪器测试 | Apache-2.0 |

直接版本见 gradle/libs.versions.toml。用 Gradle 的 :app:dependencies --configuration releaseRuntimeClasspath 核对解析结果。解析版本、上游声明和分发核查见[第三方声明](../THIRD_PARTY_NOTICES.md)。Lint 对 bcpkix 的信任管理器有告警。当前生成路径不主动使用 TLS 或证书验证，仍需跟踪上游安全公告，升级时重跑 PDF 回归。
