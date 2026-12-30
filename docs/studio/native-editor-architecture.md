# Pi Android 原生 HyperFrames Studio 编辑器架构与完整实施规范

> **基准版本**：
> - 上游标准：`heygen-com/hyperframes@v0.10.82`（`packages/studio`、`packages/studio-server`、`packages/parsers`、`packages/core`）
> - Pi Android 渲染底座：`feat/unified-chromium-webcodecs-studio`（已达成 `v0.10.82` 渲染/编译/运行时 1:1 补齐并通过全 6 项 CI）
> - 定位：**零独立进程、默认 100% 无头、文件系统即唯一事实源、1:1 上游源码改写语义 + 手机原生 Jetpack Compose 触控工作台**

---

## 一、核心目标与第一性原理红线

当前 Pi Android 已具备完整的 3-Tier Media3 硬件渲染与统一 Chromium + WebCodecs `v0.10.82` 合成能力，但创作与微调仍是**纯聊天黑盒**。本方案将上游 HyperFrames Studio 的全部核心语义 1:1 移植到手机端，实现 **「相册导入粗剪 ↔ AI 精修包装 ↔ 手机触控微调 ↔ 硬件极速导出」** 的完整闭环。

整个设计严守以下 **5 条第一性原理红线**（与 `AGENTS.md` 完全对齐）：

1. **零独立进程、零常驻后台 Service**：
   - 不在 PRoot 容器里多拉独立 Node.js `studio-server` 守护进程（避免白吃 80–140MB 物理内存与 300–800ms 冷启动），也绝不占用 Pi Agent 单线程 `sdk-host` 的事件循环。
   - 上游源码改写核心（`sourceMutation`、`hf-ids`、`gsapWriterAcorn`、`@hyperframes/lint`）全部基于纯 JS 依赖（`linkedom`、`parse5`、`postcss`、`acorn`，零 C++ 原生插件），通过 `esbuild` 打包成单文件离线包 `hf-studio-core.js`，**仅在工作台打开期间**运行于编辑器内部轻量计算 JS 上下文中；文件 I/O、持久化撤销、缩略图/波形、硬件导出全部走 **Kotlin 原生 I/O + Media3 硬件**。
2. **默认 100% 无头模式，冷启动 0ms / 平时 0MB**：
   - 编辑器严格绑定 **「设置 → 设备能力 → 硬件视频引擎（`DeviceCapability.VideoEngine`）」**，与现有的 **内置浏览器（`DeviceCapability.GpuRenderer` + `AgentBrowserHost`）** 保持完全对称的双态设计。
   - 关闭 `VideoEngine` 时零入口、零工具、零 token；开启 `VideoEngine` 后默认依然保持纯无头模式，绝不自动弹窗、绝不预热 WebView（严守 `AGENTS.md` 冷启动 0 WebView 门禁）。
   - 关闭工作台立刻销毁预览 WebView、释放 JS 计算上下文并清空缩略图/波形缓存（全部接入 `PiMemoryTrimmer`）。
3. **文件系统即唯一事实源（0 影子数据库、0 复杂注册表）**：
   - 不建 `studio_projects.json`、不挂 `DeviceBridgeRouter` 监听记账、不维护跨会话映射状态机。
   - 与 Git（`.git`）和 Node（`package.json`）同构：**任意包含带 `data-composition-id` 的 `index.html` 的目录，就是一个 HyperFrames 工程**。
   - 从源头规范创建方式：无论人手工新建还是 AI 创建新项目，统一落在 `<当前工作区>/videos/<slug>/` 下标准目录结构，且要求原地迭代（历史由 `.hyperframes/` 管，严禁另建 `v2`/`v3` 平行副本）。
4. **1:1 上游语义优先，绝不重复造轮子**：
   - HTML/CSS 无损局部改写、元素 `data-hf-id` 分配、单/全轨切分、编组/解组、GSAP Acorn AST 关键帧与位移改写、CSS `rotate`+`transform` 几何测量、`.hyperframes/history/` 账本语义全部**原样复用或 1:1 对照上游源码**，产出的工程目录拷回桌面用官方 `npx hyperframes preview` 可无缝打开。
5. **现有渲染导出底座零推倒重来**：
   - 已完成的 `app/src/main/kotlin/app/pi/bridge/studio/` 全部能力（3-Tier 路由、WebCodecs、Tile Atlas、Span-Aware Smart Rendering、Sub-Composition、VFX、Color Grading、Web Audio FX、GL Motion Blur）**100% 复用**，不重构、不降级。

---

## 二、统一工程目录规范（从源头治理“AI 乱放文件”）

```text
<当前工作区>/videos/<slug>/
├── index.html              # 根合成（必须包含 data-composition-id="root"）
├── compositions/           # 场景子合成（<template> 封装，通过 data-composition-src 挂载）
│   ├── scene-01.html
│   └── scene-02.html
├── assets/                 # 本地导入或引用的素材/字体（大视频支持外部安全引用，避免翻倍占存储）
└── .hyperframes/           # 官方兼容的本地编辑状态与持久化历史
    ├── history/
    │   ├── log.jsonl       # 每次操作记录（id, at, who: "human"|"ai", summary, changes[]）
    │   └── blobs/          # 内容寻址文本快照（SHA-256，仅存文本源码不存几百 MB 视频）
    └── selection.json      # 最近选区与播放头状态（供 AI/pimedia 直接读取）
```

