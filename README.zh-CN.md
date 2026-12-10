<p align="right"><strong>简体中文</strong> · <a href="README.md">English</a></p>

<div align="center">
<h1>Pi for Android</h1>
<p><strong>装在口袋里的全能 AI 工作站</strong>：零模糊 120Hz 优雅阅读 · Ubuntu + 原生 Termux 双系统 · 4 层零拷贝芯片级硬件视频 / HyperFrames 创作引擎</p>
<p><sub>基于官方 Pi SDK（<code>@earendil-works/pi-coding-agent</code> 1.9.0）构建的第三方 Android 客户端，非官方出品。</sub></p>
<p>
<a href="https://github.com/heikeyangle-code/pi-android/releases/latest"><img src="https://img.shields.io/github/v/release/heikeyangle-code/pi-android?label=%E6%9C%80%E6%96%B0%E7%89%88%E6%9C%AC&style=flat-square" alt="最新版本" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/releases"><img src="https://img.shields.io/github/downloads/heikeyangle-code/pi-android/total?label=%E4%B8%8B%E8%BD%BD%E9%87%8F&style=flat-square" alt="总下载量" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/heikeyangle-code/pi-android/ci.yml?branch=main&label=CI&style=flat-square" alt="CI 状态" /></a>
<a href="https://github.com/heikeyangle-code/pi-android/stargazers"><img src="https://img.shields.io/github/stars/heikeyangle-code/pi-android?label=Stars&style=flat-square" alt="GitHub Stars" /></a>
<a href="#社区与-qq-交流群"><img src="https://img.shields.io/badge/QQ%E4%BA%A4%E6%B5%81%E7%BE%A4-1136663743-12B7F5?style=flat-square&logo=tencentqq&logoColor=white" alt="QQ 交流群 1136663743" /></a>
<a href="LICENSE"><img src="https://img.shields.io/github/license/heikeyangle-code/pi-android?label=%E8%AE%B8%E5%8F%AF%E8%AF%81&style=flat-square" alt="MIT 许可证" /></a>
<img src="https://img.shields.io/badge/Pi%20SDK-1.9.0-6366F1?style=flat-square" alt="Pi SDK 1.9.0" />
<img src="https://img.shields.io/badge/Android-8.0%2B%20%7C%20arm64-4B5563?style=flat-square" alt="支持 Android 8.0 及以上 arm64 设备" />
</p>
<p>
<a href="https://github.com/heikeyangle-code/pi-android/releases/latest"><strong>下载最新 APK</strong></a> ·
<a href="#双系统架构ubuntu-2404--原生零开销-termux">Ubuntu + Termux 双系统</a> ·
<a href="#4-层零拷贝硬件媒体引擎pimedia-与-456-个离线-hyperframes">硬件视频 / HyperFrames 引擎</a> ·
<a href="#安装与版本选择必读">安装与版本选择</a> ·
<a href="#社区与-qq-交流群">加入 QQ 群（1136663743）</a>
</p>
</div>

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/hero-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/hero-zh-light.webp" /><img src="docs/assets/hero-zh-light.webp" alt="Pi for Android 聊天主界面展示，包含 Markdown 表格、MathJax 数学公式、Mermaid 图表与代码高亮" width="100%" /></picture>

<p align="center"><img src="docs/assets/demo-chat-zh.gif" alt="Pi for Android 16 秒聊天流式输出演示，展示输入提问、思考计时、实时表格与公式渲染以及队列排队" width="460" /><br /><sub>16 秒实录演示：流式排版、离线公式与消息排队（<a href="docs/assets/demo-chat-zh.mp4">高清 MP4 版本</a>）。</sub></p>

<p align="center">
<a href="#离线富文本阅读模型自由与全能工作区">优雅聊天 & 写代码</a> ·
<a href="#双系统架构ubuntu-2404--原生零开销-termux">Ubuntu + Termux 双系统</a> ·
<a href="#4-层零拷贝硬件媒体引擎pimedia-与-456-个离线-hyperframes">剪视频 & 代码动画</a> ·
<a href="#oklab-感知主题工坊与零模糊-120hz-陶瓷界面">OKLab 质感主题</a> ·
<a href="#给开发者">架构与源码</a>
</p>

---

## 为什么选择 Pi for Android？

