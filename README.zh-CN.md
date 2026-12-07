<p align="right"><strong>简体中文</strong> · <a href="README.md">English</a></p>

<div align="center">
<h1>Pi for Android</h1>
<p>手机上的 AI Agent：优雅离线阅读、本地 Linux 编码，与芯片级硬件视频 / GPU 创作引擎</p>
<p><sub>基于官方 Pi SDK（<code>@earendil-works/pi-coding-agent</code> 1.7.0）构建的第三方 Android 客户端，非官方出品。</sub></p>
<p>
<a href="https://github.com/heikeyangle-code/pi-android/releases/latest"><img src="https://img.shields.io/github/v/release/heikeyangle-code/pi-android?label=%E6%9C%80%E6%96%B0%E7%89%88%E6%9C%AC&style=flat-square" alt="最新版本" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/releases"><img src="https://img.shields.io/github/downloads/heikeyangle-code/pi-android/total?label=%E4%B8%8B%E8%BD%BD%E9%87%8F&style=flat-square" alt="总下载量" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/heikeyangle-code/pi-android/ci.yml?branch=main&label=CI&style=flat-square" alt="CI 状态" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/stargazers"><img src="https://img.shields.io/github/stars/heikeyangle-code/pi-android?label=Stars&style=flat-square" alt="GitHub Stars" /></a>
<a href="LICENSE"><img src="https://img.shields.io/github/license/heikeyangle-code/pi-android?label=%E8%AE%B8%E5%8F%AF%E8%AF%81&style=flat-square" alt="MIT 许可证" /></a>
<img src="https://img.shields.io/badge/Android-8.0%2B%20%7C%20arm64-4B5563?style=flat-square" alt="支持 Android 8.0 及以上 arm64 设备" />
</p>
<p><a href="https://github.com/heikeyangle-code/pi-android/releases/latest"><strong>下载最新 APK</strong></a> · <a href="#安装">安装步骤</a> · <a href="#安卓原生硬件视频gpu-与浏览器引擎">原生硬件媒体 / GPU 引擎</a> · <a href="#常见问题">常见问题</a></p>
</div>

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/hero-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/hero-zh-light.webp" /><img src="docs/assets/hero-zh-light.webp" alt="Pi for Android 聊天主界面展示，包含 Markdown 表格、MathJax 数学公式、Mermaid 图表与代码高亮" width="100%" /></picture>

<p align="center"><img src="docs/assets/demo-chat-zh.gif" alt="Pi for Android 16 秒聊天流式输出演示，展示输入提问、思考计时、实时表格与公式渲染以及队列排队" width="460" /><br /><sub>16 秒实录演示：流式排版、离线公式与消息排队（<a href="docs/assets/demo-chat-zh.mp4">高清 MP4 版本</a>）。</sub></p>

<p align="center"><a href="#好看好读的聊天">我只想聊天</a> · <a href="#需要时让它动手">我想写代码</a> · <a href="#安卓原生硬件视频gpu-与浏览器引擎">我想剪视频 / 跑 GPU</a> · <a href="#给开发者">我想看架构</a></p>

## 定位与适用人群

- **只想好好聊天**：排版克制、不绑定厂商的原生聊天 App，支持离线公式图表、**系统分享直达聊天**（微信/相册/文件管理器一键把图片、视频、音频、PDF 或文字分享进来），历史对话纯本机 JSONL 保存。
- **需要它动手写代码与管文件**：内置免配置 Ubuntu 24.04 ARM64 Linux 环境与多标签 PTY 终端；全新重构的工作区支持 O(1) 极速浏览、UTF-8 / UTF-16 / GB18030 自动识别、字级 Diff，以及原生 **PDF / SVG / ZIP / HTML / ExoPlayer 音视频预览**。
- **想让 AI 在手机上剪视频、做代码动画或驱动真浏览器**：内置可选的**安卓原生硬件媒体、GPU 与浏览器引擎**，直接调用手机芯片硬编（**Jetpack Media3 1.11**）、**系统硬件 GPU WebView + VirtualDisplay**、**Android 13+ AGSL 着色器**、**MediaStore 相册**与**官方 Shizuku UserService**——默认全关，**0 Token 占用**。
- **遵循 Pi 极简设计哲学，完整兼容上游生态**：底层直调官方 `@earendil-works/pi-coding-agent` 1.7.0 SDK，克制不臃肿——**不内置**子代理、网络搜索等固定工作流；完整兼容上游 Pi 扩展、技能、主题、MCP 与 `~/.pi` 配置，需要什么能力，直接安装社区扩展或让 AI 在对话里自行帮你安装、编写。

