const EXACT_ZH_MAP: Record<string, string> = {
  "Capture": "截帧",
  "Capturing…": "截帧中…",
  "Export": "导出",
  "Drop media here or describe your video to start": "拖入素材或让 AI 描述你的视频即可开始",
  "Drop media here": "拖入素材到此处",
  "Rendering…": "导出中…",
  "Cancel": "取消",
  "Close": "关闭",
  "Save": "保存",
  "Saving…": "保存中…",
  "Saved": "已保存",
  "Undo": "撤销",
  "Redo": "重做",
  "Reset": "重置",
  "Apply": "应用",
  "Delete": "删除",
  "Duplicate": "复制",
  "Rename": "重命名",
  "Search": "搜索",
  "Filter": "筛选",
  "Refresh": "刷新",
  "Reload": "刷新",
  "Reload Studio": "重新加载",
  "Try again": "重试",
  "Copy": "复制",
  "Copied": "已复制",
  "Download": "下载",
  "Upload": "上传",
  "Import": "导入",
  "Add": "添加",
  "New": "新建",
  "Edit": "编辑",
  "Done": "完成",
  "Confirm": "确认",
  "Back": "返回",
  "More": "更多",
  "All": "全部",
  "None": "无",
  "Auto": "自动",
  "Custom": "自定义",
  "Default": "默认",
  "Enabled": "已启用",
  "Disabled": "已禁用",
  "Preview": "预览",
  "Timeline": "时间轴",
  "Design": "设计",
  "Inspector": "属性",
  "Layers": "图层",
  "Assets": "素材",
  "Blocks": "模板",
  "Catalog": "模板库",
  "Variables": "变量",
  "Renders": "导出记录",
  "Code": "源码",
  "Compositions": "合成",
  "Motion Blur": "动态模糊",
  "Slideshow": "幻灯片",
  "Audio": "音频",
  "Video": "视频",
  "Image": "图片",
  "Text": "文本",
  "Effects": "特效",
  "Filters": "滤镜",
  "Animations": "动效",
  "Animation": "动效",
  "Keyframes": "关键帧",
  "Transform": "变换",
  "Layout": "布局",
  "Typography": "字体排版",
  "Appearance": "外观",
  "Fill": "填充",
  "Stroke": "描边",
  "Shadow": "阴影",
  "Opacity": "不透明度",
  "Blend Mode": "混合模式",
  "Position": "位置",
  "Size": "尺寸",
  "Rotation": "旋转",
  "Scale": "缩放",
  "Padding": "内边距",
  "Margin": "外边距",
  "Border": "边框",
  "Radius": "圆角",
  "Color": "颜色",
  "Background": "背景",
  "Font": "字体",
  "Font Size": "字号",
  "Font Weight": "字重",
  "Line Height": "行高",
  "Letter Spacing": "字距",
  "Alignment": "对齐",
  "Play": "播放",
  "Pause": "暂停",
  "Loop": "循环",
  "Mute": "静音",
  "Unmute": "取消静音",
  "Split": "分割",
  "Trim": "裁剪",
  "Freeze Frame": "定格帧",
  "Freeze frame": "定格帧",
  "Normalize": "响度标准化",
  "Normalize loudness": "响度标准化",
  "Speed": "倍速",
  "Volume": "音量",
  "Fade In": "淡入",
  "Fade Out": "淡出",
  "Duration": "时长",
  "Start": "开始",
  "End": "结束",
  "Fit": "适配",
  "Zoom In": "放大",
  "Zoom Out": "缩小",
  "Snap": "吸附",
  "Render": "开始导出",
  "Render Video": "导出视频",
  "Start Render": "开始导出",
  "Quality": "画质",
  "Format": "格式",
  "Resolution": "分辨率",
  "Frame Rate": "帧率",
  "FPS": "帧率",
  "Draft": "草稿",
  "Standard": "标准",
  "Balanced": "均衡",
  "High": "高画质",
  "Lossless": "无损",
  "Complete": "已完成",
  "Completed": "已完成",
  "Failed": "失败",
  "Cancelled": "已取消",
  "No renders yet": "暂无导出记录",
  "No assets yet": "暂无素材",
  "No layers": "暂无图层",
  "No variables": "暂无变量",
  "Select an element to inspect": "点击画布中的元素查看属性",
  "Select an element": "请选择元素",
  "Global Assets": "跨工程素材",
  "Project Assets": "当前工程素材",
  "Upload files": "导入文件",
  "Add Media": "添加素材",
  "Ask AI": "问 AI",
  "Ask Agent": "发给 AI 修改",
  "Send to AI": "发给 AI",
  "Copy Prompt": "发给 AI",
  "Copy prompt": "发给 AI",
  "What would you like to change?": "你想让 AI 怎么修改这里？",
  "Something went wrong": "编辑器遇到异常",
};