### 工程发现规则（简单到极致）
- 打开 Studio 列表页时，Kotlin 在 IO 线程做一次极速扫描（通常 `< 15ms`，跳过 `node_modules` / `.git` / `build` / `.pi`）：
  1. 若 `<workspace>/index.html` 自身含 `data-composition-id`，将其列入首项；
  2. 扫描 `<workspace>/videos/*/`（及当前工作区深度 ≤ 2 的子目录），凡 `index.html` 前 4KB 包含 `data-composition-id` 的目录即为有效工程，按 `lastModified` 倒序展示；
  3. 保持对单 `.html` 文件的无头兼容：从 `WorkspaceViewer` 打开任意带 `data-composition-id` 的独立 `.html` 文件时，也可直接以该文件为入口进入 Studio 编辑。
- **单工程焦点原则**：进入任意工程后，工作台像剪映/VS Code 一样只盯这一个目录（1 个 `FileObserver`），绝不被外部其他目录变动打断；顶栏标题支持一键下拉切换其他工程或 `+ 新建`。

---

## 三、总体四层架构与模块映射

```text
┌─────────────────────────────────────────────────────────────────────────┐
│ Layer 1 · Jetpack Compose 手机原生工作台（app/pi/ui/studio/）           │
│  · PiStudioHost：挂载在 PiRoot.kt（与 AgentBrowserHost 同级按需覆盖层） │
│  · 竖屏四段式单手布局（横屏/折叠屏自动双栏），Material 3 + tr() + 触感  │
│  · 原生 120Hz Canvas：画布选中/缩放/旋转/裁剪/磁吸覆层 + 多轨时间轴     │
│  · 底部半屏抽屉（Half-Sheet）：调参数时上方 60fps 预览始终可见          │
├─────────────────────────────────────────────────────────────────────────┤
│ Layer 2 · 双时钟实时预览舞台（Preview Stage）                           │
│  · 画面：1 个按需 WebView，复用 StudioClockCoreJs + StudioClockSeekJs   │
│          + WebCodecs 视频管线（视口上限短边 ≤ 720p 防发热 OOM）         │
│  · 音频：Media3 ExoPlayer 多轨音频主时钟（播放态按音频位置驱动 60fps    │
│          Choreographer seek；拖动 scrub 态走确定性 __piStudioSeek）     │
│  · 几何桥：极薄注入脚本（1:1 对齐上游 domEditOverlayGeometry.ts），     │
│            只做命中测试与矩阵坐标上报，绝不往用户 DOM 写入编辑 Chrome   │
├─────────────────────────────────────────────────────────────────────────┤
│ Layer 3 · 上游 1:1 源码改写与历史内核（app/pi/bridge/studio/editor/）   │
│  · hf-studio-core.js（由 tools/sync-hyperframes.mjs 从上游直出打包）：  │
│    sourceMutation + sourceStyleMutation + hf-ids + gsapWriterAcorn      │
│  · StudioSourceCoreBridge.kt：轻量 V8 上下文调用纯 JS 改写（2~8ms/次）  │
│  · StudioAtomicFileStore.kt：Kotlin 原生原子写盘 + own-write token      │
│  · StudioProjectHistory.kt：持久化 Undo/Redo + human/ai 账本            │
│  · 复用现有硬件底座：                                                   │
│    MediaLibraryEngine（相册/探针/缩略图/波形/定格帧）                   │
│    PiStudioEngine（3-Tier Media3 硬件渲染导出 + 校验）                  │
├─────────────────────────────────────────────────────────────────────────┤
│ Layer 4 · 人机双向协同闭环（Pi Agent ↔ Studio）                         │
│  · pimedia 新增 `pimedia history` 与 `pimedia catch-up` 子命令          │
│  · Studio 悬浮「✨ 交给 AI 精修」条 & 最小化芯片：发送消息时自动附带    │
│    projectDir + playheadMs + selectedHfIds + 最近 human 改动摘要        │
│  · AI 改完写盘 → FileObserver 识别非 own-write → 无闪烁 Shadow Reload   │
└─────────────────────────────────────────────────────────────────────────┘
```

### 上游 1:1 源码对照清单（基于 `heygen-com/hyperframes@v0.10.82`）

