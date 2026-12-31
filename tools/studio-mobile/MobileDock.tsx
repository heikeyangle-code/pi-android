import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from "react";
import { createPortal } from "react-dom";
import {
  PANEL_DEFINITIONS,
  PANEL_IDS,
  type PanelDefinition,
  type PanelId,
} from "@hf-studio/components/dock/panelRegistry";
import {
  useDockLayoutStore,
  type DockController,
  type DockSnapshot,
} from "@hf-studio/components/dock/dockLayoutStore";
import { MobileCanvasMarkup } from "./MobileCanvasMarkup";

type Slots = Partial<Record<PanelId, HTMLElement>>;
const SlotsContext = createContext<{
  slots: Slots;
  registerSlot: (id: PanelId, el: HTMLElement | null) => void;
}>({
  slots: {},
  registerSlot: () => {},
});

// Global markup-mode event bus so WindowMenu button in StudioHeader toggles MobileCanvasMarkup cleanly.
const markupListeners = new Set<(active: boolean) => void>();
let markupActiveGlobal = false;
function setMarkupActiveGlobal(next: boolean) {
  markupActiveGlobal = next;
  for (const fn of markupListeners) fn(next);
}

function isZh(): boolean {
  try {
    return (navigator.language || "zh").toLowerCase().startsWith("zh");
  } catch {
    return true;
  }
}

function tr(zh: string, en: string): string {
  return isZh() ? zh : en;
}

interface MobileTabSpec {
  id: PanelId;
  zh: string;
  en: string;
  icon: string;
}

const PRIMARY_TABS: readonly MobileTabSpec[] = [
  { id: "design", zh: "设计", en: "Design", icon: "◈" },
  { id: "layers", zh: "图层", en: "Layers", icon: "▤" },
  { id: "assets", zh: "素材", en: "Assets", icon: "▣" },
  { id: "catalog", zh: "模板", en: "Blocks", icon: "✦" },
  { id: "variables", zh: "变量", en: "Vars", icon: "ƒ" },
  { id: "renders", zh: "导出", en: "Export", icon: "▲" },
  { id: "code", zh: "源码", en: "Code", icon: "</>" },
];

const MORE_TABS: readonly MobileTabSpec[] = [
  { id: "compositions", zh: "合成", en: "Comps", icon: "◫" },
  { id: "motionBlur", zh: "动态模糊", en: "Blur", icon: "◎" },
  { id: "slideshow", zh: "幻灯片", en: "Slides", icon: "▯" },
];

const ALL_DRAWER_TABS = [...PRIMARY_TABS, ...MORE_TABS];

function useIsWideLayout(): boolean {
  const [wide, setWide] = useState(() =>
    typeof window !== "undefined" ? window.innerWidth >= 820 : false,
  );
  useEffect(() => {
    const onResize = () => setWide(window.innerWidth >= 820);
    window.addEventListener("resize", onResize);
    return () => window.removeEventListener("resize", onResize);
  }, []);
  return wide;
}

