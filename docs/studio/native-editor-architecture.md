# Pi Android 原生 HyperFrames Studio 编辑器架构与完整实施规范

> **基准版本**：
> - 上游标准：`heygen-com/hyperframes@v0.10.82`（`packages/studio`、`packages/studio-server`、`packages/sdk`、`packages/parsers`、`packages/core`、`packages/cli`）
> - Pi Android 渲染底座：`feat/unified-chromium-webcodecs-studio2-noaccel`（已达成 `v0.10.82` 渲染/编译/运行时 1:1 补齐）
> - 定位：**零独立进程、默认 100% 无头、100% 上游标准工程目录与文件契约、1:1 上游源码改写与 SDK 语义 + 手机原生 Jetpack Compose 顶尖触控工作台**

---

## 一、核心目标与第一性原理红线

当前 Pi Android 已具备完整的 3-Tier Media3 硬件渲染与统一 Chromium + WebCodecs `v0.10.82` 合成能力，但创作与微调仍是**纯聊天黑盒**。本方案将上游 HyperFrames Studio `v0.10.82` 的全部核心能力 1:1 移植到手机端，并针对手机竖屏触控、散热与内存做深度架构优化，实现 **「相册导入粗剪 ↔ AI 精修包装 ↔ 手机触控微调 ↔ 硬件极速导出」** 的完整闭环。

整个设计严守以下 **5 条第一性原理红线**（与 `AGENTS.md` 完全对齐）：

1. **零独立进程、零常驻后台 Service、绝不双开 WebView**：
   - 不在 PRoot 容器里拉起独立 Node.js `studio-server` 守护进程（省去 80–140MB 物理内存与 300–800ms 冷启动），绝不占用 Pi Agent 单线程 `sdk-host` 事件循环。
   - 也不多开第二个常驻 `WebView` 跑 JS：上游纯 JS 源码改写与计算核心（`sourceMutation` + `sourceStyleMutation` + `duplicateElement` + `hfIds` + `gsapParserAcorn` + `gsapWriterAcorn` + `rdpSimplify` + `velocityEaseFitter` + `variableUsage` + `generateCaptionHtml` + `linkedTiming` 纯函数，全基于 `linkedom`/`parse5`/`postcss`/`acorn`，零 Node `fs`、零 C++ 原生插件）打包成普通文本资产 `app/src/main/assets/studio-editor/hf-studio-core.js`（**严禁使用 `.gz` 后缀**，规避 AGP 构建期静默解压改名陷阱，且不放入 `pi-media-v2/` 避免启动期冗余拷贝进 Linux rootfs；APK ZIP 自动压缩至 ~260KB），**仅在工作台打开期间**运行于 **`androidx.javascriptengine` 轻量无头 V8 沙箱**（~8MB 内存，无 GPU/渲染管线；初始化前注入纯 JS `atob`/`btoa` polyfill，并通过裸 V8 自动化契约单测；老旧 WebView 不支持时自动回退至预览 WebView 内执行）。
   - 文件 I/O、持久化撤销、缩略图/波形、节拍分析、代理转码与硬件导出全部走 **Kotlin 原生 I/O + Media3 硬件**。
2. **默认 100% 无头模式，冷启动 0ms / 平时 0MB**：
   - 编辑器严格绑定 **「设置 → 设备能力 → 硬件视频引擎（`DeviceCapability.VideoEngine`）」**，与现有的 **内置浏览器（`DeviceCapability.GpuRenderer` + `AgentBrowserHost`）** 保持完全对称的双态设计。
   - 关闭 `VideoEngine` 时零入口、零工具、零 token；开启 `VideoEngine` 后默认依然保持纯无头模式，绝不自动弹窗、绝不预热 WebView（严守 `AGENTS.md` 冷启动 0 WebView 门禁）。
   - 关闭工作台立刻销毁预览 WebView、关闭 `JavaScriptSandbox` / Worker、释放 ExoPlayer 与 Web Audio 上下文，并清空缩略图/波形内存缓存（全部接入 `PiMemoryTrimmer`）。
3. **文件系统即唯一事实源 + 100% 上游标准工程结构（0 影子数据库）**：
   - 不建 `studio_projects.json`、不挂 `DeviceBridgeRouter` 监听记账、不维护跨会话映射状态机。
   - 工程根目录文件结构、标志文件（`hyperframes.json` / `meta.json`）、素材子目录、导出目录（`renders/`）以及 `.hyperframes/` 内部文件契约 **100% 遵循上游 `v0.10.82` 标准**，绝不自造不兼容路径。
   - 手机上创建的任意工程目录原样拷贝到 macOS / Linux / Windows，官方 `npx hyperframes preview` / `check` / `render` / `add` / `catch-up` / `clean` 可 0 转换直接识别并打开。
4. **1:1 上游语义优先，绝不重复造轮子**：
   - `@hyperframes/sdk`（`openComposition` / `EditOp` / `apply-patches` / `linkedTiming` / `variableModel`）、HTML/CSS 无损改写、元素 `data-hf-id` 分配、单/全轨切分、波纹删除、音画解绑/重连、编组/解组、GSAP Acorn AST 关键帧与触控运动路径（`addMotionPathToScript`）、CSS `rotate`+`transform` 几何测量、`.hyperframes/history-id` + 外部内容寻址历史库、`.hyperframes/recovery/` 崩溃草稿恢复、`.hyperframes/app-history.jsonl` 全部 **原样复用或 1:1 对照上游源码**。
5. **现有渲染导出底座零推倒重来**：
   - 已完成的 `app/src/main/kotlin/app/pi/bridge/studio/` 全部能力（3-Tier 路由、WebCodecs、Tile Atlas、Span-Aware Smart Rendering、Sub-Composition、VFX、Color Grading、Web Audio FX、GL Motion Blur）**100% 复用**，不重构、不降级。

---

## 二、1:1 上游标准工程目录规范（严谨对照 `v0.10.82`）

### 2.1 工程目录与本机缓存分离布局（100% 对齐上游）

上游 `v0.10.82` 明确区分**「随工程走的便携内容」**与**「留在设备本地缓存、绝不随工程打包/进 Git 的重型历史与临时缓存」**：

```text
<当前工作区>/videos/<slug>/                 # 默认存放约定（上游对父目录无硬限制；亦兼容任意路径）
├── index.html                              # 根合成（官方标准 id="root" data-composition-id="main"，向下兼容 "root"）
├── hyperframes.json                        # 官方工程标志与配置（registry、paths、media.autoProxy、authoringSkill、registryItems）
├── meta.json                               # 官方工程元数据（id, name, createdAt）
├── compositions/                           # 场景子合成与已安装块（对应 hyperframes.json#paths.blocks）
│   ├── scene-01.html                       #   <template> 封装，通过 data-composition-src 挂载
│   └── components/                         #   已安装组件（对应 hyperframes.json#paths.components）
├── assets/                                 # 工程素材（对应 hyperframes.json#paths.assets）
│   ├── videos/                             #   视频素材（手机相册大文件平时支持外部稳定引用，导出便携包时再归集）
│   ├── audio/                              #   音频 / 配音 / BGM
│   ├── fonts/                              #   自定义 @font-face 字体
│   ├── freeze/                             #   定格帧静图（1:1 对齐上游 routes/freezeFrame.ts: FREEZE_DIR）
│   └── cutouts/                            #   人像/主体抠图输出（1:1 对齐上游 routes/media.ts）
├── renders/                                # Studio 导出成片目录（1:1 对齐上游 packages/cli/src/server/studioServer.ts: rendersDir）
│   ├── <jobId>.mp4
│   └── <jobId>.meta.json
└── .hyperframes/                           # 官方标准工程内隐藏状态（全部轻量化，不塞几十 MB 二进制历史）
    ├── history-id                          #   仅 36 字节 UUID（1:1 对齐 history/historyId.ts），指向本机历史库
    ├── app-history.jsonl                   #   人机对话与改文件轮次记录（1:1 对齐 cli/utils/appHistory.ts，供 catch-up 读取）
    ├── render-variables.json               #   变量覆盖值（1:1 对齐 core/projectFolders.ts: RENDER_VARIABLES_FILE）
    ├── recovery/                           #   未保存崩溃恢复草稿 <sha256(filePath)>.json（1:1 对齐 routes/recoveryDrafts.ts）
    ├── artifacts/                          #   检查与抽帧产物（1:1 对齐 cli/commands/{check,clean}.ts）
    │   ├── checks/<id>.json
    │   └── snapshots/
    └── audio-kind/ & read-audio/           #   音频人声/音乐分类与节拍分析缓存（按需生成）

<activeLayout.hostHome>/.cache/hyperframes/ # 当前活跃系统的标准 ~/.cache/hyperframes/（双系统天然隔离、零桥接）
└── history/<history-id>/                   # 持久化 Undo/Redo 历史仓库（1:1 对齐 DEFAULT_HISTORY_ROOT）
    ├── project.json                        #   记录 dir / ino / born / dev（防止复制工程目录后串号）
    ├── log.jsonl                           #   严格上游 Schema：{type:"baseline"|"entry"|"pin"}
    └── blobs/                              #   SHA-256 去重文本快照（默认全局上限 32MB 自动折叠淘汰）
                                            #   · Ubuntu → <rootfs>/root/.cache/hyperframes/history/<id>/
                                            #   · Termux → <termux.home>/.cache/hyperframes/history/<id>/

<Android appCacheDir>/hyperframes/          # 仅存可随时重建的临时媒体缓存（不污染项目、系统低存储可安全回收）
└── projects/<history-id>/                  # 手机端自动可回收媒体缓存（AI 不读取）
    ├── transcode-cache/                    #   540p/720p 短 GOP 预览代理视频（对应桌面 .transcode-cache/）
    ├── thumbnails/                         #   时间轴缩略图磁盘缓存（对应桌面 .thumbnails/）
    ├── waveform-cache/                     #   音频波形峰值与节拍缓存（对应桌面 .waveform-cache/）
    └── session.json                        #   临时 UI 播放头/选区/缩放状态（绝不污染工程目录）
```