大多数手机 AI 客户端只能做两件事之一：要么是只能发文字的「云端聊天套壳」，要么是在狭窄终端里手敲命令、靠纯 CPU 软编发热掉电的「折腾党工具」。

**Pi for Android 把原生移动端美学、真机 Linux 双系统与手机芯片级硬件管线融进了同一个 App：**

- **双系统架构（Ubuntu 24.04 + 原生 Termux）**：既开箱内置完整的 **Ubuntu 24.04 ARM64**（支持 `PRoot` / `Proroot` / `TAWCROOT` / Root `Chroot` 四引擎），又可选一键启用**内置原生 Bionic Termux 第二系统**——零容器系统调用翻译开销，原生内核直跑，双系统目录与包管理完全隔离，同时无缝共享 `/sdcard` 与安卓原生硬件桥接。*（注：内置 Termux 第二系统仅支持 `sideload28` / `targetSdk ≤ 28` 安装包，详见下文。）*
- **4 层零拷贝硬件媒体引擎 + 456 个离线 HyperFrames**：基于 **Jetpack Media3 1.11** 与 **Zero-Copy WebView OES** 的真机硬件 Studio 引擎（`studio` + `pimedia` CLI），从无损 GOP 直通剪辑、单通道 GPU 调色/转场、RenderNode 字幕/Lottie，到 HTML/CSS/SVG/Three.js/WebGL 代码驱动视频，自带 **456 个离线组件/模板/示例 + 19 个离线音效**，全程芯片硬编，默认关闭 **0 Token 占用**。
- **OKLab 感知主题工坊 & 零模糊 120Hz 陶瓷界面**：告别粗糙的深色强行压暗——在 OKHSL / OKLab 感知色彩空间内重建明暗层级并自动保障 WCAG AA+ 对比度，内置 **12 套双模大师主题（24 套明暗配色）** 并 100% 兼容桌面 Pi Theme JSON；全面移除重负载实时 GPU 模糊，配合 **AndroidX Navigation 3** 双页预测返回手势，全程稳跑 120Hz。
- **官方 Pi 1.9.0 极简内核，完整生态互通**：直调 `@earendil-works/pi-coding-agent` 1.9.0 SDK，克制不臃肿——**不内置**强绑定子代理或自带搜索，100% 兼容上游扩展、技能、主题、MCP 与 `~/.pi` 配置；需要什么能力，直接装社区包或让 AI 在聊天里现场帮你写。

---

## 双系统架构：Ubuntu 24.04 + 原生零开销 Termux

一台手机、两种完整 Linux 运行哲学，在设置中一键切换，互不污染：

| 对比维度 | Ubuntu 24.04 容器系统（默认开箱即用） | 内置 Termux 第二系统（可选一键部署） |
| :--- | :--- | :--- |
| **底层运行机制** | `ubuntu-base 24.04.3 arm64`（`glibc`），经由容器引擎运行 | Android 原生 **Bionic** 二进制，经 **16 字节精准原地 ELF 重定位**（`com.termux/files` → `app.pi/files/tmx`）由内核直接执行 |
| **运行时引擎** | 4 种可选：`PRoot`（默认兼容）、`Proroot`、开源单进程 seccomp `TAWCROOT`、Root `Chroot` | **零容器转换、零 `ptrace` 拦截开销**，原生接近裸机性能 |
| **包管理与生态** | 标准 Ubuntu `apt` / `glibc`（通用 Linux 预编译工具、Python wheel、Node 生态兼容性极佳） | Termux `pkg` / `apt`（内置自动重定位钩子，支持官方与镜像源双通道极速预构建包部署） |
| **数据隔离与互通** | 独立 `$HOME/.pi/agent` 与 `$HOME/projects` | 独立 `$HOME/.pi/agent` 与 `$HOME/projects`；与 Ubuntu 一样直接共享 `/sdcard`、`pimedia` CLI 及全套安卓硬件桥接 |
| **所需安装包版本** | **`sideload28`** 与 **`modern36`** 均支持 | **⚠️ 仅限 `sideload28`（`targetSdk = 28`）构建** |