| 能力模块 | 上游源文件（实盘核对） | Pi Android 落地方案 | 1:1 保真度 |
| --- | --- | --- | --- |
| HTML/CSS 无损改写、切分、裁切、删改、编组、图层序 | `packages/studio-server/src/helpers/sourceMutation.ts`（`patchElementInHtml`, `patchLayerOrderInHtml`, `splitElementInHtml`, `trimElementInHtml`, `removeElementFromHtml`, `removeElementsFromHtml`, `wrapElementsInHtml`, `unwrapElementsFromHtml`, `relinkSplitHalvesInHtml`）+ `sourceStyleMutation.ts` | `esbuild` 原样打包进 `runtime/hf-studio-core.js` | **100% 原版代码** |
| 稳定元素 ID 分配 | `packages/parsers/src/hf-ids` + `packages/studio-server/src/helpers/hfIdPersist.ts`（`ensureHfIds`, `assignHfIds`, `mintHfId`） | 原样打包进 `runtime/hf-studio-core.js` | **100% 原版代码** |
| GSAP 感知与关键帧改写 | `packages/parsers/src/gsapWriterAcorn.ts`（`updateAnimationInScript`, `shiftPositionsInScript`, `retimeClipTweensInScript`, `addKeyframeToScript`, `updateKeyframeInScript`, `moveKeyframeInScript`, `removeKeyframeFromScript`, `convertToKeyframesFromScript`, `splitAnimationsInScript`, `setArcPathInScript`, `addMotionPathToScript` 等） | 原样打包进 `runtime/hf-studio-core.js` | **100% 原版代码** |
| GSAP 运行时归属判断 | `packages/studio/src/hooks/gsapRuntimeKeyframes.ts`（`readRuntimeKeyframes`, `scanAllRuntimeKeyframes`, `gsapWritesChannels`, `editsPlainCss`, `editsPlainCssSettled`） | 打包进预览几何桥 JS（`StudioOverlayGeometryJs.kt`） | **100% 原版语义** |
| 画布选框几何测量（含独立 `rotate`） | `packages/studio/src/components/editor/domEditOverlayGeometry.ts`（`resolveDomEditCoordinateScale`, `orientedVisibleOverlayRect`, `elementCornerOverlayPoints`, `orientedGroupAwareOverlayRect`, `resolveElementForOverlay`） | 1:1 移植进预览几何桥 JS，结果回传给 Compose Canvas 绘制 | **100% 原版公式** |
| 官方规则诊断 | `@hyperframes/lint` | 直接复用已打包的 `runtime/hf-lint.mjs.br`（也可同步暴露给 `hf-studio-core.js`） | **100% 原版代码** |
| 持久化 Undo/Redo 与人机账本 | `packages/studio-server/src/history/{projectHistory,historyLog,blobStore}.ts` | Kotlin 原生实现兼容 `.hyperframes/history/{log.jsonl,blobs/}` + `UNDO_MODES`（`just-this`, `back-to-before`），记录 `who: "human" \| "ai"` | **1:1 兼容语义** |
| 媒体探针、缩略图、波形、定格帧、硬件导出 | `packages/studio-server/src/routes/{media,thumbnail,waveform,peaks,freezeFrame,render}.ts` | 直接复用 Kotlin 原生 `MediaLibraryEngine` + `PiStudioEngine`（Media3 硬件） | **安卓硬件加速（快 5–10×）** |
| 背景移除 / 人像抠图 | `packages/studio-server/src/helpers/backgroundRemovalJob.ts` | Phase 4 可选接入 Google ML Kit Subject Segmentation 纯离线实现 | **移动端离线等价替代** |

---

## 四、已提前排雷的 6 个核心技术暗坑

1. **实时预览音画同步（Dual-Clock Stage）**：
   - 离线渲染走慢速逐帧截 OES，而编辑器预览需要 60fps 实时播放 + 实时听声。
   - **解法**：**停止/拖动（Scrub）态**直接调确定性 `__piStudioSeek(ms)`；**播放（Play）态**使用 Media3 `ExoPlayer` 播放项目组合音轨作为主时钟，`Choreographer` 每帧读 `exoPlayer.currentPosition` 驱动画面 seek（若无音轨则使用 `SystemClock.uptimeMillis()` 步进），天然保证多轨混音、淡入淡出、倍速与画面毫秒对齐。
2. **CSS 独立 `rotate` 属性不进入 `getComputedStyle(el).transform`**（上游 `packages/studio/AGENTS.md` 明确列为头号陷阱）：
   - 预览几何桥 1:1 移植上游 `domEditOverlayGeometry.ts`，组合顺序严格为：独立 `translate` / `rotate` / `scale` 在前，`transform` 矩阵在后，确保原生 Compose 选中框/旋转柄与 WebView 渲染像素 0px 漂移。
3. **己方写盘导致画面闪屏重载（Own-Write Echo）**：
   - 每次由 Studio 发起的文件写入都写入单调递增的 `ownWriteToken` 与文件校验哈希；`FileObserver` 收到 `CLOSE_WRITE` 时匹配到己方写入直接丢弃，绝不重载预览；仅当外部（Pi Agent 改代码）修改文件，且当前**没有进行中的手指拖拽手势**时，才执行无闪烁影子重载（Shadow Reload）。
4. **GSAP 动画元素拖拽失效与批量重绘**：
   - 手指按下时查询预览几何桥的 `editsPlainCss(el, gesture)`：静态元素走 `patchElementInHtml`，受 GSAP 动画控制的元素走 `gsapWriterAcorn` 写关键帧或整体位移；多元素批量修改先合并提交再单次 seek 重绘（避免上游提到的逐个 seek 闪跳）。