## 好看、好读的聊天

离线渲染 Markdown、表格、MathJax 4 数学公式、Mermaid 12 流程图表和语法高亮代码，流式输出全程稳定不跳动。遇到长回答可进入独立划选工作台按段复制；AI 渲染出的视频与音频可直接在聊天卡片中点开内置 **ExoPlayer** 原生预览。

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f1-reading-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f1-reading-zh-light.webp" /><img src="docs/assets/f1-reading-zh-light.webp" alt="Pi for Android 离线富渲染界面：MathJax 数学公式、Mermaid 流程图、代码高亮与全屏划选复制工作台" width="100%" /></picture>

## 你的模型，你的对话

支持订阅账号 OAuth 直接登录、各家 API Key，以及任意自建 OpenAI / Anthropic / Gemini 兼容中转。新增自定义供应商**一键拉取上游模型列表**，完整保留上游 `reasoning_levels` / `thinkingLevelMap`（支持 `off` 到 `xhigh` / `max` 全 7 档思考深度），并提供可视化逐模型思考档位编辑与 `/tree` 会话分支树。

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f2-models-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f2-models-zh-light.webp" /><img src="docs/assets/f2-models-zh-light.webp" alt="模型与供应商管理、思考深度与上下文用量控制以及会话分支树界面" width="100%" /></picture>

## 需要时，让它动手

应用内置免配置的本地 Linux 环境（Ubuntu 24.04 ARM64、Node.js、Git、ripgrep、fd），选中手机里的项目目录后，模型可直接读文件、改代码、展示字级 Diff，你也能随时切进内置多标签 PTY 终端亲自操作。

全新重构的 **工作区与全能原生文件预览**：
- O(1) 极速目录浏览（不再逐个读取文件内容）、自动识别 UTF-8 / UTF-16 / GB18030 中文编码、超大文件分块流式加载，支持只读查找、自动换行与搜索命中行号直达高亮。
- 内置原生预览器：**PDF 多页矢量浏览**（`PdfRenderer`）、**SVG 缩放与明暗画布切换**（`AndroidSVG`）、**ZIP / JAR / APK 压缩包树形查看与一键解压**、**HTML 同源安全预览 + 源码切换**（`WebViewAssetLoader`），以及 **ExoPlayer 音视频播放**。
- 「本会话改动」收敛为按需弹出的底部面板与可折叠内联 Diff，进入子目录浏览清爽不遮挡。

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f3-coding-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f3-coding-zh-light.webp" /><img src="docs/assets/f3-coding-zh-light.webp" alt="编码回合工具卡片与字级 Diff、工作区文件浏览与多标签本地终端" width="100%" /></picture>

## 安卓原生硬件视频、GPU 与浏览器引擎

在手机上用传统 Linux 容器（`PRoot` + CPU 版 `FFmpeg` + 残血无头 Chromium）做视频剪辑、网页渲染或代码生成视频，通常会撞上几堵硬墙：纯 CPU 软编发热掉电慢如蜗牛、PRoot 里装无头浏览器动辄 300–600 MB 且必须 `--disable-gpu --no-sandbox` 导致 WebGL 退化成软件光栅、缺中文字体乱码、完全读不到系统相册，后台还随时被安卓 LMK 杀进程。