> **为什么「历史仓库」与「临时媒体缓存」分两处放？**
> 1. **history 100% 遵循上游 Linux 物理路径（零桥接、双系统天然隔离）**：上游 `packages/core/src/cacheDir.ts` 与 `packages/studio-server/src/history/projectHistory.ts` 固定将历史落盘在当前用户家目录 `~/.cache/hyperframes/history/<id>/`。Android 宿主经 `PiPaths.layout().hostHome` 直接写入当前活跃系统的 `.cache/hyperframes/history/<id>/`（Ubuntu 即 `<rootfs>/root/.cache/...`，Termux 即 `<termux.home>/.cache/...`），与当前系统内 `pimedia history` / `pimedia catch-up` 读写的是**同一个物理文件**——既不需要跨系统互通、也不需要任何 PiBridge 桥接路由或额外挂载点，且不会被手机「一键清理缓存」误删撤销历史。
> 2. **代理/缩略图/波形缓存留 Android `appCacheDir`**：这类纯预览加速缓存 AI 无需访问、可随时重建，放进 Android 私有缓存目录既不污染工程目录，又能在手机存储吃紧时由系统安全回收；同时 `FileObserver` 完整忽略上游桌面带进来的 `.transcode-cache/`、`.thumbnails/`、`.waveform-cache/`，双向兼容无冲突。
> 3. **桌面特有可选文件**：`package.json`、`CLAUDE.md`、`AGENTS.md` 不影响上游 `isHyperframesProject` / `studio-server` / `render`，手机端新建时不强行塞满样板文件，仅在用户点「导出桌面便携包」时按需一键补全。

### 2.2 标准 `hyperframes.json` 与 `index.html` 模板契约

- **`hyperframes.json`**（1:1 对齐 `packages/cli/src/utils/projectConfig.ts` 的 `DEFAULT_PROJECT_CONFIG`）：
  ```json
  {
    "$schema": "https://hyperframes.heygen.com/schema/hyperframes.json",
    "registry": "https://raw.githubusercontent.com/heygen-com/hyperframes/main/registry",
    "paths": {
      "blocks": "compositions",
      "components": "compositions/components",
      "assets": "assets"
    },
    "media": {
      "autoProxy": true
    }
  }
  ```
- **`index.html`**（1:1 对齐 `packages/cli/src/templates/blank/index.html`）：
  - 包含 `<meta name="viewport" content="width=..., height=..." />`；
  - 根节点使用 `<div id="root" data-composition-id="main" data-start="0" data-duration="..." data-width="..." data-height="..." data-fps="...">`（同时编辑器与编译器继续向下兼容旧工程的 `data-composition-id="root"`）；
  - 初始元素自带标准 `class="clip" data-start="0" data-duration="..." data-track-index="0"` 与稳定 `id`，并注册 `window.__timelines["main"] = tl`，确保新建后跑 `@hyperframes/lint` 零警告。

### 2.3 工程发现与 `PREVIEW_IGNORED_DIRS` 规则（1:1 对齐上游）

- **扫描识别规则**（对齐 `packages/core/src/projectRule.ts`）：
  1. **标准工程（高优先）**：目录同时存在 `index.html` 与 `PROJECT_MARKER_FILES`（`hyperframes.json` / `meta.json` / `project.json`）之一；
  2. **兼容兜底**：目录含 `index.html` 且前 4KB 含 `data-composition-id`（兼容既有旧工程或手写单文件工程）；
  3. 扫描范围：优先 `<workspace>/index.html`，其次 `<workspace>/videos/*/` 及当前工作区深度 ≤ 2 的目录（通常 `< 15ms`），按 `index.html` 的 `lastModified` 倒序展示；同时保持从 `WorkspaceViewer` 直接打开任意独立 `.html` 文件的无头兼容。
- **严禁触发预览重载的忽略目录**（1:1 复刻 `packages/core/src/projectFolders.ts` 的 `PREVIEW_IGNORED_DIRS` + `RENDER_TEMP_DIR`）：
  - 完整忽略：`.cache`, `.git`, `.hyperframes`, `.next`, `.thumbnails`, `.transcode-cache`, `.vite`, `.waveform-cache`, `build`, `coverage`, `dist`, `node_modules`, `outputs`, `renders`, `.pi`，以及临时渲染目录正则 `^(work-[0-9a-f-]+|hf-render|\..+\.hf-transaction)-[A-Za-z0-9]{6}$`。
- **单工程焦点原则**：进入任意工程后，工作台像剪映/VS Code 一样只盯这一个目录（1 个 `FileObserver`），绝不被外部其他目录变动打断；顶栏标题支持一键下拉切换其他工程或 `+ 新建`。

---

## 三、总体四层架构与上游 1:1 模块映射