5. **手机 4K/HEVC 预览防发烫与防 OOM**：
   - 预览 WebView 画布默认按视口上限缩放（短边 ≤ 720p，如 1080×1920 预览渲染为 540×960 或 720×1280，通过 `resolveDomEditCoordinateScale` 精确换算回 1080×1920 逻辑坐标），最终导出时才走全分辨率硬件编码；
   - 缩略图胶片条与波形按可见时间窗懒加载，设固定内存上限 LRU（默认 ≤ 24MB），并注册进 `PiMemoryTrimmer`（`onTrimMemory` / `onLowMemory` / `onSessionReplaced` 立即回收）。
6. **相册大视频导入零翻倍占空间**：
   - 从安卓相册导入 500MB 的 4K 实拍时，默认记录稳定可用路径 / `content://` URI（与现有 `WebViewLocalMediaResponder` + `MediaPathResolver` 完全打通），导入 0 等待、不复制数百 MB 冗余副本；仅在用户主动点「导出便携工程包」时才将外链媒体打包进 `assets/`。

---

## 五、手机端入口设计与 UI/UX 布局规范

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

### 5.2 手机竖屏单手四段式工作台（横屏 / 折叠屏自动双栏）

```text
┌──────────────────────────────────────────────────────────┐
│ 顶部栏 48dp: [↓ 最小化/关闭] [工程名 ▾ / 子合成面包屑]     │
│              [↶ 撤销] [↷ 重做] [● Lint] [导出]           │
├──────────────────────────────────────────────────────────┤
│                                                          │
│           实时预览舞台（约 42% 屏高，深中性画布）         │
│    · 单指点选/拖拽 · 双指缩放/旋转 · 双击原位改文字      │
│    · 原生 Compose 选中框 + 8向手柄 + 旋转柄 + 磁吸线     │
│    · 右上轻胶囊：[安全区] [1:1复位] [✨ 让 AI 改这个]     │
│                                                          │
├──────────────────────────────────────────────────────────┤
│ 播放控制条 44dp: [▶] 00:02.40/00:10.00 (-1f/+1f) [✂切分] [❄定格]│
├──────────────────────────────────────────────────────────┤
│ 原生 120Hz 多轨时间轴（约 32% 屏高，支持双指捏合缩放）    │
│  [主场景/子合成轨] ▓▓▓▓▓▓▓ 场景1 ▓▓▓▓▓│▓▓▓▓ 场景2 ▓▓▓▓  │
│  [视频轨]         [🎞️ 硬件缩略图胶片条，两侧粗手柄裁切]  │
│  [图形/字幕轨]    [标题]   [字幕1][字幕2]                │
│  [音频轨]         [∿∿∿∿∿ 硬件音频波形 ∿∿∿∿∿]             │
├──────────────────────────────────────────────────────────┤
│ 底部一级工具栏（点选弹半屏抽屉 Half-Sheet，永不遮死画布） │
│ [素材/导入][变量][文本/样式][字幕][调色/VFX][音频][动效][✨AI]│
└──────────────────────────────────────────────────────────┘
```

---

## 六、从第一步到最后一步的详细实施手册

---

### Step 0：分支隔离与基线锁定

- **操作**：
  1. 确认 `feat/unified-chromium-webcodecs-studio` 保持 6/6 CI 绿灯与干净工作树；
  2. 从该分支切出新功能分支：`git checkout -b feat/native-hyperframes-studio-editor`；
  3. 后续每个 Phase 完成后单独提交并验证全 6 项 CI，确保底层渲染管线零回退。

---

### Step 1：统一工程创建规范与 `pimedia` 历史命令（治本底座）

**涉及文件**：
- 修改 [`app/src/main/assets/pi-media-v2/pimedia.mjs`](../../app/src/main/assets/pi-media-v2/pimedia.mjs)
- 修改 [`app/src/main/assets/pi-media-v2/skills/hyperframes/SKILL.md`](../../app/src/main/assets/pi-media-v2/skills/hyperframes/SKILL.md)
- 修改 [`app/src/main/assets/pi-media-v2/skills/android-media/SKILL.md`](../../app/src/main/assets/pi-media-v2/skills/android-media/SKILL.md)
- 更新 [`tools/pimedia.test.mjs`](../../tools/pimedia.test.mjs)

**具体步骤**：
1. **升级 `pimedia init`**（`pimedia.mjs` L833）：
   - 当传入裸工程名（不含 `/` 且非 `.` / `..`，例如 `pimedia init launch-promo`）时，默认解析为 `join(process.cwd(), "videos", name)`；传入 `./foo` 或绝对路径时保持原样向下兼容；
   - 自动创建标准目录骨架：`index.html`、`compositions/`、`assets/`；
   - 在生成模板的根元素与初始元素上带有规范 `data-composition-id="root"` 与 `data-hf-id`。