**Pi for Android 采用「Linux 容器 + 安卓原生硬件桥接」混合架构**：Linux 容器负责写代码、跑 Python/Node 脚本、准备数据与字幕，再通过本地安全桥接（`builtin:pi-android-bridge`）把视频编解码、GPU 着色器、真浏览器渲染与相册访问直接交给 **Android 原生芯片级硬件管线**完成。

### 这套引擎到底能干什么、能达到什么效果？

| 能力分组 | 暴露工具 | 实战能做什么 |
| :--- | :--- | :--- |
| **相册与素材库** | `media_library` | 直接检索并排序系统 `MediaStore` 相册与分组、单文件或 `sources[]` 批量查看音视频元信息/HDR/EXIF/XMP（支持写入 `.pi-doc.json` 跨工具清单）；通过 **Media3 `FrameExtractor`** 提取智能缩略图、关键帧、联系表与时间轴/节拍对齐拼条 `strip`（支持 `inlineImage` 直传多模态模型看图）；支持镜头切点检测、LUFS/BPM/节拍/音乐感知 VAD 分析；完整读写 UTF-8/中文 EXIF+XMP 或一键擦除 GPS 隐私；成片直接写回系统相册。 |
| **硬件视频剪辑** | `video_compose` | 基于 **Jetpack Media3 1.11 Transformer** 的真机硬件 Studio 剪辑：`.pi-doc.json` / 工程文件 + RFC 7396/6902 增量 `patch` + `@file.json` 引用、`dryRun`/`validate` 与精确时间线回读（`atMs` 绝对落点与 `attachToClip` 字幕跟片）、免整片渲染 `snapshot` 单帧预演与成片 `sampleFrames`/`verifyFrames` 质检、`quality` 档位（`draft` 540p 草稿）与 `targetSizeMb`、`prepareAssets` 规范化缓存、`beatSync` 卡点对齐、22 种双轨转场（`fade_color`、`durationFromMotion`）、单段 `fit`/`ramp`/`fade`/`shaderPreset`、分段变速曲线（`speedSegments`）、多轨画中画、像素级 `anchor`+`safeArea`+多段 `runs[]`+竖排中文/卡拉 OK 字幕、`.cube` 3D LUT / ACES / 自定义 GLSL、BGM 混音（2-Pass LUFS、`ambienceDuck` 闪避与伴随 `exportAudio` 母带导出）——全程 **SoC 硬件 H.264 / HEVC 编码**（自动竖屏与 HDR→SDR 色调映射，或无损高速 Remux）。 |
| **GPU 与网页渲染** | `web_browser`、`web_render`、`shader_render`<br>*(Pi 1.7.0 延迟加载)* | **持久硬件浏览器（`web_browser`）**：直接驱动手机硬件加速 Chromium WebView（1 CSS px = 1 像素视口），支持多会话、独立 `ProfileStore` 隔离 Cookie、异步 JS 执行、点击/输入/滚动、网络请求抓包、屏蔽广告与媒体提速、整页拼接长截图（可直传模型看图）以及原生 `PdfDocument` 可选文字矢量 PDF 导出。<br>**代码驱动视频（`web_render`）**：手机版 Remotion / Manim 工作流！内置 5 套离线影院模板（`title`/`chapter`/`lower_third`/`quote`/`credit`，含 5 套配色主题）或自定义 HTML/CSS/SVG/Canvas2D/Three.js/ECharts（默认 `dpr=1.0`、温热 WebView 复用、`items[]` 批量出图、`frames[]` 多帧与 `sampleFrames`），在 Activity 托管的 **GPU `VirtualDisplay`** 上逐帧精确渲染并直出恒定帧率高清 MP4。<br>**GPU 着色器渲染（`shader_render`）**：内置 8 套电影级预设（`grain`、`light_leak`、`vignette`、`bokeh`、`film_halation`、`bloom`、`chromatic_aberration`、`duotone`）× 8 种混合模式，支持全版本硬件 Media3 `inputVideo` 直通或 Android 13+ **AGSL `RuntimeShader`**（自动绑定 `uInput`/`inputImages`、GPU Canvas 文字叠层 `overlays[]`、`ImageDecoder` 支持 HEIF/AVIF/HDR），经零拷贝 **EGL → `MediaCodec`** 直出图卡或动效视频。 |
| **Shizuku 设备 Shell** | `android_shizuku` | 通过官方 **Shizuku AIDL `UserService`**（自动兼容 Sui）以 ADB（`uid=2000`）或 Root 身份直接执行完整系统 Shell 命令，OS 管道流式输出最高 4 MiB，并内置应用包名查询与 `getprop` 系统属性读取。 |