> [!IMPORTANT]
> **双系统版本兼容性说明（请务必留意）**
>
> 由于 Android 10+（API 29+）系统强制启用 W^X 安全策略（SELinux 禁止 `untrusted_app` 直接 `execve()` 执行应用私有目录中的二进制文件），**内置原生 Termux 第二系统仅在 `targetSdk ≤ 28` 的构建（即 `pi-android-*-sideload28-arm64.apk`）且为 `arm64-v8a` 设备上可用**（与上游 Termux 原理一致）。
>
> 如果你安装的是 `modern36`（`targetSdk = 36`）版本，仍可正常使用内置 Ubuntu 24.04 容器与全部原生媒体/GPU 功能，但**无法启用内置 Termux 第二系统**。想体验完整双系统，请直接下载 **`sideload28`** 安装包。

---

## 4 层零拷贝硬件媒体引擎、`pimedia` 与 456 个离线 HyperFrames

在手机上用传统 `PRoot + CPU FFmpeg + 残血无头 Chromium` 做视频或代码动画，往往意味着慢、烫、爆内存、WebGL 退化且读不到系统相册。**Pi for Android 把整个创作流水线直接接上了手机 SoC 硬件管线：**

```mermaid
flowchart LR
    U["Linux / Termux 写脚本与数据\n(Python · Node · pimedia CLI · 456 离线 HyperFrames)"]
    B["本地安全桥接\n127.0.0.1 · 256-bit Bearer · 审计日志"]
    T0["Tier 0 · 智能无损直通\nSmart GOP Passthrough"]
    T1["Tier 1 · 单通道 GPU 矩阵\nMedia3 调色 / 3D LUT / 转场 / 静态 HTML 纹理提升"]
    T2["Tier 2 · 无 VSYNC 合成\nRenderNode 字幕 / 排版 / Lottie"]
    T3["Tier 3 · 零拷贝 WebView OES\nHTML/CSS/SVG/Three.js/WebGL 多实例硬件并行渲染"]
    OUT["SoC 硬编 H.264 / HEVC MP4\n+ 聊天内 ExoPlayer 即点即播 + 一键存相册"]

    U <--> B
    B --> T0 & T1 & T2 & T3 --> OUT
```

### 4 个精炼原生工具 × 4 组按需开启能力

| 能力分组 | 工具名称 | 实战能力一览 |
| :--- | :--- | :--- |
| **相册与素材库** | `media_library`<br>*(直接加载)* | 按时长/分辨率/日期 SQL 检索系统 `MediaStore` 相册与分组；批量解析音视频元信息/HDR/EXIF/XMP；完整读写 UTF-8 中文 EXIF+XMP 或一键清除 GPS 隐私；通过 **Media3 `FrameExtractor`** 抽关键帧、联系表、时间轴拼条（支持 `inlineImage` 直喂视觉模型看图）；支持镜头切点检测、GPU 画面异常扫描、**BS.1770-5** 响度/BPM/节拍/VAD 音频分析与成片一键写入相册。 |
| **硬件创作工坊** | `studio`<br>*(直接加载)* | **4 层零拷贝 Media3 1.11 硬件引擎**（`check` / `still` / `preview` / `render` / `pdf` / `cache_clear`）：自动路由无损 GOP 直通 → GPU 调色/转场/LUT（静态 HTML 自动提升为常驻 GPU 纹理，零逐帧重绘）→ RenderNode 高精度中文字幕与 Lottie → Zero-Copy WebView OES 硬件合成 **HyperFrames**（HTML/CSS/SVG/Canvas2D/Three.js/ECharts）；支持多硬件编码器并发调度、内容寻址分段缓存与渲染管线内 `verifyFrames` 自动视觉质检。 |
| **硬件无头浏览器** | `web_browser`<br>*(延迟加载)* | 驱动系统硬件加速 Chromium WebView（多会话、独立 `ProfileStore` Cookie 隔离）：支持异步 JS `eval`、点击/输入/滚动、正文提取、网络抓包、整页拼接长截图（可直传模型看图）与原生 `PdfDocument` 矢量 PDF 导出。 |
| **Shizuku 设备 Shell** | `android_shizuku`<br>*(直接加载)* | 接入官方 **Shizuku AIDL `UserService`**（兼容 Sui），以 ADB（`uid=2000`）或 Root 身份直接执行完整安卓 Shell 命令、流式管道输出（最高 4 MiB）、查询应用包名与 `getprop` 系统属性。 |

### 内置 `pimedia` CLI & 离线创意资产库（Ubuntu 与 Termux 双系统通用）