const SKIP_ANCESTOR_SELECTOR =
  "code, pre, .cm-editor, .cm-content, [data-no-i18n], [data-preview-stage], iframe, svg, script, style, noscript, input, textarea, [contenteditable='true']";

function isZhLocale(): boolean {
  try {
    return (navigator.language || "zh").toLowerCase().startsWith("zh");
  } catch {
    return true;
  }
}

function shouldSkipElement(el: Element | null): boolean {
  if (!el) return true;
  return Boolean(el.closest(SKIP_ANCESTOR_SELECTOR));
}

function hideDeadMobileButtons(root: ParentNode) {
  try {
    const buttons = root.querySelectorAll("button");
    for (const btn of buttons) {
      const title = btn.getAttribute("title") || "";
      const txt = (btn.textContent || "").trim();
      if (
        txt === "Remove background" ||
        txt === "Remove Background" ||
        title.includes("Remove background and save a transparent asset") ||
        (title === "Select a project-local image or video asset" &&
          (txt.toLowerCase().includes("background") || btn.disabled))
      ) {
        (btn as HTMLElement).style.display = "none";
      }
    }
  } catch {
    // Ignore
  }
}

function translateNodeTree(root: Node, translateText: boolean) {
  if (root instanceof Element && shouldSkipElement(root)) return;
  if (root instanceof Element || root instanceof Document) {
    hideDeadMobileButtons(root);
  }
  if (!translateText) return;

  if (root.nodeType === Node.TEXT_NODE) {
    const parent = root.parentElement;
    if (!parent || shouldSkipElement(parent)) return;
    const raw = root.nodeValue;
    if (!raw) return;
    const trimmed = raw.trim();
    if (!trimmed || trimmed.length > 80) return;
    const translated = EXACT_ZH_MAP[trimmed];
    if (translated && translated !== trimmed) {
      root.nodeValue = raw.replace(trimmed, translated);
    }
    return;
  }

  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  let node: Node | null;
  while ((node = walker.nextNode())) {
    const parent = node.parentElement;
    if (!parent || shouldSkipElement(parent)) continue;
    const raw = node.nodeValue;
    if (!raw) continue;
    const trimmed = raw.trim();
    if (!trimmed || trimmed.length > 80) continue;
    const translated = EXACT_ZH_MAP[trimmed];
    if (translated && translated !== trimmed) {
      node.nodeValue = raw.replace(trimmed, translated);
    }
  }

  if (root instanceof Element) {
    for (const attr of ["placeholder", "aria-label", "title"]) {
      const val = root.getAttribute(attr);
      if (val && EXACT_ZH_MAP[val]) {
        root.setAttribute(attr, EXACT_ZH_MAP[val]);
      }
    }
  }
}

export function installMobileI18n(): void {
  const g = window as any;
  if (g.__piMobileI18nInstalled) return;
  g.__piMobileI18nInstalled = true;

  const zh = isZhLocale();
  let scheduled = false;
  const pendingRoots = new Set<Node>();

  const flush = () => {
    scheduled = false;
    const roots = Array.from(pendingRoots);
    pendingRoots.clear();
    for (const r of roots) {
      if (r.isConnected || r === document.body) {
        translateNodeTree(r, zh);
      }
    }
  };

  const enqueue = (node: Node) => {
    pendingRoots.add(node);
    if (!scheduled) {
      scheduled = true;
      requestAnimationFrame(flush);
    }
  };

  const start = () => {
    const target = document.getElementById("root") || document.body;
    if (!target) return;
    translateNodeTree(target, zh);
    const observer = new MutationObserver((mutations) => {
      for (const m of mutations) {
        if (m.type === "characterData" && m.target) {
          enqueue(m.target);
        } else if (m.type === "childList") {
          for (const added of m.addedNodes) {
            enqueue(added);
          }
        }
      }
    });
    observer.observe(target, { childList: true, subtree: true, characterData: true });
  };

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", start, { once: true });
  } else {
    start();
  }
}