function Root({
  projectId,
  panels = PANEL_IDS,
  children,
}: {
  projectId: string | null;
  panels?: readonly PanelId[];
  storageKey?: string;
  dockWidth?: () => number;
  children: ReactNode;
}) {
  const wide = useIsWideLayout();
  const [slots, setSlots] = useState<Slots>({});
  const [activeSheet, setActiveSheet] = useState<PanelId | null>(null);
  const [showMoreMenu, setShowMoreMenu] = useState(false);
  const [previewRatio, setPreviewRatio] = useState(0.45);
  const [sheetHeightRatio, setSheetHeightRatio] = useState(0.56);
  const [markupActive, setMarkupActive] = useState(markupActiveGlobal);
  const [titles, setTitles] = useState<Partial<Record<PanelId, string>>>({});
  const containerRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    const listener = (next: boolean) => {
      setMarkupActive(next);
      if (next) {
        setActiveSheet(null);
        setShowMoreMenu(false);
      }
    };
    markupListeners.add(listener);
    return () => {
      markupListeners.delete(listener);
    };
  }, []);

  const registerSlot = useCallback((id: PanelId, element: HTMLElement | null) => {
    setSlots((prev) => {
      if (prev[id] === (element ?? undefined)) return prev;
      const next = { ...prev };
      if (element) next[id] = element;
      else delete next[id];
      return next;
    });
  }, []);

  // Build snapshot matching upstream DockSnapshot contract so upstream hooks
  // (selection -> open design, lint -> open code, export -> open renders, etc.) work 1:1.
  const buildSnapshot = useCallback(
    (sheet: PanelId | null): DockSnapshot => {
      const open = new Set<PanelId>(panels);
      const visible = new Set<PanelId>(["preview", "timeline"]);
      if (sheet && sheet !== "preview" && sheet !== "timeline") {
        visible.add(sheet);
      }
      return {
        openPanels: open,
        visiblePanels: visible,
        activePanel: sheet ?? "preview",
        groupActivePanels: sheet ? ["preview", "timeline", sheet] : ["preview", "timeline"],
      };
    },
    [panels],
  );

  // Sync activeSheet changes back into upstream useDockLayoutStore.
  useEffect(() => {
    useDockLayoutStore.getState().sync(buildSnapshot(activeSheet));
  }, [activeSheet, buildSnapshot]);

  // Attach mobile DockController so upstream code calling activatePanel("renders" | "design" | "code" | ...)
  // seamlessly opens the corresponding mobile bottom sheet / wide side inspector!
  const sheetRef = useRef<PanelId | null>(activeSheet);
  sheetRef.current = activeSheet;

  useEffect(() => {
    const controller: DockController = {
      open(id) {
        if (id === "preview" || id === "timeline") return;
        setMarkupActiveGlobal(false);
        setActiveSheet(id);
      },
      activate(id) {
        if (id === "preview" || id === "timeline") {
          setActiveSheet(null);
          return;
        }
        setMarkupActiveGlobal(false);
        setShowMoreMenu(false);
        setActiveSheet(id);
      },
      setTitle(id, title) {
        setTitles((prev) => (prev[id] === title ? prev : { ...prev, [id]: title }));
      },
      close(id) {
        if (sheetRef.current === id) setActiveSheet(null);
      },
      setGroupVisible(id, visible) {
        if (id === "preview" || id === "timeline") return;
        if (!visible && sheetRef.current === id) {
          setActiveSheet(null);
        } else if (visible && sheetRef.current === null) {
          setActiveSheet(id);
        }
      },
      reset() {
        setActiveSheet(null);
        setPreviewRatio(0.45);
        setSheetHeightRatio(0.56);
      },
    };

    const store = useDockLayoutStore.getState();
    store.attach(controller, panels);
    store.sync(buildSnapshot(sheetRef.current));
    const pending = store.takePendingActivation();
    if (pending && pending !== "preview" && pending !== "timeline") {
      setActiveSheet(pending);
    }
    return () => {
      useDockLayoutStore.getState().detach();
    };
  }, [projectId, panels, buildSnapshot]);

  // Draggable horizontal split handle between Preview & Timeline
  const onSplitPointerDown = (e: React.PointerEvent<HTMLDivElement>) => {
    const root = containerRef.current;
    if (!root) return;
    e.currentTarget.setPointerCapture(e.pointerId);
    const rect = root.getBoundingClientRect();
    const onMove = (ev: PointerEvent) => {
      const ratio = (ev.clientY - rect.top) / Math.max(200, rect.height);
      setPreviewRatio(Math.max(0.24, Math.min(0.7, ratio)));
    };
    const onUp = () => {
      window.removeEventListener("pointermove", onMove);
      window.removeEventListener("pointerup", onUp);
    };
    window.addEventListener("pointermove", onMove);
    window.addEventListener("pointerup", onUp);
  };

  // Draggable top handle on mobile bottom sheet
  const onSheetDragStart = (e: React.PointerEvent<HTMLDivElement>) => {
    const root = containerRef.current;
    if (!root) return;
    e.currentTarget.setPointerCapture(e.pointerId);
    const rect = root.getBoundingClientRect();
    let lastRatio = sheetHeightRatio;
    const onMove = (ev: PointerEvent) => {
      const fromBottom = (rect.bottom - ev.clientY) / Math.max(240, rect.height);
      lastRatio = Math.max(0.22, Math.min(0.78, fromBottom));
      setSheetHeightRatio(lastRatio);
    };
    const onUp = () => {
      window.removeEventListener("pointermove", onMove);
      window.removeEventListener("pointerup", onUp);
      if (lastRatio < 0.27) setActiveSheet(null);
    };
    window.addEventListener("pointermove", onMove);
    window.addEventListener("pointerup", onUp);
  };

  const activeSpec = ALL_DRAWER_TABS.find((t) => t.id === activeSheet);
  const effectivePreviewPct = markupActive
    ? 60
    : activeSheet && !wide
      ? Math.round((1 - sheetHeightRatio) * 100)
      : Math.round(previewRatio * 100);

  const slotCtx = useMemo(() => ({ slots, registerSlot }), [slots, registerSlot]);

  return (
    <SlotsContext.Provider value={slotCtx}>
      <div
        ref={containerRef}
        className={`pi-mobile-dock ${wide ? "is-wide" : "is-portrait"} ${activeSheet ? "has-sheet" : ""}`}
      >
        <div className="pi-mobile-workspace">
          {/* Primary NLE column: Preview + Split Handle + Timeline */}
          <div className="pi-mobile-main-col">
            <div
              className="pi-mobile-preview-slot"
              style={{
                flex: wide ? `0 0 ${Math.round(previewRatio * 100)}%` : `0 0 ${effectivePreviewPct}%`,
              }}
            >
              <div
                className="pi-slot-host"
                ref={(el) => registerSlot("preview", el)}
              />
              <MobileCanvasMarkup
                active={markupActive}
                onClose={() => setMarkupActiveGlobal(false)}
              />
            </div>

            {!markupActive && (
              <div
                className="pi-mobile-split-handle"
                role="separator"
                aria-orientation="horizontal"
                onPointerDown={onSplitPointerDown}
              >
                <span className="pi-mobile-split-pill" />
              </div>
            )}

            <div className="pi-mobile-timeline-slot">
              <div
                className="pi-slot-host"
                ref={(el) => registerSlot("timeline", el)}
              />
            </div>
          </div>

          {/* Wide / Tablet right inspector column */}
          {wide && activeSheet && (
            <aside className="pi-wide-inspector-col">
              <div className="pi-sheet-header">
                <span className="pi-sheet-title">
                  {activeSpec ? tr(activeSpec.zh, activeSpec.en) : titles[activeSheet] || activeSheet}
                </span>
                <button
                  type="button"
                  className="pi-sheet-close"
                  onClick={() => setActiveSheet(null)}
                >
                  ✕
                </button>
              </div>
              <div
                className="pi-sheet-body"
                ref={(el) => registerSlot(activeSheet, el)}
              />
            </aside>
          )}
        </div>

        {/* Portrait Mobile slide-up inspector bottom sheet (Preview remains visible & live above!) */}
        {!wide && activeSheet && !markupActive && (
          <section
            className="pi-mobile-sheet"
            style={{ height: `${Math.round(sheetHeightRatio * 100)}%` }}
          >
            <div className="pi-sheet-drag-bar" onPointerDown={onSheetDragStart}>
              <span className="pi-sheet-drag-pill" />
            </div>
            <div className="pi-sheet-header">
              <div className="pi-sheet-title-group">
                <span className="pi-sheet-icon">{activeSpec?.icon ?? "◈"}</span>
                <span className="pi-sheet-title">
                  {activeSpec ? tr(activeSpec.zh, activeSpec.en) : titles[activeSheet] || activeSheet}
                </span>
              </div>
              <button
                type="button"
                className="pi-sheet-close"
                aria-label={tr("收起面板", "Close panel")}
                onClick={() => setActiveSheet(null)}
              >
                ✕
              </button>
            </div>
            <div
              className="pi-sheet-body"
              ref={(el) => registerSlot(activeSheet, el)}
            />
          </section>
        )}

        {/* More panels popover */}
        {showMoreMenu && (
          <div className="pi-more-backdrop" onClick={() => setShowMoreMenu(false)}>
            <div className="pi-more-sheet" onClick={(e) => e.stopPropagation()}>
              {MORE_TABS.map((tab) => (
                <button
                  key={tab.id}
                  type="button"
                  className={`pi-more-item ${activeSheet === tab.id ? "is-active" : ""}`}
                  onClick={() => {
                    setShowMoreMenu(false);
                    setMarkupActiveGlobal(false);
                    setActiveSheet((cur) => (cur === tab.id ? null : tab.id));
                  }}
                >
                  <span className="pi-more-icon">{tab.icon}</span>
                  <span>{tr(tab.zh, tab.en)}</span>
                </button>
              ))}
            </div>
          </div>
        )}

        {/* Mobile Bottom Navigation Bar */}
        {!markupActive && (
          <nav className="pi-mobile-tabbar" aria-label={tr("编辑器工具栏", "Studio tools")}>
            {PRIMARY_TABS.map((tab) => {
              const isActive = activeSheet === tab.id;
              return (
                <button
                  key={tab.id}
                  type="button"
                  className={`pi-mobile-tab ${isActive ? "is-active" : ""}`}
                  onClick={() => {
                    setShowMoreMenu(false);
                    setActiveSheet((cur) => (cur === tab.id ? null : tab.id));
                  }}
                >
                  <span className="pi-mobile-tab-icon">{tab.icon}</span>
                  <span className="pi-mobile-tab-label">{tr(tab.zh, tab.en)}</span>
                </button>
              );
            })}
            <button
              type="button"
              className={`pi-mobile-tab ${showMoreMenu || MORE_TABS.some((t) => t.id === activeSheet) ? "is-active" : ""}`}
              onClick={() => setShowMoreMenu((v) => !v)}
            >
              <span className="pi-mobile-tab-icon">⋯</span>
              <span className="pi-mobile-tab-label">{tr("更多", "More")}</span>
            </button>
          </nav>
        )}
      </div>
      {children}
    </SlotsContext.Provider>
  );
}