> **零 Token 开销与后台护航**：四组能力**默认全部关闭（0 Token 占用）**，不申请敏感权限；GPU/浏览器工具采用 Pi 1.7.0 延迟加载机制，平时不挤占系统提示词。长时硬件渲染会自动拉起前台服务与唤醒锁，在通知栏实时显示渲染进度条（支持 **Android 16 `Notification.ProgressStyle`**）并提供一键取消；渲染完成直接在聊天卡片内点开 **ExoPlayer** 播放验收。

### 对比传统「PRoot + 无头浏览器 + 软编 FFmpeg」方案

| 对比维度 | 传统 PRoot + 无头 Chromium + 软编 FFmpeg | Pi for Android 原生硬件桥接 + Linux 混合架构 |
| :--- | :--- | :--- |
| **视频剪辑与编码** | Linux `ffmpeg` 无法调用手机 MediaCodec 硬编，纯 CPU `libx264/x265` 叠加 `ptrace` 系统调用开销，发热掉电严重 | **Media3 1.11 Transformer 芯片级硬解硬编**：硬件解码 → OpenGL ES GPU 滤镜/LUT/叠层 → 硬件 H.264/HEVC 编码，全程 Surface 零拷贝 |
| **代码视频与网页渲染** | 需在 PRoot 内额外装 300–600 MB Chromium + 字体，被迫 `--no-sandbox --disable-gpu --disable-dev-shm-usage`，WebGL 退化为纯 CPU SwiftShader 慢且易崩 | 直接复用**系统原生 GPU WebView + `VirtualDisplay`**，零额外体积、原生支持 WebGL2/Canvas2D 硬件加速与系统全套中文/Emoji 字体 |
| **着色器与生成式画面** | 靠 Python/Pillow/ImageMagick 在 CPU 逐像素硬算 | **Android 13+ AGSL `RuntimeShader`** 直接跑在手机 GPU 上，配合 **EGL Surface Blitter** 直喂硬件 `MediaCodec` |
| **相册素材与视觉闭环** | 容器内与系统相册隔离，来回手动拷文件，无原生 EXIF 读取/去隐私，成片也没法在聊天里直接看 | 直连 `MediaStore` + `ExifInterface` + Media3 `FrameExtractor`（关键帧直接附给视觉模型看图）+ 聊天内 **ExoPlayer** 即点即播 |
| **后台防杀与稳定性** | PRoot 后台任务极易被安卓限频或 LMK 强杀，无头 Chrome 常残留僵尸进程吃光内存 | 前台服务 + WakeLock + 实时进度通知（含 **Android 16 `ProgressStyle`**）+ 一键取消 + 统一内存裁剪 |
| **生态上限（两全其美）** | 只有残缺 Linux，摸不到手机 GPU/硬编/相册 | **Linux + 安卓原生强强联合**：在 Linux 里跑 Python/Node/Git 生成数据、脚本、字幕或 Three.js 场景，再交给安卓硬件管线极速渲染成片 |

## 极简核心，完整兼容 Pi 生态