```text
┌─────────────────────────────────────────────────────────────────────────────┐
│ Layer 1 · Jetpack Compose 手机原生工作台（app/pi/ui/studio/）               │
│  · PiStudioHost：挂载在 PiRoot.kt（与 AgentBrowserHost 同级按需覆盖层）     │
│  · 三态动画舞台布局（浏览态 / 半屏检视态 / 全屏预览态）+ 双态上下文底栏     │
│  · 原生 120Hz Canvas：选中/缩放/旋转/裁剪/磁吸/运动路径/悬浮数值胶囊        │
│  · 多轨时间轴：视频缩略图条、音频波形+节拍点标记、波纹删/切分/双指缩放      │
├─────────────────────────────────────────────────────────────────────────────┤
│ Layer 2 · 双态实时预览舞台（Live Streaming + Deterministic Scrub）          │
│  · 播放态（Play）：Chromium 原生硬件 <video> 流畅解码 + JS 侧 rAF 主时钟    │
│    （仅 10–15Hz 低频同步状态回 Kotlin，绝不 60次/秒跨桥 evaluateJavascript）│
│  · 拖动/单帧态（Scrub）：精确确定性 __piStudioSeek(ms) + 自动代理视频切换   │
│  · 智能代理转码（autoProxy）：Media3 后台懒生成 540p/720p 短 GOP(0.5s)      │
│    H.264 代理（4K/HEVC/10-bit/长 GOP 倒拖秒出帧；最终导出永远切回原片）     │
│  · 双模音频预览：纯音轨走 Media3 ExoPlayer（低功耗）；含 data-fx-chain 时   │
│    无缝切到预览内 Web Audio AudioContext + hf-audio-fx.js 实时调参听声      │
│  · 几何桥：极薄注入脚本（1:1 对齐 domEditOverlayGeometry.ts），零 DOM 污染  │
├─────────────────────────────────────────────────────────────────────────────┤
│ Layer 3 · 上游 1:1 源码改写与历史内核（app/pi/bridge/studio/editor/）       │
│  · assets/studio-editor/hf-studio-core.js（由 tools/sync-hyperframes.mjs    │
│    直出打包，纯文本无 .gz 陷阱、零 Node fs 依赖）：                         │
│    sourceMutation + sourceStyleMutation + duplicateElement + hfIds          │
│    + gsapParserAcorn + gsapWriterAcorn + rdpSimplify + velocityEaseFitter   │
│    + variableUsage + generateCaptionHtml + linkedTiming 纯函数              │
│  · StudioSourceCoreBridge.kt：androidx.javascriptengine 无头 V8 沙箱        │
│    （~8MB RAM，启动注入纯 JS atob/btoa polyfill，降级自动走预览 WebView）   │
│  · StudioAtomicFileStore.kt：Kotlin 原生原子写盘 + 纯 SHA-256 消费去重 +    │
│    递归多目录 FileObserver（150ms 合并）+ .hyperframes/recovery/ 冲突检测   │
│  · StudioProjectHistory.kt：1:1 上游 .hyperframes/history-id +              │
│    <activeLayout.hostHome>/.cache/hyperframes/history/<id>/{project.json,   │
│    log.jsonl,blobs/}（双系统天然隔离、零桥接）                              │
│  · 复用现有硬件底座：                                                       │
│    MediaLibraryEngine（相册/探针/缩略图/波形/LUFS/BPM节拍/定格帧）          │
│    PiStudioEngine（projectDir/outputPath/timeMs）+ MediaJobManager 真实进度 │
├─────────────────────────────────────────────────────────────────────────────┤
│ Layer 4 · 人机双向协同闭环（AI ↔ Studio）                                   │
│  · pimedia 升级 `init`/`add`（1:1 hyperframes.json）+ 新增 `history`/       │
│    `catch-up`/`clean` 子命令，直接读写 ~/.cache/hyperframes/history/ 与     │
│    .hyperframes/app-history.jsonl                                           │
│  · Studio 悬浮「✨ 让 AI 改」条 & 最小化芯片：发消息自动附带                │
│    projectDir + playheadMs + selectedHfIds + 最近手动改动摘要               │
│  · AI 改完写盘 → 递归 FileObserver 排除自写指纹 → 150ms 合并 → 无未保存冲突 │
│    时静默无感 Shadow Reload（不弹任何提示条，原地锚定播放头与选区）；       │
│    仅真并发冲突时弹紧凑冲突条（保留我的改动 / 采用 AI 改动）                │
└─────────────────────────────────────────────────────────────────────────────┘
```

### 上游 1:1 源码对照清单（基于 `heygen-com/hyperframes@v0.10.82`）

| 能力模块 | 上游源文件（实盘核对） | Pi Android 落地方案 | 1:1 保真度 |
| --- | --- | --- | --- |
| HTML/CSS 无损改写、切分、裁切、复制、波纹删、解绑/重连、编组、图层序、字幕生成、变量使用与联动时序 | `packages/studio-server/src/helpers/{sourceMutation,sourceStyleMutation,duplicateElement}.ts` + `packages/sdk/src/engine/linkedTiming.ts` + `packages/parsers/src/variableUsage.ts` + `packages/studio/src/captions/generator.ts` | `esbuild` 原样打包进 `assets/studio-editor/hf-studio-core.js`（零 Node `fs` 垫片，通过裸 V8 契约单测） | **100% 原版代码** |
| 稳定元素 ID 分配 | `packages/parsers/src/{hfIds,hfIdAssignment}.ts` + `packages/studio-server/src/helpers/hfIdPersist.ts` | 原样打包进 `assets/studio-editor/hf-studio-core.js` | **100% 原版代码** |
| GSAP 关键帧读写与触控运动路径拟合 | `packages/parsers/src/{gsapParserAcorn,gsapWriterAcorn}.ts` + `packages/studio/src/utils/{rdpSimplify,velocityEaseFitter}.ts` | 原样打包进 `assets/studio-editor/hf-studio-core.js` | **100% 原版代码** |
| GSAP 运行时归属判断 | `packages/studio/src/hooks/gsapRuntimeKeyframes.ts` | 打包进预览几何桥 JS（`StudioOverlayGeometryJs.kt`） | **100% 原版语义** |
| 画布选框几何测量（含独立 `rotate`） | `packages/studio/src/components/editor/domEditOverlayGeometry.ts` | 1:1 移植进预览几何桥 JS，Compose Canvas 原生绘制 | **100% 原版公式** |
| 实时音频 FX 试听 | `packages/studio/src/components/editor/useFxAudition.ts` + `hf-audio-fx.js` | 预览内按需启用 Web Audio `AudioContext` + 既有 `hf-audio-fx.js`（与 ExoPlayer 严格互斥单主出声） | **100% 原版声效** |
| 预览代理视频自动转码 | `packages/studio-server/src/helpers/{proxyTranscoder,proxyCache,mediaProxyPreview}.ts` | Media3 硬件单任务串行后台转码 540p/720p 短 GOP 代理 + 关闭立即 `cancel()` | **安卓硬件加速（快 5–10×）** |
| 官方规则诊断 | `@hyperframes/lint` | 直接复用已打包的 `runtime/hf-lint.mjs.br` 与 `PiStudioEngine.check` | **100% 原版代码** |
| 持久化 Undo/Redo、崩溃草稿与人机账本 | `packages/studio-server/src/history/{projectHistory,historyId,historyLog,blobStore}.ts` + `routes/recoveryDrafts.ts` + `cli/utils/appHistory.ts` | Kotlin 原生实现 100% 兼容 `.hyperframes/{history-id,recovery/,app-history.jsonl}` + `<hostHome>/.cache/hyperframes/history/<id>/log.jsonl` | **100% 磁盘格式兼容** |
| 媒体探针、缩略图、波形、LUFS/BPM 节拍、定格帧、硬件导出 | `packages/studio-server/src/routes/{media,thumbnail,waveform,peaks,freezeFrame,loudness,render}.ts` + `packages/studio-server/src/helpers/{peakMap,loudness}.ts` + `packages/studio/src/utils/beatEditing.ts` | 直接复用 Kotlin 原生 `MediaLibraryEngine`（已有 LUFS + BPM 节拍）+ `PiStudioEngine` + `MediaJobManager` | **安卓硬件加速（快 5–10×）** |
| 背景移除 / 人像抠图 | `packages/studio-server/src/helpers/backgroundRemovalJob.ts` | Phase 4 可选接入 Google ML Kit Subject Segmentation 纯离线输出至 `assets/cutouts/` | **移动端离线等价替代** |

---

## 四、已提前排雷的 12 个核心技术暗坑与工程硬契约

1. **实时预览性能、4K 长 GOP 倒拖与串行代理（Live Streaming + Short-GOP Proxy）**：
   - 离线渲染的 `StudioClockWebCodecsJs` 是逐帧确定性解码模式，绝不能拿来跑 60fps 实时编辑，更不能每帧通过 `Choreographer` 调 60 次 `evaluateJavascript("__piStudioSeek(ms)")`（JNI/IPC 抖动与发烫严重）。
   - **解法**：
     - **播放态（Play）**：预览内由 JS `requestAnimationFrame` 驱动本地主时钟（或对齐音频主时钟校正心跳），Chromium 原生硬件 `<video>` 流式播放，仅以 10–15Hz 回传 `playheadMs` 更新原生时间轴播放头；
     - **拖动/单帧态（Scrub）**：切入确定性 `__piStudioSeek(ms)` 精准定帧；
     - **自动短 GOP 代理（`autoProxy: true`）**：使用**单任务串行队列**调用 Media3 `Transformer` 在后台静默生成 540p/720p、0.5s keyframe H.264 代理至 `<appCache>/hyperframes/projects/<id>/transcode-cache/`；**关闭 Studio 或切换工程时必须立即 `Transformer.cancel()`**，严禁并发爆开硬件编码器。最终导出永远切回原始高画质母版。
2. **预览本地媒体域名与 HTTP `206 Partial Content` Range 硬契约**：
   - 预览舞台**必须复用 [`WebViewLocalMediaResponder`](../../app/src/main/kotlin/app/pi/bridge/WebViewLocalMediaResponder.kt) 的 `https://pi-local.androidplatform.net/...` 同源域与 RFC 9110 `206 Partial Content` 分片服务**（同时覆盖原始素材与代理视频），严禁另造域名或返回无 Range 的裸 HTTP 200（否则 Chromium `<video>` 无法精确 seek 或直接加载失败）。