function Panel({ id, title, children }: { id: PanelId; title?: string; children: ReactNode }) {
  const element = useContext(SlotsContext).slots[id];
  const visible = useDockLayoutStore((state) => state.visiblePanels.has(id));
  const controller = useDockLayoutStore((state) => state.controller);
  const label = title ?? PANEL_DEFINITIONS[id].title;
  useEffect(() => {
    controller?.setTitle(id, label);
  }, [controller, id, label]);
  const definition: PanelDefinition = PANEL_DEFINITIONS[id];
  const shown = visible || definition.keepMounted;
  return element && shown ? createPortal(children, element) : null;
}

/**
 * Replaces upstream's desktop `Window` menu right inside `StudioHeader` with
 * Pi Android's mobile-native header controls:
 *  - Visual AI Canvas Markup button (`圈点改 AI`)
 *  - Projects switcher (`工程`)
 *  - Dedicated Minimize (collapse to magnetic edge dock, keeping WebView + 12 WebMCP tools live)
 *  - Dedicated Close (1-tap full teardown: stops Node server, destroys WebView, frees RAM)
 */
function WindowMenu() {
  const [markupOn, setMarkupOn] = useState(markupActiveGlobal);
  useEffect(() => {
    markupListeners.add(setMarkupOn);
    return () => {
      markupListeners.delete(setMarkupOn);
    };
  }, []);

  const bridge = (window as any).__piAndroidStudio;

  return (
    <div className="pi-header-mobile-controls">
      <button
        type="button"
        className={`pi-header-pill pi-header-markup-btn ${markupOn ? "is-active" : ""}`}
        onClick={() => setMarkupActiveGlobal(!markupOn)}
      >
        <span className="pi-header-pill-dot" />
        <span>{tr("圈点改 AI", "Mark AI")}</span>
      </button>
      {bridge && (
        <>
          <button
            type="button"
            className="pi-header-pill"
            title={tr("切换工程", "Switch Project")}
            onClick={() => bridge.openProjectPicker?.()}
          >
            {tr("工程", "Projects")}
          </button>
          <button
            type="button"
            className="pi-header-icon-btn"
            title={tr("最小化回对话（后台保持运行）", "Minimize to Chat")}
            aria-label={tr("最小化", "Minimize")}
            onClick={() => bridge.minimize?.()}
          >
            <svg width="14" height="14" viewBox="0 0 16 16" fill="none" aria-hidden="true">
              <path
                d="M3.25 10.75H12.75"
                stroke="currentColor"
                strokeWidth="1.75"
                strokeLinecap="round"
              />
            </svg>
          </button>
          <button
            type="button"
            className="pi-header-icon-btn pi-header-close-btn"
            title={tr("彻底关闭视频工作室", "Close Studio")}
            aria-label={tr("关闭", "Close")}
            onClick={() => bridge.close?.()}
          >
            <svg width="13" height="13" viewBox="0 0 16 16" fill="none" aria-hidden="true">
              <path
                d="M4 4L12 12M12 4L4 12"
                stroke="currentColor"
                strokeWidth="1.75"
                strokeLinecap="round"
              />
            </svg>
          </button>
        </>
      )}
    </div>
  );
}

export const Dock = { Root, Panel, WindowMenu };
