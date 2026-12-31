/**
 * Pi Android Mobile Studio Bootstrap — injected BEFORE React mounts (`main.tsx`).
 *
 * Responsibilities:
 *  1. Native WebMCP Host (`navigator.modelContext` + `document.modelContext`):
 *     Captures all 12 official upstream Studio WebMCP tools (`studio_look`, `studio_select`,
 *     `studio_seek`, `studio_frame`, `studio_inspect`, `studio_set_text`, `studio_set_style`,
 *     `studio_transform`, `studio_add_animation`, `studio_update_animation`, `studio_add_keyframe`,
 *     `studio_delete_animation`) registered by upstream `useStudioAgentTools.ts` and exposes
 *     `window.__piStudioInvokeMcpTool(name, argsJson)` + `window.__piStudioListMcpTools()`
 *     so Android `PiBridge` can let Pi Agent live-inspect and live-edit the open Studio!
 *  2. Direct-to-Pi-Chat AskAgentModal Interception:
 *     Intercepts upstream's `AskAgentModal` clipboard copy (`## HyperFrames element edit request v1`)
 *     and routes the exact official prompt straight into Pi Chat via `__piAndroidStudio.sendPromptToAi`.
 *  3. Touch Ergonomics Bridge:
 *     - Two-finger pinch-to-zoom on Timeline/Preview -> synthetic Ctrl+Wheel for upstream zoom math.
 *     - Stationary long-press (520ms) on timeline clips / canvas selection -> synthetic `contextmenu`.
 *     - Intercepts render download links (`/api/render/.../download` or `/renders/file/...`) to trigger
 *       native Android Gallery save (`__piAndroidStudio.saveRenderUrl`).
 *  4. Dark theme lock & telemetry opt-out (100% local/offline, zero third-party telemetry calls).
 */

import "./mobile-touch.css";

interface RegisteredMcpTool {
  name: string;
  description?: string;
  inputSchema?: Record<string, unknown>;
  execute: (input: Record<string, unknown>, client?: unknown) => Promise<unknown> | unknown;
}