2. **新增 `pimedia history <projectDir> [--since-ai | --limit 20] [--json]` 与 `pimedia catch-up <projectDir> [--json]`**：
   - 直接读取 `<projectDir>/.hyperframes/history/log.jsonl` 与 `.hyperframes/selection.json`；
   - 输出最近由 `who: "human"` 产生的文件/元素变更摘要与当前播放头/选区，供 Pi Agent 在继续修改前第一时间掌握人类精调内容。
3. **更新 `SKILL.md` 工程协作纪律**：
   - 明确新建视频工程默认使用 `pimedia init <slug>` 落到 `<workspace>/videos/<slug>/`；
   - 明确收到 Studio 工程上下文或续做已有工程时必须**原地迭代**，严禁复制 `v2`/`v3` 平行目录；修改前先读 `pimedia catch-up <dir>` 尊重用户已做的手动粗剪与微调。
4. **验收**：`node tools/pimedia.test.mjs` 补齐 `init` 默认路径、`history`、`catch-up` 单元测试并全部通过。

---

### Step 2：上游 1:1 源码改写内核打包与 Kotlin 原生桥接

**涉及文件**：
- 修改 [`tools/sync-hyperframes.mjs`](../../tools/sync-hyperframes.mjs) → 生成 `app/src/main/assets/pi-media-v2/runtime/hf-studio-core.js`（并在 `upstream-lock.json` 记录 SHA-256）
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioSourceCoreBridge.kt`
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioAtomicFileStore.kt`
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioProjectHistory.kt`
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioProjectScanner.kt`
- 新增 `app/src/test/kotlin/app/pi/bridge/StudioEditorCoreTest.kt`

**具体步骤**：
1. **在 `tools/sync-hyperframes.mjs` 增加 `hf-studio-core.js` 打包目标**：
   - 以轻量入口封装并导出全局 `window.__piStudioCore`：
     - 来自 `packages/studio-server/src/helpers/sourceMutation.ts`：`patchElementInHtml`、`patchLayerOrderInHtml`、`splitElementInHtml`、`trimElementInHtml`、`removeElementFromHtml`、`removeElementsFromHtml`、`wrapElementsInHtml`、`unwrapElementsFromHtml`、`relinkSplitHalvesInHtml`、`probeElementsInSource`；
     - 来自 `packages/parsers/src/hf-ids`：`ensureHfIds`、`assignHfIds`、`mintHfId`；
     - 来自 `packages/parsers/src/gsapWriterAcorn.ts`：全部动画与关键帧读写函数；
     - 来自 `@hyperframes/core`：变量声明解析与安全属性校验；
   - `esbuild --bundle --format=iife --platform=browser --minify` 打成纯浏览器/V8 单文件包（零 Node `fs` / 零 C++ 插件）。
2. **实现 `StudioSourceCoreBridge.kt`**：
   - 仅在 Studio 工作台打开时懒初始化一个 1×1 无渲染轻量 JS 计算 `WebView`（不加载网络、不建 GPU Surface、加载 `file:///android_asset/...` 内的 `hf-studio-core.js` + `hf-lint.mjs`）；
   - 提供挂起协程方法：`ensureHfIds(html)`、`patchElement(html, target, patch)`、`splitElement(html, target, splitSec)`、`trimElement(...)`、`removeElements(...)`、`wrapElements(...)`、`patchLayerOrder(...)`、`mutateGsap(script, op)`、`runLint(html, filesMap)`；
   - `close()` 时立刻 `destroy()` 释放。
3. **实现 `StudioAtomicFileStore.kt`（原子写盘 + `own-write token`）**：
   - 写入流程：写同目录临时文件 `.tmp` → `fsync` → 原子 `renameTo`；
   - 维护 `Map<String, OwnWriteRecord>`（记录最近己方写入的文件 SHA-256 与时间戳），供 `FileObserver` 识别并吞掉己方回声事件，杜绝闪屏重载。
4. **实现 `StudioProjectHistory.kt`（兼容上游 `.hyperframes/history/`）**：
   - 文本源码（`.html` / `.css` / `.js`）按 SHA-256 去重存入 `.hyperframes/history/blobs/`，每步原子追加一行 JSON 到 `log.jsonl`（字段：`id`, `at`, `who: "human"|"ai"`, `label`, `changes: [{path, beforeHash, afterHash}]`）；
   - 支持 `recordHumanStep(...)`、`detectExternalAiChanges(...)`（打开或热刷新时把 AI 改动记为 `who: "ai"`）、`undo()`、`redo()`、`restoreTo(entryId)`、全局磁盘配额自动裁剪（默认上限 32MB，永不吃爆手机存储）。
5. **实现 `StudioProjectScanner.kt`**：
   - 遵循文件系统即唯一事实源：极速扫描 `<workspace>/index.html`、`<workspace>/videos/*/` 及深度 ≤ 2 的有效 HyperFrames 目录，解析基础元数据（分辨率、fps、时长、修改时间），并提供 `createBlankProject(workspaceDir, slug, width, height, fps, durationSec)`。