开启媒体能力后，AI 与终端在 **Ubuntu 和 Termux** 中均可直接调用 `PATH` 上的 `pimedia` 命令，无需联网下载庞大素材库：
- **`pimedia catalog` / `pimedia add`**：即时检索并安装随包内置的 **456 个离线 HyperFrames 组件、动画块与范例**（仅 1.1 MB 高压缩包，零额外体积焦虑）。
- **`pimedia themes`**：一键套用精心调校的动态视频主题配色与排版规范。
- **`pimedia sfx`**：开箱即用的 **19 个离线高质量音效 MP3**（转场、提示、节拍、氛围），随时配音卡点。
- **5 套内置媒体技能**：仅在开启媒体能力时通过 `resources_discover` 按需注入，不浪费任何无关 Token。

> **零 Token 开销 & 后台护航**：四组能力**默认全关（0 Token 占用）**，支持「仅本会话临时暂停」。长时渲染自动拉起前台服务与唤醒锁，通知栏实时展示渲染进度（支持 **Android 16 `Notification.ProgressStyle`**）并可一键取消；成片直接内嵌聊天卡片，点开内置 **ExoPlayer** 原生验收。

---

## OKLab 感知主题工坊与零模糊 120Hz 陶瓷界面

好用的工具，每天盯着看也要足够赏心悦目：

- **OKHSL / OKLab 感知色彩引擎**：彻底摒弃简单粗暴的 RGB 乘法压暗，基于感知亮度曲线构建表面层级——深色主题忠实保留原作的通透质感而不发灰发闷，浅色主题温润如纸；在任意色相（`0°–360°`）与氛围（`极简 Minimal` / `均衡 Balanced` / `鲜活 Vibrant`）下自动校验并保障 **WCAG AA+ 可读对比度**。
- **12 套精选大师双模预设（共 24 套明暗主题）**：涵盖 *Claude 暖陶、Solarized 青石、Vesper 薄荷黑、Kanagawa 浮世绘、Everforest 暮林、Rosé Pine 暮松、Catppuccin 丝绒、Tokyo Night、Nord 极地冰、Gruvbox 复古、Flexoki 宣纸、极简石墨（OLED Mono）*，同时 100% 兼容导入/导出桌面端 **Pi Theme JSON**。
- **零模糊 120Hz 雕塑陶瓷 UI & Navigation 3**：全面清理高耗电实时 GPU 高斯模糊，改用高精度 7 段 smoothstep 边缘渐隐、一体式悬浮输入条、层级化 Steer / Follow-up 排队托盘，并接入 **AndroidX Navigation 3** 双页预测返回手势——旗舰机与中端机同样丝滑跟手。

---

## 离线富文本阅读、模型自由与全能工作区

### 好看、好读的离线富文本体验
离线渲染 Markdown、表格、**MathJax 4** 数学公式、**Mermaid 12** 流程图表与语法高亮代码，流式输出稳如磐石不跳动；支持 **Android 系统分享直达聊天**（从微信、相册或文件管理器一键发图/视频/音频/PDF 给 AI）；长回答可一键打开独立 **Copy Studio 划选工作台**按段复制。

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f1-reading-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f1-reading-zh-light.webp" /><img src="docs/assets/f1-reading-zh-light.webp" alt="Pi for Android 离线富渲染界面：MathJax 数学公式、Mermaid 流程图、代码高亮与全屏划选复制工作台" width="100%" /></picture>

### 你的模型，你的历史（升级至 Pi SDK 1.9.0）
支持订阅账号 OAuth 直接登录（展示账户 `signedInLabel` 标识）、API Key，以及任意自建 OpenAI / Anthropic / Gemini（含最新 **`google-interactions`** API）兼容中转；一键 **Fetch Models** 保留上游 `reasoning_levels` / `thinkingLevelMap`（支持 `off` 到 `xhigh` / `max` 全 7 档思考深度），新版支持 **模型 `label` / `rank` 智能排序与检索**、`/tree` 会话分支树与纯本机 JSONL 存档。

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f2-models-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f2-models-zh-light.webp" /><img src="docs/assets/f2-models-zh-light.webp" alt="模型与供应商管理、思考深度与上下文用量控制以及会话分支树界面" width="100%" /></picture>