应用延续官方 Pi 的极简设计哲学：保持核心小巧干净，**不内置子代理、网络搜索等额外功能与固定工作流**，避免无关工具挤占上下文。由于底层直接运行官方 Pi SDK，100% 兼容上游扩展、技能、提示模板、MCP 服务器与 Code Mode——需要子代理、联网搜索或任何专属工作流时，安装上游社区扩展，或者直接让 AI 在聊天里帮你自动安装、现场编写即可。

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f4-ecosystem-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f4-ecosystem-zh-light.webp" /><img src="docs/assets/f4-ecosystem-zh-light.webp" alt="官方 Pi 扩展与技能管理界面以及 MCP 工具服务器与 Code Mode 编排视图" width="100%" /></picture>

## 把桌面终端扩展带到手机

桌面端 Pi 扩展常常会绘制字符界面的面板、进度条或状态栏。应用通过虚拟 TUI 将它们直接搬到手机屏幕上，保留官方桌面 80 列渲染下限（窄屏下丝滑横向滑动并带边缘渐隐，不把布局压扁截断），支持触控滚动、点击链接和快捷按键芯片。

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f6-virtual-tui-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f6-virtual-tui-zh-light.webp" /><img src="docs/assets/f6-virtual-tui-zh-light.webp" alt="移动端虚拟 TUI 字符面板与悬浮扩展状态组件" width="100%" /></picture>

## 方案对比

| 维度 | 云端聊天套壳 App | Termux + 命令行 pi | Pi for Android |
| :--- | :--- | :--- | :--- |
| 日常聊天与排版 | 原生界面，渲染能力视厂商而定 | 纯终端文字输出，依赖小字滚动 | 原生界面，离线渲染 MathJax 4、Mermaid 12 与代码 |
| 本地文件与命令行 | 通常仅支持上传附件，无本机执行环境 | 完整本地环境，需自行安装配置 | 内置 Linux 运行时、原生 PDF/SVG/ZIP/HTML/音视频预览与 PTY 终端 |
| 对话与模型自主权 | 账号与历史多托管于服务商云端 | 本机保存，模型自由配置 | 本机保存，OAuth / API Key / 一键拉取模型与 7 档思考深度映射 |
| 视频剪辑、GPU 与浏览器 | 仅限云端或不支持 | 软编 FFmpeg 慢发热、PRoot Chromium 易崩 | 原生 **Media3 1.11 硬编**、**GPU WebView**、**AGSL 着色器**、**MediaStore** 与 **Shizuku** |
| 桌面 Pi 扩展界面 | 不兼容 Pi 扩展生态 | 原生终端显示，触屏按键操作不便 | 虚拟 TUI 映射（80 列下限 + 横滑渐隐 + 快捷操作芯片） |

## 安装

系统要求：Android 8.0（API 26）及以上、64 位 ARM（`arm64-v8a`）设备（AGSL GPU 着色器需 Android 13+），不需要 Root，也不需要先装 Termux。