6. **验收**：
   - Node.js 实测 `hf-studio-core.js` 对真实 HTML/GSAP 执行 `ensureHfIds`、`patchElementInHtml`、`splitElementInHtml`、`trimElementInHtml`、`addKeyframeToScript` 的精准输出；
   - JVM 单测 `StudioEditorCoreTest.kt` 覆盖扫描器、原子落盘、`own-write token` 去重、Undo/Redo 与 `human`/`ai` 账本轮转。

---

### Step 3：双时钟实时预览舞台与无 DOM 污染几何桥

**涉及文件**：
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioOverlayGeometryJs.kt`
- 新增 `app/src/main/kotlin/app/pi/bridge/studio/editor/StudioPreviewAudioClock.kt`
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioPreviewStage.kt`
- 复用 [`StudioClockCoreJs.kt`](../../app/src/main/kotlin/app/pi/bridge/studio/StudioClockCoreJs.kt)、[`StudioClockSeekJs.kt`](../../app/src/main/kotlin/app/pi/bridge/studio/StudioClockSeekJs.kt)、[`StudioClockWebCodecsJs.kt`](../../app/src/main/kotlin/app/pi/bridge/studio/StudioClockWebCodecsJs.kt)、[`WebViewLocalMediaResponder.kt`](../../app/src/main/kotlin/app/pi/bridge/studio/WebViewLocalMediaResponder.kt)、[`PiWebViewBootstrap.kt`](../../app/src/main/kotlin/app/pi/ui/render/rich/svg/PiWebViewBootstrap.kt)

**具体步骤**：
1. **构建 `StudioOverlayGeometryJs.kt`**：
   - 1:1 移植上游 `domEditOverlayGeometry.ts` + `gsapRuntimeKeyframes.ts` 精简核心；
   - 暴露极薄只读接口给 Kotlin（绝不往用户 DOM 写入任何选择框或控制条）：
     - `__piEditorHitTest(normX, normY)` → 返回命中元素 `data-hf-id`、标签、所属子合成文件、屏幕包围盒、4 个旋转角点（正确合成独立 `rotate` + `transform`）、以及 `gsapControl: { move, resize, rotate }`；
     - `__piEditorMeasureIds(ids[])` → 随时间 seek 或滚动刷新选中元素最新几何；
     - `__piEditorPreviewOffset(hfId, dx, dy, dScale, dRotate)` → 手指拖拽中临时施加视觉偏移（松手落盘后清除），保证 120Hz 零延迟跟手。
2. **构建 `StudioPreviewAudioClock.kt`**：
   - 编译当前工程 `TimelineIr` 的全部音轨（`<audio>` 及未静音 `<video>` 的音轨），使用 Media3 `ExoPlayer` 构建实时预览播放器（复用已有的音量、淡入淡出、倍速、循环配置）；
   - 播放时通过 `Choreographer` 回调读 `exoPlayer.currentPosition`，按 `fps` 节拍驱动预览 WebView `__piStudioSeek(ms)`；暂停/拖动时暂停音频并立即按手势时间码精确 seek 画面；
   - 同步输出音频 RMS 电平（供控制条简易电平表显示）。
3. **构建 `StudioPreviewStage.kt`**：
   - 创建前严格按 `AGENTS.md` 懒调用 `PiWebViewBootstrap.ensureWholeDocumentDraw()`；
   - 预览 WebView 视口按逻辑画布等比缩放至短边 ≤ 720p，通过 `WebViewLocalMediaResponder` 挂载项目目录与本地相册媒体；
   - 外层叠加纯 Compose `Canvas` 绘制安全区参考线（90% 动作安全区 / 80% 标题安全区）与加载/错误兜底态；
   - 实现 **Shadow Reload**：收到外部 AI 改动且当前无手势进行中时，保留当前 `playheadMs` 与选中 `hfId`，无闪烁重新编译并 seek 回原时间点。

---

### Step 4：Phase 1 交付 — 入口、相册导入粗剪、120Hz 时间轴、Variables、AI 交接与导出

> **里程碑目标**：Phase 1 完成后立刻打破黑盒，用户可在手机上完成 **「新建空白工程 → 相册多选导入 → 粗剪（拖/裁/切分/定格/删/隐/撤回） → 调 Variables → 交给 AI 精修 → 一键硬件导出」** 完整闭环。