### 需要时，直接让它动手写代码与管文件
选中手机项目目录即可让 AI 读写文件、展示字级内联 Diff，随时切进内置**多标签 PTY 终端**（Ubuntu 或 Termux 双系统通用）亲自操作。工作区支持 O(1) 极速目录浏览、UTF-8 / UTF-16 / GB18030 自动编码识别、超大文件流式分块阅读，并内置原生 **PDF / SVG / ZIP·JAR·APK / HTML / ExoPlayer 音视频预览器**与按需弹出的「本会话改动」抽屉。

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f3-coding-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f3-coding-zh-light.webp" /><img src="docs/assets/f3-coding-zh-light.webp" alt="编码回合工具卡片与字级 Diff、工作区文件浏览与多标签本地终端" width="100%" /></picture>

---

## 极简核心，完整兼容 Pi 生态与虚拟 TUI

底层直接运行官方 `@earendil-works/pi-coding-agent` 1.9.0 SDK：不强加冗余默认工作流，100% 兼容上游扩展、技能、提示模板、主题、快捷键配置、MCP 服务器与 Code Mode。桌面端 Pi 扩展绘制的字符面板与状态栏会通过**移动虚拟 TUI** 无损映射到手机屏幕（保留 80 列桌面布局下限 + 边缘渐隐横向滑动 + 触控链接与快捷按键芯片）。

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f4-ecosystem-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f4-ecosystem-zh-light.webp" /><img src="docs/assets/f4-ecosystem-zh-light.webp" alt="官方 Pi 扩展与技能管理界面以及 MCP 工具服务器与 Code Mode 编排视图" width="100%" /></picture>

<picture><source media="(prefers-color-scheme: dark)" srcset="docs/assets/f6-virtual-tui-zh-dark.webp" /><source media="(prefers-color-scheme: light)" srcset="docs/assets/f6-virtual-tui-zh-light.webp" /><img src="docs/assets/f6-virtual-tui-zh-light.webp" alt="移动端虚拟 TUI 字符面板与悬浮扩展状态组件" width="100%" /></picture>

---

## 方案对比

| 维度 | 云端聊天套壳 App | Termux + 命令行 pi | Pi for Android |
| :--- | :--- | :--- | :--- |
| **聊天阅读与审美** | 渲染能力参差不齐，主题单一 | 纯终端小字滚动 | 零模糊 120Hz 陶瓷 UI + OKLab 24 套大师主题 + 离线 MathJax 4 / Mermaid 12 |
| **本地 Linux 环境** | 无本机运行环境 | 仅 Bionic Termux，需手动折腾 | **Ubuntu 24.04（4 引擎）+ 原生零开销 Termux 双系统** + 多标签 PTY + 全格式原生文件预览 |
| **模型与数据自主权** | 账号和记录多在云端 | 本机保存，纯配置文件管理 | 纯本机 JSONL；OAuth / API Key / 一键拉取模型 / 7 档思考深度 / `/tree` 分支 |
| **视频、动画与 GPU** | 云端受限或不支持 | 软编 FFmpeg 慢发热、PRoot Chrome 易崩 | **4 层零拷贝 Media3 1.11** + **456 个离线 HyperFrames** + **`pimedia` CLI** + **硬件 WebView** + **Shizuku** |
| **桌面 Pi 扩展界面** | 不兼容 | 原生终端显示，手机操作不便 | 虚拟 TUI 投影（80 列下限 + 丝滑横滑 + 快捷动作芯片） |

---

## 安装与版本选择（必读）

**系统要求**：Android 8.0（API 26）及以上、`arm64-v8a` 64 位设备。**无需 Root，无需提前安装 Termux。**

### 应该下载哪个 APK？

| 安装包变体 | `targetSdk` | Ubuntu 24.04 容器 | 内置原生 Termux 第二系统（双系统） | 硬件媒体 / Studio / 浏览器 | 推荐人群 |
| :--- | :---: | :---: | :---: | :---: | :--- |
| **`pi-android-*-sideload28-arm64.apk`** | **28** | ✅ 支持 | **✅ 完整支持（零容器原生执行）** | ✅ 支持 | **🌟 强烈推荐：绝大多数侧载用户 & 双系统用户首选** |
| **`pi-android-*-modern36-arm64.apk`** | 36 | ✅ 支持 | ❌ **不支持**（受 Android 10+ W^X 限制） | ✅ 支持 | 仅需测试 `targetSdk 36` 新系统权限/行为、且不需要内置 Termux 的用户 |

### 快速上手