1. 前往 [GitHub Releases](https://github.com/heikeyangle-code/pi-android/releases/latest) 下载 `pi-android-*-sideload28-arm64.apk` 并安装。
2. 打开应用，首次启动会自动解包内置环境，稍等片刻即可进入聊天页。
3. 打开 **设置 → 模型与供应商**，使用 OAuth 登录、填写 API Key，或配置自定义中转后一键拉取模型列表，返回对话页即可开始聊天。
4. *（按需）* 想用硬件剪视频、GPU 渲染或浏览器自动化，可在 **设置 → 设备能力** 按需开启对应分组；想写代码则在顶栏选择项目文件夹。

版本选择说明：日常侧载安装直接选 **`sideload28`**（固定兼容安卓 10 及以上执行内置工具的策略，稳定性最好）；`modern36` 面向想实测较新系统目标版本行为的用户。后续可在设置页的「应用更新」里原地覆盖升级，不会清空历史对话和环境。

## 常见问题

<details>
<summary>1. 需要 Root 或懂 Linux 吗？</summary>

都不需要。日常聊天、系统分享发素材，甚至让 AI 用原生引擎剪视频、做动态图表视频，全程都可以用自然语言完成，不需要碰命令行；只有在你想让它改项目代码或跑测试时，才需要选一个项目目录。

</details>

<details>
<summary>2. 能从微信、相册或文件管理器直接分享图片/视频/文件给 Pi 吗？</summary>

可以。应用已注册为 Android 系统分享目标（`ACTION_SEND` / `ACTION_SEND_MULTIPLE`），并集成系统 `PickVisualMedia` 图片/视频选择器。图片会自动附带进多模态视觉对话，视频、音频、PDF 等文件会自动暂存到当前工作区，方便 AI 或原生媒体引擎立即处理。

</details>

<details>
<summary>3. 为什么没有内置网络搜索、子代理等功能？</summary>

应用遵循 Pi 的极简设计哲学，**不内置**子代理、网络搜索等额外功能与固定工作流，以保持核心克制、零冗余上下文。因为底层完整兼容官方 Pi 上游生态，需要联网搜索、子代理或其他任何扩展能力时，直接安装上游社区扩展 / 技能 / MCP，或者**直接在聊天里让 AI 自行帮你安装、编写即可**（需要访问动态网页时，也可按需开启内置的 `web_browser` 硬件浏览器）。

</details>

<details>
<summary>4. 对话存在哪里，会不会上传到作者服务器？</summary>

对话历史（JSONL 格式）、设置与凭据只保存在你手机的应用数据目录（对应 `~/.pi/agent/`）中，没有作者托管的后端服务器。消息只在你发送提问时直接发往你自己配置的模型接口或 MCP 服务器。

</details>

<details>
<summary>5. 安装和运行需要多少存储空间？</summary>

单个 APK 安装包约 150 MB（内含 Ubuntu 24.04 ARM64 基础系统、Node.js、Git、ripgrep、fd 与离线公式图表资源）。首次启动解包后，建议手机预留约 1 GB 可用空间以容纳运行时、依赖缓存及视频渲染输出。

</details>

<details>
<summary>6. 怎么升级才不会丢数据？</summary>

直接在应用内 **设置 → 应用更新** 检查并安装新版，或从 GitHub Releases 下载同变体（如 `sideload28`）的新版 APK 覆盖安装即可。发布包使用固定侧载签名，升级时仅按校验和更新变化的运行组件，不会删除你的对话、设置、工作区或容器里自己装的工具。

</details>

<details>
<summary>7. 和桌面版 Pi 配置互通吗？</summary>

互通。应用直接调用官方 `@earendil-works/pi-coding-agent` 1.7.0 SDK，配置目录结构（`~/.pi/agent/` 与项目级 `.pi/`）、`models.json`（含 `thinkingLevelMap`）、主题 JSON、会话 JSONL、技能与扩展格式与桌面端保持一致。

</details>

<details>
<summary>8. 三种运行时（PRoot、Proroot、TAWCROOT）怎么选？</summary>

默认使用 **PRoot**，机型与系统兼容性最稳，大多数人无需改动。Proroot（闭源二进制）与 TAWCROOT（开源单进程 seccomp 方案，随 CI 从源码编译）属于实验性选项，用于探索更低的系统调用开销；切换前应用会自动跑探针检测，不通过时自动回退到 PRoot。详情见 [docs/runtime-engines.md](docs/runtime-engines.md)。

</details>

<details>
<summary>9. 原生设备与媒体能力安全吗，会多消耗 Token 吗？</summary>

四组原生能力（**相册与素材库**、**硬件视频剪辑**、**GPU 与网页渲染**、**Shizuku 设备 Shell**）默认全部关闭，关闭时不会把任何工具定义塞进上下文（0 Token 开销），且每组均支持「仅本会话临时暂停」。所有调用均走仅本机可达的 `127.0.0.1` 回环端口，使用每会话随机 256-bit Bearer Token 鉴权并写入预写式 JSONL 审计日志。

</details>

<details>
<summary>10. 和官方 Pi 是什么关系？</summary>

本项目是由社区开发者独立维护的第三方 Android 客户端，通过官方发布的 `@earendil-works/pi-coding-agent` SDK 驱动核心能力，与官方 Pi 团队无隶属或背书关系。

</details>

<details>
<summary>11. 为什么不在 Google Play 上架？</summary>

默认推荐的 `sideload28` 版本为了在 Android 10 及以上稳定执行解包后的本地 Linux 运行时，将 `targetSdk` 固定为 28，这不符合 Google Play 的上架要求；同时仓库使用公开的固定侧载签名以便无缝覆盖升级。`modern36` 分支正在持续探索 `targetSdk 36` 下的兼容路径。

</details>

## 数据、权限与风险提示

- **数据流向**：应用不含遥测统计与第三方广告 SDK。除你主动配置的模型供应商、MCP 服务器、显式指示浏览器访问的网页及手动触发的 GitHub 更新检查外，不向其他地址发送数据。
- **核心权限说明**：`INTERNET` 用于访问模型接口；前台服务（`specialUse`）、唤醒锁与通知权限用于在熄屏/后台时保持长回合与硬件视频渲染不中断并展示进度；`MANAGE_EXTERNAL_STORAGE`（所有文件访问）仅在你主动选择手机真实目录作为代码工作区时申请；`usesCleartextTraffic` 用于本地回环服务及 Markdown 中的 `http://` 图片资源。
- **可选原生能力权限与风险**：
  - **相册与素材库**：仅在你主动点击授权时申请 `READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO` / `READ_MEDIA_AUDIO`（支持 Android 14+ 部分照片选择 `READ_MEDIA_VISUAL_USER_SELECTED`，Android 12 及以下使用 `READ_EXTERNAL_STORAGE`）。
  - **硬件视频剪辑**与 **GPU 与网页渲染**：直接操作工作区文件并调用安卓硬件编解码/WebView，无需额外运行时敏感权限。
  - **Shizuku 设备 Shell**：仅在你自行安装、启动并手动授权 Shizuku 后生效。开启后模型可通过 Shizuku `UserService` 以 ADB（`uid=2000`）或 Root 身份执行系统命令，存在提示词注入或误操作风险，请仅在明确需要时开启并在用完后随时暂停。

## 给开发者

<details>
<summary>展开架构图、技术文档、CI 门禁、源码构建与素材生成命令</summary>

### 架构概览

```mermaid
flowchart TB
    A["Android 原生界面（Kotlin · Jetpack Compose）"]
    B["离线渲染管线（GFM · MathJax 4 · Mermaid 12）· 虚拟 TUI · PTY 终端 · 原生预览（PDF/SVG/ZIP/ExoPlayer）"]
    C["强类型 JSONL 帧协议（seq · epoch · backpressure）"]
    D["Node.js SDK 宿主（host.bundle.mjs + builtin:pi-android-bridge）"]
    E["官方 @earendil-works/pi-coding-agent 1.7.0 SDK"]
    F["容器运行时（PRoot · Proroot · TAWCROOT）+ Ubuntu 24.04 ARM64 / Node 24"]
    G["Android 原生硬件桥接（127.0.0.1 · Bearer Token · 审计日志）\nMedia3 1.11 Transformer · AGSL/EGL MediaCodec · GPU WebView VirtualDisplay · MediaStore · Shizuku UserService"]

    A --> B --> C <--> D --> E
    D --> F
    D <--> G
```

- **核心文档**：[架构设计](docs/sdk-host/architecture.md) · [通信协议](docs/sdk-host/protocol.md) · [SDK 升级指南](docs/sdk-host/upgrading.md) · [运行时引擎说明](docs/runtime-engines.md) · [工程规范 AGENTS.md](AGENTS.md)
- **自动化验证与冷启动守卫**：GitHub Actions 每次推送运行 6 项流水线（`tawcroot` NDK 构建、`SDK Host` 契约与运行态测试含冷启动 `import-audit`、`Static safety guards` 含冷启动守卫与双语校验、`JVM unit tests`、`APK modern36`、`APK sideload28`）。

### 从源码构建

```bash
git clone https://github.com/heikeyangle-code/pi-android.git
cd pi-android

# 1. 运行 SDK 宿主契约、运行态测试与静态守卫
node tools/sdk-host/contract.mjs
node tools/sdk-host/test.mjs
node tools/check-startup-perf.mjs
./gradlew :protocol:test :app:testDebugUnitTest

# 2. 拉取内置运行时分包并编译 Release APK
node tools/fetch-runtime.mjs
./gradlew :app:assembleRelease
```

### README 图片与演示视频重新生成

本仓库 README 中的全部静态图（WebP）、演示动图（GIF）和视频（MP4）均由代码驱动生成，使用仓库内置字体与离线 MathJax 4 / Mermaid 12 引擎：

```bash
# 需要本机已安装 Python 3、Playwright、Chromium、ffmpeg 与 cwebp
python3 tools/readme-assets/render.py
```

脚本源码位于 [tools/readme-assets/](tools/readme-assets/)，输出目录为 [docs/assets/](docs/assets/)。

</details>

## 社区与反馈

- 遇到问题或提交功能建议，请前往 [GitHub Issues](https://github.com/heikeyangle-code/pi-android/issues)。
- 获取最新安装包与更新日志，请关注 [GitHub Releases](https://github.com/heikeyangle-code/pi-android/releases)。

## 参与贡献

欢迎提交 Issue 与 Pull Request。改动代码前请先阅读 [AGENTS.md](AGENTS.md) 了解冷启动性能守卫、渲染约束与双语规范；若修改了 `app/src/main/assets/guest/sdk-host/` 或 `app/src/main/assets/pi-extensions/pi-android-bridge/` 下的文件，提交前请运行 `node tools/sdk-host/build-bundle.mjs` 重新打包，并确保静态守卫与测试通过。

## 许可证与致谢

本项目采用 [MIT 许可证](LICENSE) 开源。安装包内随附的第三方组件按各自上游许可证分发，完整清单与许可证全文可在应用内 **设置 → 开源许可** 或仓库目录 [app/src/main/assets/licenses/](app/src/main/assets/licenses/) 中查阅。

致谢以下开源与上游项目：

- **[@earendil-works/pi-coding-agent](https://www.npmjs.com/package/@earendil-works/pi-coding-agent)**：提供核心 Agent 会话、工具、扩展与 MCP 运行时能力。
- **[AndroidX Jetpack Media3](https://developer.android.com/media/media3)** 与 **[AndroidX WebKit](https://developer.android.com/jetpack/androidx/releases/webkit)**：提供硬件视频剪辑（`Transformer`）、GPU 特效（`Effect`）、音视频播放（`ExoPlayer`）、帧/元数据检测（`Inspector`）、`ProfileStore` 与 `WebViewAssetLoader`。
- **[Termux](https://github.com/termux)**：提供 `terminal-emulator`、`terminal-view`、`proot` 与 `libandroid-shmem`。
- **[proroot](https://github.com/coderredlab/proroot)**：提供可选的实验性容器运行时（专有组件，未修改原样分发，条款见 `proroot-license.txt`）。
- **[wmww/tawc](https://github.com/wmww/tawc)**：提供实验性单进程 `seccomp` 容器后端 `tawcroot`（MIT）。
- **离线富渲染引擎**：[Mermaid](https://github.com/mermaid-js/mermaid) 与 [MathJax](https://github.com/mathjax/MathJax) 提供图表与数学公式矢量渲染。
- **Android 渲染与系统库**：[JetBrains Markdown](https://github.com/JetBrains/markdown)、[AndroidSVG](https://bigbadaboom.github.io/androidsvg/)、[jsoup](https://jsoup.org/)、[SnakeYAML](https://bitbucket.org/snakeyaml/snakeyaml) 与 [Shizuku API](https://github.com/RikkaApps/Shizuku-API)。
- **随包字体**：IBM Plex Sans SC、JetBrains Mono、Geist Mono、Source Han Serif CN、LXGW WenKai。