**涉及文件**：
- 新增 `app/src/main/kotlin/app/pi/ui/studio/PiStudioState.kt`（不可变 `StateFlow` 状态模型与 `PiStudioController` 单例管理器，对标 `HeadlessBrowserEngine` 生命周期）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/PiStudioHost.kt`（挂载在 [`PiRoot.kt`](../../app/src/main/kotlin/app/pi/ui/PiRoot.kt)，仅 `mode != Closed` 时组合 UI）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioProjectListSheet.kt`（工程列表 + `+ 新建空白工程` 向导：画幅 9:16/16:9/1:1、帧率、预设主题）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioTimelinePane.kt`（120Hz 原生 Compose 多轨时间轴：标尺、双指缩放、播放头拖动与磁吸、视频硬件缩略图条、音频硬件波形条、Clip 边缘粗手柄裁切、长按拖动 `data-start`/换轨）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioVariablesSheet.kt`（1:1 上游 `VariablesPanel`：文本/颜色/数值/媒体槽位表单，直写 `data-composition-variables` / `data-variable-values`）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioLintAndExportSheets.kt`（`@hyperframes/lint` 诊断列表点击跳转对应时间；一键调 `PiStudioEngine.render` 硬件导出 + 实时进度 + 保存相册）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioMediaImporter.kt`（调用系统 Photo Picker / `MediaLibraryEngine` 多选视频/照片/音频，写入 `<video class="clip">` / `<img>` / `<audio>`，并异步拉取硬件缩略图与音频波形进入 LRU 缓存）
- 轻量接入 4 处现有入口：
  - [`ChatTopBar.kt`](../../app/src/main/kotlin/app/pi/ui/screens/ChatTopBar.kt)：`⋯` 命令中心新增 `VideoEngine` 门控卡片
  - [`PiRoot.kt`](../../app/src/main/kotlin/app/pi/ui/PiRoot.kt)：挂载 `PiStudioHost`，并处理最小化上下文芯片与「交给 AI 精修」消息注入
  - [`PiToolMediaCard.kt`](../../app/src/main/kotlin/app/pi/ui/blocks/PiToolMediaCard.kt)：新增「在 Studio 编辑」动作
  - [`WorkspaceViewer.kt`](../../app/src/main/kotlin/app/pi/ui/screens/WorkspaceViewer.kt)：打开 HyperFrames `.html` 时显示「Studio 打开」
  - [`PiMemoryTrimmer.kt`](../../app/src/main/kotlin/app/pi/ui/PiMemoryTrimmer.kt)：接入 Studio 缩略图/波形缓存裁剪回调

**核心粗剪操作明细（全部 1:1 调 `StudioSourceCoreBridge` 写标准源码）**：
- 插入媒体（视频/图片/音频）、拖动改 `data-start`、多选批量移动、拉手柄裁 `data-in`/`data-out`/`data-duration`；
- **单轨切分**（`splitElementInHtml`）与 **全轨一刀切**（批量 `splitElementInHtml`）；
- **定格帧**（`MediaLibraryEngine.frames(exact = true)` 抽当前精确帧存进 `assets/freeze-<ts>.png` 并自动在播放头位置插入定时 `<img>` + 后半段顺延）；
- 复制、删除（`removeElementFromHtml`）、编组/解组（`wrapElementsInHtml`/`unwrapElementsFromHtml`）、轨道隐藏（`data-hidden`）/ 静音（`muted` / `data-has-audio="false"`）；
- 持久化多步 Undo / Redo（`StudioProjectHistory`）；
- **「✨ 交给 AI 精修」**：点按后将当前工作台最小化为轻芯片（或在工作台内弹出紧凑 AI 指令条），自动在发给 Pi Agent 的提示前附带结构化上下文（工程容器路径、当前播放头 `ms`、选中 `data-hf-id` 列表、最近 `human` 改动摘要）。

---

### Step 5：Phase 2 交付 — 画布所见即所得直操 & GSAP 关键帧感知

> **里程碑目标**：手指直接在预览画面上选中、拖动、缩放、旋转、裁剪、双击改字，且 GSAP 动画元素自动通过上游 Acorn AST 改写关键帧。

**涉及文件**：
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioCanvasOverlay.kt`（纯 Compose 原生选中框、8 向缩放手柄、顶部旋转柄、4 边裁剪柄、中线/安全区磁吸线 + `LocalHapticFeedback` 轻震）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioInlineTextSheet.kt`（双击元素调起原生输入法原地改字）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioStyleInspectorSheet.kt`（字体/字号/字重/字距/颜色/透明度/圆角/阴影/裁剪预设/`z-index` 上移下移置顶置底/替换素材）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioGsapKeyframeSheet.kt`（展示选中元素的 GSAP 动画卡片、时间轴菱形关键帧节点、在播放头插帧/删帧/拖帧/改缓动，调用 `hf-studio-core.js` 中的 `gsapWriterAcorn` 精确落盘）

**交互闭环**：
- 点选任意画布元素 → 右上「✨ 让 AI 改这个」即时高亮并带上该元素的 `data-hf-id` + 标签 + 所在文件名 + 播放头时间，彻底解决“指代不明”。

---

### Step 6：Phase 3 交付 — 全套专业面板 1:1 对齐上游

> **里程碑目标**：将上游桌面端所有专业创作面板完整手机原生化，全部以不遮画布的底部半屏抽屉呈现。