3. **双模预览音频严格单主出声（杜绝回声重影）**：
   - 无 `data-fx-chain` 时默认走 Media3 `ExoPlayer`（最省电），此时**预览 WebView 内所有 `<video>`/`<audio>` 必须强制静音（`muted = true`）**，严禁 WebView 与 ExoPlayer 同时出声制造回声；
   - 一旦当前工程含 `data-fx-chain`（或用户打开音频 FX 抽屉实时调参），立即暂停/静音 ExoPlayer 并切到预览内 `AudioContext` + `hf-audio-fx.js` 实时管线，拖动 EQ/混响/压缩滑块毫秒级实时听声，导出继续走现有 `StudioWebAudioFxBaker` 离线精烘。
4. **无第二个常驻 WebView 的裸 V8 沙箱契约（规避 AGP `.gz` 改名与 `atob` 崩溃）**：
   - `hf-studio-core.js` **严禁以 `.gz` 结尾**（AGP 合并资产时会静默解压并删掉 `.gz` 后缀，导致真机 `FileNotFoundException` 且破坏 `BuiltinMediaStore` 校验），统一作为普通文本资产放在 `app/src/main/assets/studio-editor/hf-studio-core.js`（APK ZIP 自动压缩，且不污染 `pi-media-v2/` rootfs 拷贝）；
   - `androidx.javascriptengine` 的 `JavaScriptIsolate` 是纯裸 V8（无 `atob`/`btoa`/`URL`），初始化时**必须先注入纯 JS `atob`/`btoa` polyfill**，且由 `tools/test-hf-studio-core.mjs` 在纯裸 Node `vm` 中逐一验收每个导出函数与参数签名（包括 `patchLayerOrderInHtml`）。
5. **CSS 独立 `rotate` 属性不进入 `getComputedStyle(el).transform`**（上游 `packages/studio/AGENTS.md` 头号陷阱）：
   - 预览几何桥 1:1 移植上游 `domEditOverlayGeometry.ts`，组合顺序严格为：独立 `translate` / `rotate` / `scale` 在前，`transform` 矩阵在后，确保原生 Compose 选中框/旋转柄与 WebView 渲染像素 0px 漂移。
6. **「AI ↔ Studio」静默实时双向同步、递归监听与去 Pi 化文案**：
   - **递归多目录 `FileObserver`**：Android `FileObserver` 不递归，必须为工程根目录及所有非忽略子目录（含 `compositions/`、`compositions/components/`、`assets/**`）分别挂监听，过滤 15 个 `PREVIEW_IGNORED_DIRS` 与 `.tmp`，监听 `CLOSE_WRITE | MOVED_TO | DELETE | MOVED_FROM | CREATE`，AI 新建子目录时自动挂载新监听，放行 `.html/.css/.js/.json/.svg` 及图片/视频/音频/字体等全部预览相关资源；
   - **纯内容 SHA-256 消费型自写去重**：每次 Studio 原子写盘登记 `(canonicalPath -> sha256)` 与基线 `lastKnownDiskSha256`，彻底摒弃脆弱的固定秒数静默窗口；
   - **150ms 尾抖动合并 + 零噪音静默热刷新**：外部（AI）改盘且本地无未保存草稿、用户未正在拖拽时，后台直接静默重建时间轴并带资源版本号热重载预览（原地锚定 `playheadMs` 与选中 `data-hf-id`），**不弹任何“Pi 已更新”提示条**；
   - **直白冲突条与统一文案**：仅真并发冲突时弹出紧凑冲突条——文案为 `当前内容有新改动，与你未保存的编辑冲突`，按钮为 `保留我的改动` / `采用 AI 改动`（不出现“磁盘”等技术词）；编辑器所有面向用户文案统一使用 **「AI」/「Studio」**（不出现「Pi」）。
7. **GSAP 动画元素拖拽归属与批量重绘**：
   - 手指按下时查询预览几何桥的 `editsPlainCss(el, gesture)`：静态元素走 `patchElementInHtml`，受 GSAP 动画控制的元素走 `gsapWriterAcorn` 写关键帧或整体位移；多元素批量修改合并提交后单次 seek 重绘。
8. **手机内存、主线程零阻塞与发热硬边界**：
   - 严禁在 Compose `remember {}` 主线程做磁盘扫描/文件读写，严禁在主线程读取或解析 `hf-studio-core.js`；工程检测、时间轴解析、缩略图/波形提取全部走 `Dispatchers.IO` / `Dispatchers.Default`；
   - 预览 WebView 视口按逻辑画布等比缩放至短边 ≤ 720p（通过 `resolveDomEditCoordinateScale` 精确换算回逻辑坐标），最终导出走全分辨率硬件编码；
   - 缩略图胶片条与波形按可见时间窗懒加载，设固定内存上限 LRU（≤ 24MB），全部接入 `PiMemoryTrimmer`。
9. **相册大视频导入零翻倍占空间**：
   - 从安卓相册导入大视频时记录稳定路径 / `content://` URI（与 `WebViewLocalMediaResponder` + `MediaPathResolver` 打通），导入 0 等待；仅在用户主动点「导出便携工程包」时才归集外链媒体进 `assets/videos/`。
10. **精确复刻时间轴解析与引擎接口契约**：
    - 时间轴解析复用现有 `StudioTimelineParsingHelpers` + Jsoup，正确支持 `"10s"`、`"400ms"`、`"mm:ss"`、相对 `data-start`、`data-in`/`data-out` 等全部上游格式，**严禁用 `.toDoubleOrNull()` 粗暴解析**；
    - 调用 `PiStudioEngine` 严格使用真实字段名 **`"projectDir"`、`"outputPath"`、`"timeMs"`**，导出通过 `startRender` 拿到 `jobId` 后实时订阅/轮询 `MediaJobManager` 的真实百分比、阶段与取消动作，导出完自动刷新 `renders/`。
11. **100% 离线可用与零假壳子底线**：
    - 所有面板功能必须对接真实数据源与上游工具：461 官方目录必须真实解压 `registry-bundle.json.br` 并按 `hyperframes.json#paths` 写入真实模板与 `registryItems[]`；字幕必须真实调用上游 `generateCaptionHtml`；画布选框必须实现真实的点选、拖拽、8 向缩放、旋转、4 边蒙版裁剪与双击改字；新建工程与预览在断网环境下必须无报错运行。
12. **纯原生离线预览无外网阻断**：
    - 新建空白工程保持上游 `index.html` 标准语义，同时若用户处于离线环境，`StudioPreviewStage` 在 WebView 未拿到外网 GSAP 时提供内置安全兜底 timeline shim（确保离线新建与粗剪预览 100% 零报错；联网或自带本地脚本时原样加载完整 GSAP）。

---

## 五、手机端入口设计与顶尖移动端 UI/UX 规范

### 5.1 四处零噪点原生入口（遵循 Pi Android 极简双胶囊美学）

所有入口均受 `capStore.isExtensionEnabled() && capStore.isEnabled(DeviceCapability.VideoEngine)` 守卫：

1. **主入口 — 右上角 `⋯` 命令中心**（[`ChatTopBar.kt`](../../app/src/main/kotlin/app/pi/ui/screens/ChatTopBar.kt) 紧挨「内置浏览器」`ActionGroupCard`）：
   - 显示 **`视频工作室（Studio）`** 卡片：无活动工程时为「打开视频工作室（导入素材粗剪或精修 AI 工程）」，有最小化工程时为「返回视频工作室 · `<工程名>`」。
2. **上下文轻芯片 — 仅在工作台最小化回聊天时动态出现**（类似 `AgentBrowserOverlay.kt` 的磁吸返回体验，或输入框上方轻量上下文条）：
   - 显示：`🎬 <工程名> · <已选元素/未同步微调数>`，点击秒回工作台，点 `×` 彻底关闭并释放内存。平时不用完全消失。
3. **聊天视频卡片按钮**（[`PiToolMediaCard.kt`](../../app/src/main/kotlin/app/pi/ui/blocks/PiToolMediaCard.kt)）：
   - AI 调用 `studio` / `pimedia` 产出视频或检查结果时，卡片操作栏提供 **「在 Studio 编辑」**，直达对应工程目录。
