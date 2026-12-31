import { installMobileI18n } from "./mobileI18n";

interface RegisteredMcpTool {
  name: string;
  description?: string;
  inputSchema?: Record<string, unknown>;
  execute: (args: Record<string, unknown>, client?: unknown) => Promise<unknown> | unknown;
}

(function bootstrapPiAndroidStudio() {
  const g = window as any;
  if (g.__piMobileBootstrapInstalled) return;
  g.__piMobileBootstrapInstalled = true;

  try {
    document.documentElement.setAttribute("data-theme", "dark");
    document.documentElement.dataset.piWindowMode =
      document.documentElement.dataset.piWindowMode || "editor";
    document.documentElement.classList.add("dark", "pi-mobile-studio");
    localStorage.setItem("hyperframes-theme", "dark");
    localStorage.setItem("hyperframes-telemetry-opt-out", "true");
  } catch {}

  g.__piSetStudioWindowMode = (mode: string) => {
    const normalized = mode === "floating" || mode === "minimized" ? mode : "editor";
    document.documentElement.dataset.piWindowMode = normalized;
    window.dispatchEvent(new CustomEvent("pi-studio-window-mode", { detail: { mode: normalized } }));
  };

  const mcpRegistry = new Map<string, RegisteredMcpTool>();
  let lastNotifiedReady = false;
  let lastNotifiedCount = 0;
  let readyNotifyTimer: number | null = null;

  const scheduleNotifyMcpReady = () => {
    if (readyNotifyTimer !== null) window.clearTimeout(readyNotifyTimer);
    readyNotifyTimer = window.setTimeout(() => {
      readyNotifyTimer = null;
      const count = mcpRegistry.size;
      const ready = count > 0;
      if (ready === lastNotifiedReady && count === lastNotifiedCount) return;
      lastNotifiedReady = ready;
      lastNotifiedCount = count;
      try { g.__piAndroidStudio?.onMcpReady?.(ready, count); } catch {}
    }, 60);
  };

  const modelContextHost = {
    registerTool(tool: RegisteredMcpTool) {
      if (tool && typeof tool.name === "string" && typeof tool.execute === "function") {
        mcpRegistry.set(tool.name, tool);
        scheduleNotifyMcpReady();
      }
      return {
        unregister() {
          if (tool?.name && mcpRegistry.delete(tool.name)) scheduleNotifyMcpReady();
        },
      };
    },
    unregisterTool(name: string) {
      if (mcpRegistry.delete(name)) scheduleNotifyMcpReady();
    },
    provideContext(opts?: { tools?: RegisteredMcpTool[] }) {
      mcpRegistry.clear();
      if (Array.isArray(opts?.tools)) {
        for (const t of opts.tools) {
          if (t && typeof t.name === "string" && typeof t.execute === "function") {
            mcpRegistry.set(t.name, t);
          }
        }
      }
      scheduleNotifyMcpReady();
    },
    clearContext() {
      mcpRegistry.clear();
      scheduleNotifyMcpReady();
    },
  };

  try {
    if (!("modelContext" in navigator)) {
      Object.defineProperty(navigator, "modelContext", {
        value: modelContextHost,
        configurable: true,
        enumerable: true,
      });
    }
  } catch {}
  try {
    if (!("modelContext" in document)) {
      Object.defineProperty(document, "modelContext", {
        value: modelContextHost,
        configurable: true,
        enumerable: true,
      });
    }
  } catch {}

  g.__piStudioListMcpTools = () =>
    Array.from(mcpRegistry.values()).map((t) => ({
      name: t.name,
      description: t.description || "",
      inputSchema: t.inputSchema || {},
    }));

  g.__piStudioInvokeMcpTool = async (
    requestId: string,
    toolName: string,
    argsJson: string,
  ): Promise<void> => {
    const bridge = g.__piAndroidStudio;
    const reply = (payload: Record<string, unknown>) => {
      try { bridge?.onWebMcpResult?.(requestId, JSON.stringify(payload)); } catch {}
    };
    const tool = mcpRegistry.get(toolName);
    if (!tool) {
      reply({
        ok: false,
        error: `Tool "${toolName}" is not registered yet (available: ${Array.from(mcpRegistry.keys()).join(", ") || "none"})`,
      });
      return;
    }
    try {
      const parsedArgs = argsJson ? JSON.parse(argsJson) : {};
      const result = await tool.execute(parsedArgs, {});
      reply({ ok: true, result });
    } catch (err: any) {
      reply({ ok: false, error: err && typeof err.message === "string" ? err.message : String(err) });
    }
  };

  const maybeRoutePromptToAi = (text: string): boolean => {
    const bridge = g.__piAndroidStudio;
    if (
      typeof text === "string" &&
      text.includes("## HyperFrames element edit request v1") &&
      bridge &&
      typeof bridge.sendPromptToAi === "function"
    ) {
      bridge.sendPromptToAi(text);
      return true;
    }
    return false;
  };

  try {
    const origClip = navigator.clipboard;
    if (origClip && typeof origClip.writeText === "function") {
      const origWrite = origClip.writeText.bind(origClip);
      origClip.writeText = async (text: string) => {
        if (maybeRoutePromptToAi(text)) return;
        return origWrite(text);
      };
    } else if (!origClip) {
      Object.defineProperty(navigator, "clipboard", {
        configurable: true,
        value: { writeText: async (text: string) => { maybeRoutePromptToAi(text); } },
      });
    }
  } catch {}

  try {
    const origExecCommand = document.execCommand?.bind(document);
    if (origExecCommand) {
      document.execCommand = (commandId: string, showUI?: boolean, value?: string): boolean => {
        if (String(commandId).toLowerCase() === "copy") {
          const activeEl = document.activeElement as HTMLTextAreaElement | HTMLInputElement | null;
          const selected =
            (activeEl && typeof activeEl.value === "string" ? activeEl.value : "") ||
            window.getSelection?.()?.toString() ||
            "";
          if (selected && maybeRoutePromptToAi(selected)) return true;
        }
        return origExecCommand(commandId, showUI, value);
      };
    }
  } catch {}

  let pinchStartDist = 0;
  let pinchTarget: EventTarget | null = null;
  let pinchMidX = 0;
  let pinchMidY = 0;

  document.addEventListener("touchstart", (e: TouchEvent) => {
    if (e.touches.length === 2) {
      const a = e.touches[0], b = e.touches[1];
      pinchStartDist = Math.hypot(a.clientX - b.clientX, a.clientY - b.clientY);
      pinchMidX = (a.clientX + b.clientX) / 2;
      pinchMidY = (a.clientY + b.clientY) / 2;
      pinchTarget = e.target;
    } else {
      pinchStartDist = 0;
    }
  }, { passive: true });

  document.addEventListener("touchmove", (e: TouchEvent) => {
    if (e.touches.length !== 2 || pinchStartDist <= 0 || !pinchTarget) return;
    const a = e.touches[0], b = e.touches[1];
    const dist = Math.hypot(a.clientX - b.clientX, a.clientY - b.clientY);
    const delta = pinchStartDist - dist;
    if (Math.abs(delta) < 6) return;
    pinchStartDist = dist;
    const targetEl = pinchTarget instanceof Element ? pinchTarget : document.body;
    const wheelTarget = targetEl.closest(".pi-mobile-timeline-slot, .pi-mobile-preview-slot") || targetEl;
    wheelTarget.dispatchEvent(new WheelEvent("wheel", {
      bubbles: true, cancelable: true, ctrlKey: true, deltaY: delta * 1.6, clientX: pinchMidX, clientY: pinchMidY,
    }));
  }, { passive: true });

  document.addEventListener("touchend", (e: TouchEvent) => {
    if (e.touches.length < 2) { pinchStartDist = 0; pinchTarget = null; }
  }, { passive: true });

  let lpTimer: number | null = null;
  let lpStartX = 0, lpStartY = 0;
  let lpTarget: Element | null = null;
  const cancelLongPress = () => {
    if (lpTimer !== null) { window.clearTimeout(lpTimer); lpTimer = null; }
    lpTarget = null;
  };

  document.addEventListener("pointerdown", (e: PointerEvent) => {
    if (e.pointerType !== "touch" || !e.isPrimary) return;
    const target = e.target instanceof Element ? e.target : null;
    if (!target || target.closest("input, textarea, [contenteditable='true'], .cm-editor")) return;
    if (!target.closest('[data-timeline-clip], .pi-mobile-timeline-slot [role="button"], .pi-mobile-preview-slot')) return;
    lpStartX = e.clientX; lpStartY = e.clientY; lpTarget = target;
    lpTimer = window.setTimeout(() => {
      if (!lpTarget) return;
      lpTarget.dispatchEvent(new MouseEvent("contextmenu", {
        bubbles: true, cancelable: true, clientX: lpStartX, clientY: lpStartY, button: 2,
      }));
      cancelLongPress();
    }, 540);
  }, { passive: true });

  document.addEventListener("pointermove", (e: PointerEvent) => {
    if (lpTimer !== null && Math.hypot(e.clientX - lpStartX, e.clientY - lpStartY) > 10) cancelLongPress();
  }, { passive: true });
  document.addEventListener("pointerup", cancelLongPress, { passive: true });
  document.addEventListener("pointercancel", cancelLongPress, { passive: true });

  document.addEventListener("click", (e: MouseEvent) => {
    const link = (e.target as Element | null)?.closest?.("a[download]") as HTMLAnchorElement | null;
    if (!link || !link.href) return;
    const bridge = g.__piAndroidStudio;
    if (!bridge || typeof bridge.saveDownloadUrl !== "function") return;
    const href = link.getAttribute("href") || "";
    if (href.includes("/api/render/") || href.includes("/renders/file/") || href.includes("/thumbnail/")) {
      e.preventDefault();
      e.stopPropagation();
      bridge.saveDownloadUrl(link.href, link.getAttribute("download") || "");
    }
  }, true);

  installMobileI18n();
})();