**涉及文件**：
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioCatalogAndSfxSheet.kt`：
  - 离线 25ms 搜索并一键插入 461 个官方组件/块/示例（支持预览标签、变量填参、直接插进当前时间点）与 19 个离线音效（点击即试听并一键入音轨）。
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioCaptionsSheet.kt`：
  - 1:1 对齐上游 `CaptionTimeline` / `CaptionPropertyPanel` / `CaptionAnimationPanel`，支持字幕分段列表、时间轴微调、13 套预设样式与入场动效切换。
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioColorAndVfxSheet.kt`：
  - 1:1 读写官方 `data-color-grading` JSON（曝光/对比度/饱和度/色温/色调、Lift-Gamma-Gain 三色轮、RGB 曲线、二级 HSL、3D `.cube` LUT 选择器、模糊/Bloom/颗粒）与 `data-vfx-chain`（`fractalNoise` / `displacementMap` / `lumaMatte` / `noise` / `waveWarp` 参数滑块）。
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioAudioFxSheet.kt`：
  - 音量（`0..3.98`）、淡入淡出、倍速（`data-playback-rate`）、自动闪避开关（`data-auto-duck`）、`<hf-audio-group>` 分组，以及 `data-fx-chain`（EQ、压缩、混响、延迟、滤波器）可视化信号链调节。
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioMotionBlurSheet.kt`：
  - 读写 `data-motion-blur="on|off"`、`data-motion-blur-shutter`、`data-motion-blur-samples`（手机默认推荐 8）、`data-motion-blur-working-space`（`srgb`/`linear`），以及节点级局部豁免 `data-motion-blur="off"`。
- **子合成钻取编辑**：
  - 点击时间轴或画布里的 `[data-composition-src]` 子合成，顶栏面包屑压入 `root › scene-01`，预览与时间轴自动切到该子合成局部坐标并直接编辑对应 `compositions/scene-01.html`，点面包屑秒回根合成。

---

### Step 7：Phase 4 交付 — 特色视图、多形态适配与收官

**涉及文件**：
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioStoryboardView.kt`（1:1 对齐上游 `StoryboardBoardView`：卡片网格预览所有场景与关键帧、快捷重排与审批）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioSlideshowSheet.kt`（1:1 对齐上游 `SlideshowPanel`：编辑 `<script type="application/hyperframes-slideshow+json">` 幻灯片顺序、片段时间点 `fragments`、热点跳转、演讲备注 `notes`，支持一键导出 PDF / 幻灯片静态图）
- 新增 `app/src/main/kotlin/app/pi/ui/studio/StudioRendersSheet.kt`（查看本工程历史导出成片、播放回看、分享与写入系统相册）
- **多形态自适应**：横屏、平板与折叠屏展开态（`piWindowWidthDp() >= 600`）自动切换为「左预览舞台 + 右属性抽屉 + 底通栏时间轴」双栏专业布局。
- **可选扩展**：基于 Google ML Kit Subject Segmentation 补齐上游 `backgroundRemovalJob` 的纯离线人像前景抠图能力（按需动态依赖，不影响基础包体积与冷启动）。

---

### Step 8：全链路验证矩阵与防回退硬门禁

每个 Phase 合并前必须逐项通过以下验证，缺一不可：

1. **静态与冷启动硬门禁（严禁破坏 `AGENTS.md` 红线）**：
   - `python3 tools/check-nested-comments.py`
   - `bash tools/check-android-apis.sh`（严格 API 26 兼容）
   - `node tools/check-i18n.mjs`（所有 Studio UI 文案 100% `tr("中文", "English")`）
   - `node tools/check-startup-perf.mjs`（验证 `PiApplication.onCreate()` 依然 0 WebView、无头模式 0 初始化成本）
2. **契约与单元测试**：
   - `node tools/pimedia.test.mjs`（含 `init` 规范目录、`history`、`catch-up`、`lint`）
   - Node.js 实测 `hf-studio-core.js` 对 HTML/CSS/GSAP 的 1:1 改写与保真测试
   - `./gradlew :protocol:test :app:testDebugUnitTest`（含 `StudioEditorCoreTest` + 既有 `StudioHyperFramesParityTest` 与 `StudioV4EngineTest`）
3. **真机端到端场景实测清单**：
   - 无头回归：关闭 `VideoEngine` 与开启 `VideoEngine` 未点开 Studio 时，冷启动耗时与内存占用对比基线 0 回退；
   - 粗剪闭环：相册导入 3 段 1080p/4K 实拍（含人声）+ 1 首 BGM → 播放音画同步 → 一刀切 + 裁切 + 定格帧 + 撤回重做 → 交给 AI 加字幕转场调色 → 热更新无闪屏 → 硬件导出无错帧、无音画错位、无 OOM；
   - 画布直操：含旋转 + GSAP 动画的元素拖拽/缩放/旋转/双击改字，选框 0 漂移、重开工程与最终导出的像素位置完全一致；
   - 内存回收：关闭 Studio 后通过 Memory Profiler / `adb shell dumpsys meminfo` 确认预览 WebView、JS 计算上下文及缩略图缓存全部释放。
4. **GitHub Actions 全 6 项 CI 全绿**：
   - `tawcroot`、`SDK Host`、`Static safety guards`、`JVM unit tests`、`APK modern36`、`APK sideload28` 全部 `success`。