4. **工作区文件入口**（[`WorkspaceViewer.kt`](../../app/src/main/kotlin/app/pi/ui/screens/WorkspaceViewer.kt)）：
   - 预览任意含 `data-composition-id` 的 `.html` 文件时，顶栏显示 **「Studio 打开」**。

### 5.2 手机竖屏三态动画布局（彻底杜绝小屏遮挡，横屏/折叠屏自动双栏）

针对 6.1"–6.7"（360–412dp 宽）手机竖屏，工作台采用**三态平滑过渡高度机**（与剪映 / DaVinci iPad 移动端人体工学对齐）：

1. **浏览粗剪态（Browse）**：顶栏 `44dp` + 预览舞台 `42%` + 播放与拇指撤回条 `44dp` + 原生 120Hz 多轨时间轴 `~36%` + 上下文底栏 `56dp`；
2. **半屏精修态（Inspect / Half-Sheet）**：点击底部任意专业面板时，**时间轴自动折叠收起**，预览舞台平滑缩至 `36%` + 紧凑播放条 `36dp` + 半屏属性抽屉 `~48%`，保证上方 60fps 实时画布与播放头**100% 永不被遮挡**；
3. **全屏预览态（Fullscreen）**：点画布全屏按钮进入 100% 满屏试看，轻点唤出/隐藏轻 HUD。

```text
┌──────────────────────────────────────────────────────────┐
│ 顶部栏 44dp: [↓最小化] [工程名 ▾ / root › scene-01]       │
│              [● Lint] [⋯ 更多(恢复/便携导出)] [导出]     │
├──────────────────────────────────────────────────────────┤
│                                                          │
│           实时预览舞台（Browse 42% / Inspect 36%）        │
│    · 单指点选/拖拽 · 双指缩放/旋转 · 双击原位改文字      │
│    · 拖拽时手指上方浮现悬浮数值胶囊（防手指遮挡）        │
│      [ X: 540  Y: 960  104%  -3.5° ]                     │
│    · 选中态底部可选展开 1px 四向微调十字键               │
│    · 右上轻胶囊：[安全区] [全屏] [✨ 让 AI 改这个]       │
│                                                          │
├──────────────────────────────────────────────────────────┤
│ 拇指核心控制条 44dp（高频操作全部下沉到单手拇指区）：    │
│ [▶] 00:02.40/10.00 (-1f/+1f)  [↶] [↷]  [✂切分] [❄定格] │
├──────────────────────────────────────────────────────────┤
│ 原生 120Hz 多轨时间轴（Browse 态展开 / Inspect 态折叠）  │
│  [标尺+节拍点]   0s  ·  1s  ♦  2s  ♦  3s  ♦  4s         │
│  [主场景/子合成] ▓▓▓▓▓▓ 场景1 ▓▓▓▓│▓▓▓▓ 场景2 ▓▓▓▓      │
│  [视频轨]       [🎞️ 硬件缩略图胶片条，粗手柄裁切]        │
│  [图形/字幕轨]  [标题]   [字幕1][字幕2]                  │
│  [音频轨]       [∿∿∿∿∿ 硬件音频波形 + 节拍磁吸线 ∿∿∿∿∿] │
├──────────────────────────────────────────────────────────┤
│ 双态上下文底栏 56dp（杜绝 360dp 窄屏硬塞 8 个静态 Tab）： │
│ · 未选中元素（全局态）：                                  │
│   [+ 素材] [文字/字幕] [组件/特效] [音频/节拍] [变量] [调色] [✨AI] │
│ · 选中元素（按类型自动聚焦高频项，左滑展开更多）：        │
│   [✂ 切分] [波纹删] [样式/蒙版] [动画/路径] [调色/VFX] [音量/FX] [解绑] │
└──────────────────────────────────────────────────────────┘
```

### 5.3 触控防误触与分级触感反馈规范

- **防粗手指遮挡（Anti-Occlusion）**：画布拖拽/缩放/旋转/裁剪时，在触点上方 48dp 浮现上游同款 `DomEditGestureReadout` 数值胶囊；选中任意元素可一键展开紧凑 **1px 四向微调垫**，解决手机像素级对齐痛点。
- **分级 Haptic 触感**：吸附中线 / 安全区 / 节拍点 / 片段边缘触发轻巧 tick（`TextHandleMove`）；执行切分 / 波纹删除 / 定格帧触发干脆确认震感（`LongPress` / `Confirm`）。
- **无障碍与多形态**：横屏、平板与折叠屏展开态（`piWindowWidthDp() >= 600`）自动切换为「左预览舞台 + 右属性抽屉 + 底通栏时间轴」双栏专业布局。

---

## 六、从第一步到最后一步的详细实施手册

---

### Step 0：分支隔离与基线锁定

- **操作**：
  1. 确认 `feat/unified-chromium-webcodecs-studio2-noaccel` 保持 6/6 CI 绿灯与干净工作树；
  2. 从该分支切出新功能分支：`git checkout -b feat/native-hyperframes-studio-editor`；
  3. 后续每个 Phase 完成后单独提交并验证全 6 项 CI，确保底层渲染管线零回退。

---

### Step 1：对齐 1:1 上游标准工程骨架与 `pimedia` 协同命令（治本底座）

**涉及文件**：
- 修改 [`app/src/main/assets/pi-media-v2/pimedia.mjs`](../../app/src/main/assets/pi-media-v2/pimedia.mjs)
- 修改 [`app/src/main/assets/pi-media-v2/skills/hyperframes/SKILL.md`](../../app/src/main/assets/pi-media-v2/skills/hyperframes/SKILL.md)
- 修改 [`app/src/main/assets/pi-media-v2/skills/android-media/SKILL.md`](../../app/src/main/assets/pi-media-v2/skills/android-media/SKILL.md)
- 更新 [`tools/pimedia.test.mjs`](../../tools/pimedia.test.mjs)

**具体步骤**：
1. **升级 `pimedia init` 与 `pimedia add`（1:1 对齐上游 `v0.10.82`）**：
   - `pimedia init` 当传入裸工程名（不含 `/` 且非 `.`/`..`，如 `pimedia init launch-promo`）时，默认解析为 `join(process.cwd(), "videos", name)`；传入 `./foo` 或绝对路径保持原样向下兼容；
   - 自动生成 100% 上游标准目录骨架：
     - `index.html`（对齐 `templates/blank/index.html`：含 `viewport` meta、`id="root" data-composition-id="main"`、初始 `.clip` 与 `window.__timelines["main"]`）；
     - `hyperframes.json`（标准 `$schema`、`registry`、`paths: { blocks: "compositions", components: "compositions/components", assets: "assets" }`、`media: { autoProxy: true }`）；
     - `meta.json`（`{ id, name, createdAt }`）；
     - `compositions/` 与 `assets/` 空目录；
   - `pimedia add` 优先读取当前工程 `hyperframes.json#paths` 决定安装目标路径，并在安装成功后无损原地追加 `registryItems[]`（对齐 `recordProjectRegistryItems`）。
2. **新增 `pimedia history <projectDir> [--since-agent | --limit 20] [--json]`、`pimedia catch-up <projectDir> [--json]` 与 `pimedia clean <projectDir> [--dry-run]`**：
   - `history` 通过 `<projectDir>/.hyperframes/history-id` 读取本机历史库 `log.jsonl`（严格遵循上游 `{ type: "entry", entry: { who: { kind: "person"|"agent"|"outside" }, files[], targets[] } }`）；
   - `catch-up` 读取 `<projectDir>/.hyperframes/app-history.jsonl` + 最近 `person` 改动摘要，供 Pi Agent 在继续精修前第一时间掌握人类手动粗剪内容；
   - `clean` 清理本工程可再生缓存与 `.hyperframes/artifacts/`。
3. **更新 `SKILL.md` 工程协作纪律**：
   - 明确新建视频工程默认使用 `pimedia init <slug>` 落到 `<workspace>/videos/<slug>/` 并自带 `hyperframes.json`；
   - 明确收到 Studio 工程上下文或续做已有工程时必须**原地迭代**，严禁复制 `v2`/`v3` 平行目录；修改前先跑 `pimedia catch-up <dir>` 尊重用户已做的手动粗剪与微调。