(function bootstrapPiAndroidStudio() {
  const g = window as any;
  if (g.__piMobileBootstrapInstalled) return;
  g.__piMobileBootstrapInstalled = true;

  // 1. Force dark graphite theme & disable upstream telemetry beacons on mobile offline host.
  try {
    document.documentElement.setAttribute("data-theme", "dark");
    document.documentElement.classList.add("dark", "pi-mobile-studio");
    localStorage.setItem("hyperframes-theme", "dark");
    localStorage.setItem("hyperframes-telemetry-opt-out", "true");
  } catch {
    // Ignore restricted storage
  }

  // 2. Native WebMCP Host (`navigator.modelContext` + `document.modelContext`)
  //    Upstream `packages/studio/src/webmcp/types.ts` checks `navigator.modelContext` first,
  //    skipping the heavy `@mcp-b/global` polyfill entirely and registering all 12 tools straight here!
  const mcpRegistry = new Map<string, RegisteredMcpTool>();
  const modelContextHost = {
    registerTool(tool: RegisteredMcpTool) {
      if (tool && typeof tool.name === "string" && typeof tool.execute === "function") {
        mcpRegistry.set(tool.name, tool);
      }
      return {
        unregister() {
          if (tool?.name) mcpRegistry.delete(tool.name);
        },
      };
    },
    unregisterTool(name: string) {
      mcpRegistry.delete(name);
    },
    provideContext(opts?: { tools?: RegisteredMcpTool[] }) {
      mcpRegistry.clear();
      if (Array.isArray(opts?.tools)) {
        for (const t of opts.tools) modelContextHost.registerTool(t);
      }
    },
    clearContext() {
      mcpRegistry.clear();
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
  } catch {
    // Fallback to document.modelContext
  }
  try {
    if (!("modelContext" in document)) {
      Object.defineProperty(document, "modelContext", {
        value: modelContextHost,
        configurable: true,
        enumerable: true,
      });
    }
  } catch {
    // Ignore
  }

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
      try {
        bridge?.onWebMcpResult?.(requestId, JSON.stringify(payload));
      } catch {
        // Ignore bridge delivery error
      }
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
      reply({
        ok: false,
        error: err && typeof err.message === "string" ? err.message : String(err),
      });
    }
  };

  // 3. Intercept upstream AskAgentModal clipboard writes -> send straight into Pi Chat!
  try {
    const origClip = navigator.clipboard;
    if (origClip && typeof origClip.writeText === "function") {
      const origWrite = origClip.writeText.bind(origClip);
      origClip.writeText = async (text: string) => {
        const bridge = g.__piAndroidStudio;
        if (
          typeof text === "string" &&
          text.includes("## HyperFrames element edit request v1") &&
          bridge &&
          typeof bridge.sendPromptToAi === "function"
        ) {
          bridge.sendPromptToAi(text);
          return;
        }
        return origWrite(text);
      };
    }
  } catch {
    // Ignore read-only clipboard wrapper
  }

  // 4. Two-finger pinch-to-zoom -> synthetic Ctrl+Wheel for upstream Timeline & Preview zoom math.
  let pinchStartDist = 0;
  let pinchTarget: EventTarget | null = null;
  let pinchMidX = 0;
  let pinchMidY = 0;

  document.addEventListener(
    "touchstart",
    (e: TouchEvent) => {
      if (e.touches.length === 2) {
        const a = e.touches[0];
        const b = e.touches[1];
        pinchStartDist = Math.hypot(a.clientX - b.clientX, a.clientY - b.clientY);
        pinchMidX = (a.clientX + b.clientX) / 2;
        pinchMidY = (a.clientY + b.clientY) / 2;
        pinchTarget = e.target;
      } else {
        pinchStartDist = 0;
      }
    },
    { passive: true },
  );

  document.addEventListener(
    "touchmove",
    (e: TouchEvent) => {
      if (e.touches.length !== 2 || pinchStartDist <= 0 || !pinchTarget) return;
      const a = e.touches[0];
      const b = e.touches[1];
      const dist = Math.hypot(a.clientX - b.clientX, a.clientY - b.clientY);
      const delta = pinchStartDist - dist;
      if (Math.abs(delta) < 6) return;
      pinchStartDist = dist;
      const targetEl = pinchTarget instanceof Element ? pinchTarget : document.body;
      const wheelTarget =
        targetEl.closest(".pi-mobile-timeline-slot, .pi-mobile-preview-slot") || targetEl;
      wheelTarget.dispatchEvent(
        new WheelEvent("wheel", {
          bubbles: true,
          cancelable: true,
          ctrlKey: true,
          deltaY: delta * 1.6,
          clientX: pinchMidX,
          clientY: pinchMidY,
        }),
      );
    },
    { passive: true },
  );

  document.addEventListener(
    "touchend",
    (e: TouchEvent) => {
      if (e.touches.length < 2) {
        pinchStartDist = 0;
        pinchTarget = null;
      }
    },
    { passive: true },
  );

  // 5. Stationary long-press -> synthetic contextmenu for upstream clip & canvas context menus.
  let lpTimer: number | null = null;
  let lpStartX = 0;
  let lpStartY = 0;
  let lpTarget: Element | null = null;

  const cancelLongPress = () => {
    if (lpTimer !== null) {
      window.clearTimeout(lpTimer);
      lpTimer = null;
    }
    lpTarget = null;
  };

  document.addEventListener(
    "pointerdown",
    (e: PointerEvent) => {
      if (e.pointerType !== "touch" || !e.isPrimary) return;
      const target = e.target instanceof Element ? e.target : null;
      if (!target) return;
      // Only synthesize long-press menu on timeline clips or canvas overlay chrome (never text inputs)
      if (target.closest("input, textarea, [contenteditable='true'], .cm-editor")) return;
      const menuHost = target.closest(
        '[data-timeline-clip], .pi-mobile-timeline-slot [role="button"], .pi-mobile-preview-slot',
      );
      if (!menuHost) return;
      lpStartX = e.clientX;
      lpStartY = e.clientY;
      lpTarget = target;
      lpTimer = window.setTimeout(() => {
        if (!lpTarget) return;
        lpTarget.dispatchEvent(
          new MouseEvent("contextmenu", {
            bubbles: true,
            cancelable: true,
            clientX: lpStartX,
            clientY: lpStartY,
            button: 2,
          }),
        );
        cancelLongPress();
      }, 540);
    },
    { passive: true },
  );

  document.addEventListener(
    "pointermove",
    (e: PointerEvent) => {
      if (lpTimer === null) return;
      if (Math.hypot(e.clientX - lpStartX, e.clientY - lpStartY) > 10) {
        cancelLongPress();
      }
    },
    { passive: true },
  );
  document.addEventListener("pointerup", cancelLongPress, { passive: true });
  document.addEventListener("pointercancel", cancelLongPress, { passive: true });

  // 6. Intercept render download links -> save directly into Android Gallery!
  document.addEventListener(
    "click",
    (e: MouseEvent) => {
      const link = (e.target as Element | null)?.closest?.("a[download]") as HTMLAnchorElement | null;
      if (!link || !link.href) return;
      const bridge = g.__piAndroidStudio;
      if (!bridge || typeof bridge.saveDownloadUrl !== "function") return;
      const href = link.getAttribute("href") || "";
      if (
        href.includes("/api/render/") ||
        href.includes("/renders/file/") ||
        href.includes("/thumbnail/")
      ) {
        e.preventDefault();
        e.stopPropagation();
        bridge.saveDownloadUrl(link.href, link.getAttribute("download") || "");
      }
    },
    true,
  );
})();