1. 前往 [GitHub Releases](https://github.com/heikeyangle-code/pi-android/releases/latest) 下载 **`pi-android-*-sideload28-arm64.apk`** 并安装。
2. 首次打开稍等片刻，应用会自动解包内置运行时。
3. 前往 **设置 → 模型与供应商**，通过 OAuth 登录、填写 API Key 或一键拉取自建中转模型列表即可开始聊天。
4. *（按需进阶）*
   - 想切换或部署**内置 Termux 第二系统**：进入 **设置 → 运行时与双系统**（需 `sideload28` 安装包）。
   - 想用 **4 层硬件剪辑 / HyperFrames 代码视频 / 硬件浏览器 / Shizuku**：进入 **设置 → 设备能力** 按需开启。
   - 后续升级直接在应用内 **设置 → 应用更新** 原地覆盖安装，不会清除对话、主题和已装工具。

---

## 社区与 QQ 交流群

欢迎加入 **Pi for Android 官方用户交流群**，一起反馈 Bug、交流双系统玩法、分享 OKLab 主题配色、HyperFrames 视频模板与自定义 Pi 扩展！

<div align="center">

| 交流群名称 | QQ 群号（直接复制搜索加入） | 讨论内容 |
| :---: | :---: | :--- |
| **pi** | **`1136663743`** | 新版抢先体验 · 双系统 / 侧载答疑 · 主题/扩展分享 · 视频创作玩法 |

</div>

- **QQ 群号**：`1136663743`（群名：`pi`，手机 QQ 搜索群号即可加入）
- **问题反馈与功能建议**：[GitHub Issues](https://github.com/heikeyangle-code/pi-android/issues)
- **历史版本与更新日志**：[GitHub Releases](https://github.com/heikeyangle-code/pi-android/releases)

---

## 常见问题

<details>
<summary>1. 为什么我的应用里提示「无法启用内置 Termux 第二系统」？</summary>

请检查你安装的是不是 `modern36`（`targetSdk = 36`）版本。Android 10+ 系统对 `targetSdk ≥ 29` 的应用启用了 W^X 限制，禁止直接执行应用私有目录中的 ELF 二进制。**双系统中的内置原生 Termux 仅支持 `sideload28`（`targetSdk = 28`）构建**（且设备需为 `arm64-v8a`）。如需使用双系统，请前往 Releases 下载安装 `sideload28` 版本。

</details>

<details>
<summary>2. 需要 Root 或懂 Linux 命令行才能用吗？</summary>

都不需要。日常聊天、系统分享素材、甚至让 AI 用 `studio` 和 456 个离线 HyperFrames 帮你剪视频/做动效，全程用自然语言即可完成；只有在你想让它改项目代码或折腾开发环境时，才需要选项目目录或打开终端。

</details>

<details>
<summary>3. Ubuntu 和内置 Termux 双系统会互相覆盖文件吗？</summary>

不会。两套系统在根目录、环境变量、包管理器（`apt`/glibc vs `pkg`/Bionic）以及用户工作目录（各自独立的 `~/.pi/agent` 与 `~/projects`）上严格隔离，但同时共享手机 `/sdcard`、内置 `pimedia` CLI 以及全套安卓原生硬件桥接能力。

</details>

<details>
<summary>4. 为什么没有内置网络搜索、子代理等功能？</summary>

应用遵循 Pi 的极简哲学：**不内置**强绑定子代理或默认搜索工作流，避免无关工具白白挤占上下文 Token。由于 100% 兼容上游 `@earendil-works/pi-coding-agent` 1.9.0 生态，需要任何功能时直接装上游扩展 / 技能 / MCP，或者直接在聊天里让 AI 帮你装、帮你写即可；需要浏览动态网页时也可按需开启内置的 `web_browser` 硬件浏览器。

</details>

<details>
<summary>5. 对话与凭据安全吗？开启原生设备能力会多耗 Token 吗？</summary>

会话历史（JSONL）、设置与凭据均仅保存在手机本机，无开发者后端、无广告与遥测 SDK。四组原生设备能力默认全关（**0 Token 占用**），仅在开启后通过仅本机可达的 `127.0.0.1` 回环端口 + 每会话 256-bit Bearer Token 通信，并写入预写式 JSONL 审计日志，随时可按会话一键暂停。

</details>

<details>
<summary>6. 安装包多大？升级会丢数据吗？</summary>

单个 APK 约 155 MB（内含 Ubuntu 24.04 ARM64 基础系统、Node.js、Git、ripgrep、fd、离线公式/图表引擎与 456 个离线 HyperFrames/SFX 资源包）。首次解包后建议预留约 1 GB 空间（若再启用内置 Termux 第二系统建议额外预留约 1 GB）。使用应用内 **设置 → 应用更新** 或覆盖安装同变体新版 APK，均会完整保留你的对话、设置、主题和环境数据。

</details>

<details>
<summary>7. Ubuntu 的四种容器引擎（PRoot / Proroot / TAWCROOT / Chroot）怎么选？</summary>

日常默认用 **PRoot** 最稳；**Proroot** 与开源单进程 seccomp 引擎 **TAWCROOT**（CI 从源码编译）用于探索更低系统调用开销，切换前会自动执行探针检测并在失败时回退；如果你设备已 Root，可开启 **Chroot (Root)** 获得接近原生性能（卸载/切换时会自动安全清理挂载树）。详见 [docs/runtime-engines.md](docs/runtime-engines.md)。而无 Root 想追求极致零开销性能，直接使用 `sideload28` 的**内置 Termux 第二系统**即可。

</details>

<details>
<summary>8. 为什么不在 Google Play 上架？</summary>

主力推荐的 `sideload28` 版本为了在 Android 10+ 上允许执行本地二进制（支撑内置 Termux 双系统与本地工具链）而固定 `targetSdk = 28`，这与 Google Play 的目标 API 政策冲突；同时仓库采用公开固定侧载签名以便无缝覆盖升级。

</details>

---

## 数据、权限与风险提示

- **数据流向**：无遥测、无广告 SDK。网络请求仅发往你自行配置的模型接口、MCP 服务器、显式指令访问的网页、Termux/Ubuntu 软件包镜像以及手动触发的 GitHub 更新检查。
- **核心权限**：`INTERNET` 访问模型接口；前台服务（`specialUse`）+ 唤醒锁 + 通知权限保障长回合与硬件渲染后台不中断并实时汇报进度；`MANAGE_EXTERNAL_STORAGE` 仅在你主动选择外部目录作代码工作区时申请；`usesCleartextTraffic` 用于本地回环通信与 Markdown `http://` 图片。
- **可选能力权限与安全边界**：
  - **相册与素材库**：仅主动授权时申请系统媒体读取权限（支持 Android 14+ 部分照片授权）。
  - **硬件创作工坊 & 硬件浏览器**：直接处理工作区文件并调用安卓芯片硬编/WebView，不申请额外敏感权限。
  - **Shizuku 设备 Shell**：仅在你自行安装并授权 Shizuku 后生效，开启后 AI 具备 ADB（`uid=2000`）或 Root 命令执行能力，请仅在需要时开启并在用完后立即暂停。

---

## 给开发者

<details>
<summary>展开架构图、技术文档、CI 门禁、源码构建与素材生成命令</summary>

### 架构概览

```mermaid
flowchart TB
    A["Android 原生界面（Kotlin · Jetpack Compose · Navigation 3 · OKLab 主题引擎）"]
    B["离线渲染管线（GFM · MathJax 4 · Mermaid 12）· 虚拟 TUI · 多标签 PTY 终端 · 原生预览（PDF/SVG/ZIP/HTML/ExoPlayer）"]
    C["强类型 JSONL 帧协议（seq · epoch · backpressure）"]
    D["Node.js SDK 宿主（host.bundle.mjs + builtin:pi-android-bridge）"]
    E["官方 @earendil-works/pi-coding-agent 1.9.0 SDK"]
    F1["系统 1：Ubuntu 24.04 ARM64 / Node 24\n(PRoot · Proroot · TAWCROOT · Root Chroot)"]
    F2["系统 2：内置原生 Bionic Termux（仅 sideload28 / targetSdk ≤ 28）\n零容器开销 · 16 字节 ELF 重定位 · pimedia CLI"]
    G["Android 原生硬件桥接（127.0.0.1 · 256-bit Bearer · 审计日志）\nPiStudioEngine 4 层零拷贝 (Media3 1.11 / GPU / RenderNode / WebView OES + 456 HyperFrames) · WebView Browser · MediaStore · Shizuku UserService"]

    A --> B --> C <--> D --> E
    D --> F1
    D --> F2
    D <--> G
```

- **核心文档**：[架构设计](docs/sdk-host/architecture.md) · [通信协议](docs/sdk-host/protocol.md) · [SDK 升级指南](docs/sdk-host/upgrading.md) · [运行时引擎说明](docs/runtime-engines.md) · [工程规范 AGENTS.md](AGENTS.md)
- **自动化门禁**：GitHub Actions 每次推送运行 6 项流水线（`tawcroot` NDK 源码编译、`SDK Host` 契约与运行态 394 项校验含冷启动 `import-audit`、`Static safety guards` 含冷启动守卫与双语校验、`JVM unit tests`、`APK modern36`、`APK sideload28`）。

### 从源码构建

```bash
git clone https://github.com/heikeyangle-code/pi-android.git
cd pi-android

# 1. 运行 SDK 宿主契约、运行态测试与冷启动守卫
node tools/sdk-host/contract.mjs
node tools/sdk-host/test.mjs
node tools/check-startup-perf.mjs
./gradlew :protocol:test :app:testDebugUnitTest

# 2. 拉取内置运行时分包并编译 Release APK
node tools/fetch-runtime.mjs
./gradlew :app:assembleSideload28Release   # 含完整双系统支持 (targetSdk 28)
# 或 ./gradlew :app:assembleModern36Release
```

### 重新生成 README 素材

```bash
# 需要本机已安装 Python 3、Playwright、Chromium、ffmpeg 与 cwebp
python3 tools/readme-assets/render.py
```

脚本源码位于 [tools/readme-assets/](tools/readme-assets/)，输出目录为 [docs/assets/](docs/assets/)。

</details>

## 参与贡献

欢迎提交 Issue 与 Pull Request，也欢迎到 QQ 群 **`1136663743`** 交流想法！改动代码前请先阅读 [AGENTS.md](AGENTS.md) 了解冷启动性能守卫、渲染约束与双语规范；若修改了 `app/src/main/assets/guest/sdk-host/` 或 `app/src/main/assets/pi-extensions/pi-android-bridge/`，提交前请运行 `node tools/sdk-host/build-bundle.mjs` 重新打包并验证测试通过。

## 许可证与致谢

本项目采用 [MIT 许可证](LICENSE) 开源。安装包内随附的第三方组件按各自上游许可证分发，完整清单与许可证全文可在应用内 **设置 → 开源许可** 或仓库目录 [app/src/main/assets/licenses/](app/src/main/assets/licenses/) 中查阅。

致谢以下开源与上游项目：

- **[@earendil-works/pi-coding-agent](https://www.npmjs.com/package/@earendil-works/pi-coding-agent)**：提供核心 Agent 会话、工具、扩展与 MCP 运行时能力。
- **[AndroidX Jetpack Media3](https://developer.android.com/media/media3)**、**[AndroidX Navigation 3](https://developer.android.com/guide/navigation)** 与 **[AndroidX WebKit](https://developer.android.com/jetpack/androidx/releases/webkit)**：提供 4 层硬件视频合成（`Transformer`）、GPU 特效（`Effect`）、音视频播放（`ExoPlayer`）、帧与元数据检测（`Inspector`）、双页预测返回导航、`ProfileStore` 与 `WebViewAssetLoader`。
- **[Termux](https://github.com/termux)**：提供 `terminal-emulator`、`terminal-view`、`proot`、`libandroid-shmem` 与原生 Bionic 软件包生态。
- **[proroot](https://github.com/coderredlab/proroot)**：提供可选的实验性容器运行时（专有组件，未修改原样分发，条款见 `proroot-license.txt`）。
- **[wmww/tawc](https://github.com/wmww/tawc)**：提供实验性单进程 `seccomp` 容器后端 `tawcroot`（MIT）。
- **离线富渲染引擎**：[Mermaid](https://github.com/mermaid-js/mermaid) 与 [MathJax](https://github.com/mathjax/MathJax) 提供图表与数学公式矢量渲染。
- **Android 渲染与系统库**：[JetBrains Markdown](https://github.com/JetBrains/markdown)、[AndroidSVG](https://bigbadaboom.github.io/androidsvg/)、[jsoup](https://jsoup.org/)、[SnakeYAML](https://bitbucket.org/snakeyaml/snakeyaml) 与 [Shizuku API](https://github.com/RikkaApps/Shizuku-API)。
- **随包字体**：IBM Plex Sans SC、JetBrains Mono、Geist Mono、Source Han Serif CN、LXGW WenKai。