4. **验收**：`node tools/pimedia.test.mjs` 补齐 `init`（含 `hyperframes.json` / `meta.json` / `compositions/` / `assets/`）、`add` 路径配置、`history`、`catch-up`、`clean` 单元测试并全部通过。

---

### Step 2：上游 1:1 纯 JS 源码改写内核打包与无头 V8 桥接

**涉及文件**：
- 修改 [`tools/sync-hyperframes.mjs`](../../tools/sync-hyperframes.mjs) → 生成普通文本资产 `app/src/main/assets/studio-editor/hf-studio-core.js`（并在 `upstream-lock.json` 记录 SHA-256，**禁止 `.gz` 后缀**）
- 新增 `tools/test-hf-studio-core.mjs`（纯裸 Node `vm` + 20 行纯 JS `atob`/`btoa` polyfill，逐一验证每个导出函数与参数签名）
- 修改 `gradle/libs.versions.toml` 与 `app/build.gradle.kts`（引入 `androidx.javascriptengine:javascriptengine`，零冷启动开销）
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioEditorModels.kt`
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioSourceCoreBridge.kt`
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioAtomicFileStore.kt`
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioProjectHistory.kt`
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioProjectScanner.kt`
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioTimelineParser.kt`
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioRegistryUnpacker.kt`
- 新增 `app/src/test/kotlin/app/pi/bridge/StudioEditorCoreTest.kt`

**具体步骤**：
1. **在 `tools/sync-hyperframes.mjs` 增加 `hf-studio-core.js` 打包目标**：
   - 封装并导出全局 `__piStudioCore`：
     - 来自 `packages/studio-server/src/helpers/{sourceMutation,sourceStyleMutation,duplicateElement}.ts`：`patchElementInHtml`、`patchLayerOrderInHtml`、`splitElementInHtml`、`trimElementInHtml`、`duplicateElementInHtml`、`removeElementFromHtml`、`removeElementsFromHtml`、`wrapElementsInHtml`、`unwrapElementsFromHtml`、`relinkSplitHalvesInHtml`、`probeElementsInSource`；
     - 来自 `packages/sdk/src/engine/linkedTiming.ts` 与 `packages/parsers/src/variableUsage.ts`：联动时序与变量提取纯函数；
     - 来自 `packages/parsers/src/{hfIds,hfIdAssignment}.ts`：`ensureHfIds`、`assignHfIds`、`mintHfId`；
     - 来自 `packages/parsers/src/{gsapParserAcorn,gsapWriterAcorn}.ts`：全部动画解析、关键帧与运动路径读写函数（含 `setArcPathInScript`、`addMotionPathToScript`）；
     - 来自 `packages/studio/src/utils/{rdpSimplify,velocityEaseFitter}.ts` 与 `packages/studio/src/captions/generator.ts`：`rdpSimplify`、`velocityEaseFitter`、`generateCaptionHtml`；
   - `esbuild --bundle --format=iife --platform=neutral --minify` 打成零 Node `fs` / 零 DOM 依赖的纯 V8 单文件包输出至 `app/src/main/assets/studio-editor/hf-studio-core.js`。
2. **实现 `StudioSourceCoreBridge.kt`（无头 V8 沙箱优先）**：
   - 在 `Dispatchers.IO` 懒加载 `assets/studio-editor/hf-studio-core.js`，打开 Studio 时启动 `androidx.javascriptengine` `JavaScriptIsolate`（~8MB RAM，0 渲染管线），**先注入纯 JS `atob`/`btoa` polyfill** 再装载核心脚本；若设备不支持 `JavaScriptSandbox.isSupported()`，自动无缝回退到预览 WebView 内执行；
   - 提供挂起协程方法，参数签名 100% 与 `tools/test-hf-studio-core.mjs` 实测一致；`close()` 立即释放 Isolate。
3. **实现 `StudioAtomicFileStore.kt`（原子写盘 + 纯 SHA-256 消费去重 + 递归多目录监听 + 崩溃草稿）**：
   - 原子落盘：同目录临时文件 `.tmp` → `fsync` → 原子 `renameTo`；
   - 纯内容 SHA-256 消费型自写去重 + `lastKnownDiskSha256` 基线比对（彻底告别固定 2.5s 时间窗口）；
   - **递归多目录 `ProjectFileWatcher`**：扫描工程根及所有非忽略子目录（`compositions/`、`compositions/components/`、`assets/**` 等），自动过滤 15 个 `PREVIEW_IGNORED_DIRS` 与 `.tmp`，监听 `CLOSE_WRITE | MOVED_TO | DELETE | MOVED_FROM | CREATE`，新建子目录动态挂监听，150ms 尾抖动合并；
   - 实现 `.hyperframes/recovery/<sha256(filePath)>.json` 崩溃恢复草稿读写与外部并发冲突检测。
4. **实现 `StudioProjectHistory.kt`（100% 兼容上游 `history-id` + `<hostHome>/.cache/hyperframes/history/`）**：
   - 工程内仅写 36 字节 `.hyperframes/history-id`（UUID）；
   - 历史仓库落 `File(activeLayout.hostHome, ".cache/hyperframes/history/<history-id>/")`（Ubuntu 即 `<rootfs>/root/.cache/...`，Termux 即 `<termux.home>/.cache/...`；仅当 `hostHome` 未就绪时回退 `appCtx.cacheDir`），严格遵守上游 `historyLog.ts` JSONL Schema（`baseline` / `entry` / `pin`）与全局 32MB 自动折叠裁剪；
   - 支持 `recordPersonStep(...)`、`detectExternalAgentChanges(...)`、`undo(...)`、`redo()`、`restoreTo(entryId)`。
5. **实现 `StudioProjectScanner.kt`、`StudioTimelineParser.kt` 与 `StudioRegistryUnpacker.kt`**：
   - `StudioProjectScanner` 全部走后台线程，严格按 `isHyperframesProject` 扫描与建标准空白工程；
   - `StudioTimelineParser` 复用现有 `StudioTimelineParsingHelpers` + Jsoup，精准解析 `"10s"`/`"400ms"`/`"mm:ss"` 等全部上游时间格式；
   - `StudioRegistryUnpacker` 真实离线解压 `registry-bundle.json.br`，按 `hyperframes.json#paths` 写入模板文件并追加 `registryItems[]`。
6. **验收**：
   - `node tools/test-hf-studio-core.mjs` 裸 V8 契约单测 100% 通过；
   - JVM 单测 `StudioEditorCoreTest.kt` 覆盖扫描器、`PREVIEW_IGNORED_DIRS`、原子落盘、纯 SHA-256 去重、递归监听过滤、时间轴解析、崩溃恢复草稿与上游 Schema 兼容的 Undo/Redo 账本。

---

### Step 3：Live Streaming 实时预览舞台、串行代理转码、单主双模音频与无污染几何桥

**涉及文件**：
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioOverlayGeometryJs.kt`
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioPreviewProxyTranscoder.kt`
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioPreviewAudioEngine.kt`
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioPreviewStage.kt`
- 复用 [`StudioClockCoreJs.kt`](../../app/src/main/kotlin/app/pi/bridge/studio/StudioClockCoreJs.kt)、[`StudioClockSeekJs.kt`](../../app/src/main/kotlin/app/pi/bridge/studio/StudioClockSeekJs.kt)、[`WebViewLocalMediaResponder.kt`](../../app/src/main/kotlin/app/pi/bridge/WebViewLocalMediaResponder.kt)、[`PiWebViewBootstrap.kt`](../../app/src/main/kotlin/app/pi/ui/render/rich/svg/PiWebViewBootstrap.kt)

**具体步骤**：
1. **构建 `StudioOverlayGeometryJs.kt`**：
   - 1:1 移植上游 `domEditOverlayGeometry.ts` + `gsapRuntimeKeyframes.ts` 精简核心；
   - 暴露极薄只读接口给 Kotlin（绝不往用户 DOM 写入任何选择框或控制条）：
     - `__piEditorHitTest(normX, normY)` → 返回命中元素 `data-hf-id`、标签、所属子合成文件、屏幕包围盒、4 个旋转角点（正确合成独立 `rotate` + `transform`）、以及 `gsapControl: { move, resize, rotate }`；
     - `__piEditorMeasureIds(ids[])` → 随时间 seek 或滚动刷新选中元素最新几何；
     - `__piEditorPreviewOffset(hfId, dx, dy, dScale, dRotate)` → 手指拖拽中临时施加视觉偏移（松手落盘后清除），保证 120Hz 零延迟跟手。
2. **构建 `StudioPreviewProxyTranscoder.kt`（串行单任务队列 + 退出必取消）**：
   - 检查 `hyperframes.json#media.autoProxy`（默认 `true`）；
   - 对 4K / HEVC / 10-bit HDR / 长 GOP（>1s）源视频，通过**单任务串行队列**用 Media3 `Transformer` 生成 540p/720p 短 GOP（0.5s keyframe）H.264 代理落 `<appCache>/hyperframes/projects/<id>/transcode-cache/<sha256>.mp4`；关闭 Studio 或切工程立即 `Transformer.cancel()`；
   - 预览期统一经 `WebViewLocalMediaResponder` 的 `pi-local.androidplatform.net` + HTTP `206 Partial Content` Range 无缝返回代理流，**最终导出永远跳过代理直读原片**。
3. **构建 `StudioPreviewAudioEngine.kt`（严格单主出声双模预览音频）**：
   - **纯音轨模式**：Media3 `ExoPlayer` 播放编译后音轨，同时**强制静音预览 WebView 内所有 `<video>`/`<audio>`（杜绝双声回声）**；
   - **FX 实时试听模式（对齐 `useFxAudition`）**：当任意音轨或主总线含 `data-fx-chain` / `fx.*` 时，暂停/静音 ExoPlayer 并切到预览内 Web Audio `AudioContext` + `hf-audio-fx.js` 实时管线，拖动 EQ/混响/压缩滑块实时听声；
   - 播放态 JS `rAF` 驱动本地主时钟（10–15Hz 轻心跳回传 Kotlin），拖动/单帧态切确定性 `__piStudioSeek(ms)`。
4. **构建 `StudioPreviewStage.kt`**：
   - 创建前严格按 `AGENTS.md` 懒调用 `PiWebViewBootstrap.ensureWholeDocumentDraw()`；
   - 严格复用 `WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN`（`https://pi-local.androidplatform.net/...`）与 RFC 9110 `206 Partial Content` 分片服务，并内置离线 GSAP 兜底 shim；
   - 视口按逻辑画布等比缩放至短边 ≤ 720p，外层叠加纯 Compose `Canvas` 安全区参考线（90% 动作安全区 / 80% 标题安全区）；
   - 实现无提示条静默 **Shadow Reload**（无冲突自动无闪烁热更新，锚定 `playheadMs` 与选区，带资源版本号破缓存）+ 直白 **ExternalFileConflictBanner**（`当前内容有新改动，与你未保存的编辑冲突` · `保留我的改动` / `采用 AI 改动`）。

---

### Step 4：Phase 1 交付 — 入口、相册粗剪、真画布直操、120Hz 时间轴、Variables、AI 交接与真实进度导出

> **里程碑目标**：Phase 1 完成后立刻打破黑盒，用户可在手机上完成 **「新建标准工程 → 相册导入（串行短 GOP 代理） → 粗剪（拖/裁/切分/波纹删/解绑/定格/撤回） + 画布真点选/拖位/8向缩放/旋转/裁剪与双击改字 → 调 Variables → 交给 AI 精修（静默实时看着 AI 改画面） → 真实进度条硬件导出至 `renders/` 与相册」** 完整闭环。

**涉及文件**：
- 新增 `app/src/main/kotlin/app/pi/ui/studio/PiStudioState.kt`（不可变 `StateFlow` 状态模型、三态舞台高度机、`PiStudioController` 单例、真实 `PiStudioEngine` `projectDir`/`outputPath`/`timeMs` 与 `MediaJobManager` 实时进度轮询/取消、全员统一 `"AI"`/`"Studio"` 文案）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/PiStudioHost.kt`（挂载在 [`PiRoot.kt`](../../app/src/main/kotlin/app/pi/ui/PiRoot.kt)，仅 `mode != Closed` 时组合 UI）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioProjectListSheet.kt`（后台扫描工程列表 + `+ 新建空白工程` 向导：画幅 9:16/16:9/1:1、帧率、时长）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioTimelinePane.kt`（120Hz 原生 Compose 多轨时间轴：标尺、双指缩放、播放头拖动与磁吸、视频硬件缩略图条、音频硬件波形条与节拍点、Clip 边缘粗手柄裁切、长按拖动 `data-start`/换轨）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioCanvasOverlay.kt`（真 120Hz 画布直操：单指点选、拖拽改位、8 向缩放、顶部旋转柄、4 边蒙版裁剪、悬浮数值胶囊、1px 微调键、双击原位改文字、GSAP 动画归属路由）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioVariablesSheet.kt`（1:1 上游 `VariablesPanel`：文本/颜色/数值/媒体槽位表单，直写 `data-composition-variables` / `data-variable-values` 与 `.hyperframes/render-variables.json`）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioLintAndExportSheets.kt`（真实调用 `PiStudioEngine.check("projectDir" = ...)` 诊断列表点击跳转；真实调用 `PiStudioEngine.startRender` + 订阅 `MediaJobManager` 实时进度与取消，自动刷新 `renders/<jobId>.mp4` + `.meta.json` 成片库、保存相册与桌面便携包导出）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioMediaImporter.kt`（系统 Photo Picker / `MediaLibraryEngine` 多选导入，写入 `<video class="clip">` / `<img>` / `<audio>`，触发异步缩略图/波形/节拍提取与串行短 GOP 代理）
- 轻量接入 5 处现有入口（**严禁在 `remember {}` 主线程做磁盘 IO**，全部走 `LaunchedEffect(Dispatchers.IO)`）：
  - [`ChatTopBar.kt`](../../app/src/main/kotlin/app/pi/ui/screens/ChatTopBar.kt)：`⋯` 命令中心新增 `VideoEngine` 门控卡片
  - [`PiRoot.kt`](../../app/src/main/kotlin/app/pi/ui/PiRoot.kt)：挂载 `PiStudioHost`，并处理最小化上下文芯片与「让 AI 改」消息注入
  - [`PiToolMediaCard.kt`](../../app/src/main/kotlin/app/pi/ui/blocks/PiToolMediaCard.kt)：新增「在 Studio 编辑」动作（异步探测工程根）
  - [`WorkspaceViewer.kt`](../../app/src/main/kotlin/app/pi/ui/screens/WorkspaceViewer.kt)：打开 HyperFrames `.html` 时显示「Studio 打开」（异步探测）
  - [`PiMemoryTrimmer.kt`](../../app/src/main/kotlin/app/pi/ui/PiMemoryTrimmer.kt)：接入 Studio 缩略图/波形缓存裁剪回调

**核心粗剪操作明细（全部 1:1 调 `StudioSourceCoreBridge` 写标准源码）**：
- 插入媒体（视频/图片/音频）、拖动改 `data-start`、多选批量移动、拉手柄裁 `data-in`/`data-out`/`data-duration`；
- **单轨切分**（`splitElementInHtml`）与 **全轨一刀切**（批量 `splitElementInHtml`）；
- **波纹删除（Ripple Delete）**、**音画解绑 / 重连**（`relinkSplitHalvesInHtml` + `linkedClipPreferences`）；
- **定格帧**（`MediaLibraryEngine.frames(exact = true)` 抽当前精确帧存进官方标准 `assets/freeze/<id>-<time>-<token>.png`，自动插入定时 `<img>` 并顺延后半段）；
- 复制、删除（`removeElementFromHtml`）、编组/解组（`wrapElementsInHtml`/`unwrapElementsFromHtml`）、轨道隐藏（`data-hidden`）/ 静音（`muted` / `data-has-audio="false"`）；
- 持久化多步 Undo / Redo（`StudioProjectHistory`，拇指控制条一键撤回/重做）与崩溃草稿自动恢复（`.hyperframes/recovery/`）；
- **「✨ 交给 AI 精修」**：最小化工作台为轻芯片（或在工作台内弹出紧凑 AI 指令条），发给 Pi Agent 的消息自动附带结构化上下文（工程目录、当前 `playheadMs`、选中 `data-hf-id` 列表、最近 `person` 改动摘要），并同步记录到 `.hyperframes/app-history.jsonl`。

---

### Step 5：Phase 2 交付 — 完整画布变换/蒙版裁剪、GSAP 关键帧 & 触控运动路径录制

> **里程碑目标**：把手机触摸屏变成比鼠标更好用的动效画笔——完整 8 向缩放/旋转/4 边蒙版裁剪、GSAP 关键帧时间轴，以及**单指按住播放直接手绘录制的运动路径**。

**涉及文件**：
- 增强 `app/src/main/kotlin/app/pi/ui/studio/StudioCanvasOverlay.kt`（补齐 `ArcPathControls` 弧线控制点、中线/安全区/节拍磁吸线 + 分级触感）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioStyleAndMaskSheet.kt`（字体/字号/字重/字距/颜色/透明度/圆角/阴影/裁剪与 4 边蒙版 inset 编辑 `propertyPanelFlatMaskInsetRows`/`z-index` 层级/替换素材）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioGsapKeyframeSheet.kt`（展示选中元素 GSAP 动画卡片、菱形关键帧节点、在播放头插帧/删帧/拖帧/改缓动，调用 `gsapWriterAcorn` 精确落盘）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioMotionPathRecorder.kt`（1:1 对齐上游 `GestureRecordControl` + `MotionPathOverlay`：按住录制随播放头实时拖动元素，松手调用上游 `rdpSimplify` + `velocityEaseFitter` 自动拟合平滑曲线与速度缓动并写入 `addMotionPathToScript`）

---

### Step 6：Phase 3 交付 — 全套专业面板 1:1 对齐上游（含节拍卡点与实时音频 FX 试听）

> **里程碑目标**：将上游桌面端所有专业创作面板完整手机原生化，全部运行于「半屏精修态」抽屉（上方 36% 实时预览永不遮挡）。

**涉及文件**：
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioCatalogAndSfxSheet.kt`：
  - 离线 25ms 搜索并一键插入 461 个官方组件/块/示例（遵循 `hyperframes.json#paths` 并更新 `registryItems`）与 19 个离线音效（点击即试听并一键入音轨）。
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioCaptionsSheet.kt`：
  - 1:1 对齐上游 `CaptionTimeline` / `CaptionPropertyPanel` / `CaptionAnimationPanel`，支持字幕分段列表、时间轴微调、13 套预设样式与入场动效切换。
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioColorAndVfxSheet.kt`：
  - 1:1 读写官方 `data-color-grading` JSON（曝光/对比度/饱和度/色温/色调、Lift-Gamma-Gain 三色轮、RGB 曲线、二级 HSL、3D `.cube` LUT 选择器、模糊/Bloom/颗粒）与 `data-vfx-chain`（`fractalNoise` / `displacementMap` / `lumaMatte` / `noise` / `waveWarp`）；
  - 内置轻量级实时**亮度/RGB 示波器与直方图**（对齐上游 `propertyPanelColorScopes.tsx`）。
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioAudioAndBeatSheet.kt`：
  - 音量（`0..3.98`）、淡入淡出、倍速（`data-playback-rate`）、自动闪避（`data-auto-duck`）、`<hf-audio-group>` 分组，以及 `data-fx-chain`（EQ、压缩、混响、延迟、滤波器）**实时 Web Audio 听声调节**；
  - **节拍卡点与响度视图**（对齐上游 `beatEditing` / `peakMap` / `loudness`）：直接复用 `MediaLibraryEngine.analyze_audio` 输出的 ITU-R BS.1770-5 LUFS 与 Spectral-Flux BPM 节拍，在时间轴标尺渲染节拍磁吸标记，支持「按节拍自动对齐片段 / 按节拍批量切分」。
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioMotionBlurSheet.kt`：
  - 读写 `data-motion-blur="on|off"`、`data-motion-blur-shutter`、`data-motion-blur-samples`（手机默认推荐 8）、`data-motion-blur-working-space`（`srgb`/`linear`），以及节点级局部豁免 `data-motion-blur="off"`。
- **子合成钻取编辑**：
  - 点击时间轴或画布里的 `[data-composition-src]` 子合成，顶栏面包屑压入 `main › scene-01`，预览与时间轴自动切到该子合成局部坐标并直接编辑对应 `compositions/scene-01.html`，点面包屑秒回根合成。

---

### Step 7：Phase 4 交付 — 特色视图、多形态适配与收官

**涉及文件**：
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioStoryboardView.kt`（1:1 对齐上游 `StoryboardBoardView`：卡片网格预览所有场景与关键帧、快捷重排与审批）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioSlideshowSheet.kt`（1:1 对齐上游 `SlideshowPanel`：编辑 `<script type="application/hyperframes-slideshow+json">` 幻灯片顺序、片段时间点 `fragments`、热点跳转、演讲备注 `notes`，支持一键导出 PDF / 幻灯片静态图）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioRendersSheet.kt`（扫描 `renders/` 目录及 `*.meta.json`，查看本工程历史导出成片、播放回看、分享与写入系统相册）
- **多形态自适应**：横屏、平板与折叠屏展开态（`piWindowWidthDp() >= 600`）自动切换为「左预览舞台 + 右属性抽屉 + 底通栏时间轴」双栏专业布局。
- **可选扩展**：基于 Google ML Kit Subject Segmentation 补齐上游 `backgroundRemovalJob` 的纯离线人像前景抠图能力，结果按上游标准写入 `assets/cutouts/<slug>-cutout.png`（按需动态依赖，不影响基础包体积与冷启动）。

---

### Step 8：全链路验证矩阵与防回退硬门禁

每个 Phase 合并前必须逐项通过以下验证，缺一不可：

1. **静态与冷启动硬门禁（严禁破坏 `AGENTS.md` 红线）**：
   - `python3 tools/check-nested-comments.py`
   - `bash tools/check-android-apis.sh`（严格 API 26 兼容）
   - `node tools/check-i18n.mjs`（所有 Studio UI 文案 100% `tr("中文", "English")`）
   - `node tools/check-startup-perf.mjs`（验证 `PiApplication.onCreate()` 依然 0 WebView、无头模式 0 初始化成本）
2. **契约与单元测试**：
   - `node --test tools/pimedia.test.mjs`（含 `init` 标准目录/文件、`hyperframes.json`、`add`、`history`、`catch-up`、`clean`、`lint`）
   - `node --test tools/test-hf-studio-core.mjs`（纯裸 V8 `vm` + 纯 JS `atob`/`btoa` polyfill，逐一验收 `assets/studio-editor/hf-studio-core.js` 全部导出函数与参数签名）
   - `./gradlew :protocol:test :app:testDebugUnitTest`（含 `StudioEditorCoreTest` + 既有 `StudioHyperFramesParityTest` 与 `StudioUnifiedWebCodecsTest`）
3. **跨平台 1:1 互通实测**：
   - 将手机端新建并编辑后的 `<workspace>/videos/<slug>/` 目录原样拷到桌面端，验证官方 `npx hyperframes check`、`npx hyperframes preview`、`npx hyperframes render`、`npx hyperframes add`、`npx hyperframes catch-up` 全部 0 报错直接识别运行。
4. **真机端到端场景实测清单**：
   - 无头回归：关闭 `VideoEngine` 与开启 `VideoEngine` 未点开 Studio 时，冷启动耗时与内存占用对比基线 0 回退；
   - 粗剪与代理闭环：相册导入 3 段 4K HEVC 实拍（含人声）+ 1 首 BGM → 自动后台代理后顺滑正倒拖 → 一刀切 + 波纹删 + 解绑 + 定格帧（落 `assets/freeze/`） + 撤回重做 → 交给 AI 加字幕转场调色 → Shadow Reload 无闪屏 → 全分辨率原片硬件导出至 `renders/` 无错帧、无音画错位、无 OOM；
   - 实时音频 FX 闭环：拖动 `data-fx-chain` EQ/混响滑块实时听到声音变化，导出成品与预览听感一致；
   - 画布直操与运动路径：含旋转 + GSAP 动画的元素拖拽/缩放/旋转/双击改字/手绘运动路径录制，选框 0 漂移、重开工程与最终导出像素位置完全一致；
   - 内存回收：关闭 Studio 后通过 Memory Profiler / `adb shell dumpsys meminfo` 确认唯一预览 WebView、`JavaScriptIsolate` 及缩略图/波形内存缓存全部释放。
5. **GitHub Actions 全 6 项 CI 全绿**：
   - `tawcroot`、`SDK Host`、`Static safety guards`、`JVM unit tests`、`APK modern36`、`APK sideload28` 全部 `success`。
