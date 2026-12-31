import {
  createContext,
  memo,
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
import "./mobile-touch.css";

type Slots = Partial<Record<PanelId, HTMLElement>>;
const SlotsContext = createContext<{
  slots: Slots;
  registerSlot: (id: PanelId, el: HTMLElement | null) => void;
}>({
  slots: {},
  registerSlot: () => {},
});

const SlotHost = memo(function SlotHost({
  id,
  className,
  registerSlot,
}: {
  id: PanelId;
  className: string;
  registerSlot: (id: PanelId, el: HTMLElement | null) => void;
}) {
  const refCb = useCallback(
    (el: HTMLDivElement | null) => {
      registerSlot(id, el);
    },
    [id, registerSlot],
  );
  return <div className={className} ref={refCb} />;
});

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

function useViewportMetrics(): { wide: boolean; compactPip: boolean } {
  const read = () => {
    if (typeof window === "undefined") return { wide: false, compactPip: false };
    const mode = document.documentElement.dataset.piWindowMode || "editor";
    const w = window.innerWidth;
    const h = window.innerHeight;
    const isFloating = mode === "floating";
    return {
      wide: !isFloating && w >= 820,
      compactPip: isFloating && (w <= 360 || h <= 420),
    };
  };
  const [metrics, setMetrics] = useState(read);
  useEffect(() => {
    const update = () => {
      const next = read();
      setMetrics((prev) =>
        prev.wide === next.wide && prev.compactPip === next.compactPip ? prev : next,
      );
    };
    window.addEventListener("resize", update);
    window.addEventListener("pi-studio-window-mode", update);
    return () => {
      window.removeEventListener("resize", update);
      window.removeEventListener("pi-studio-window-mode", update);
    };
  }, []);
  return metrics;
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
  const { wide, compactPip } = useViewportMetrics();
  const [slots, setSlots] = useState<Slots>({});
  const [activeSheet, setActiveSheet] = useState<PanelId | null>(null);
  const [showMoreMenu, setShowMoreMenu] = useState(false);
  const [previewRatio, setPreviewRatio] = useState(0.45);
  const [sheetHeightRatio, setSheetHeightRatio] = useState(0.56);
  const [markupActive, setMarkupActive] = useState(markupActiveGlobal);
  const [titles, setTitles] = useState<Partial<Record<PanelId, string>>>({});
  const containerRef = useRef<HTMLDivElement | null>(null);

  const panelsKey = panels.join(",");
  const stablePanels = useMemo<readonly PanelId[]>(() => panels, [panelsKey]);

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

  useEffect(() => {
    if (compactPip) {
      setShowMoreMenu(false);
      setMarkupActiveGlobal(false);
    }
  }, [compactPip]);

  const registerSlot = useCallback((id: PanelId, element: HTMLElement | null) => {
    setSlots((prev) => {
      const current = prev[id];
      const nextVal = element ?? undefined;
      if (current === nextVal) return prev;
      const next = { ...prev };
      if (element) next[id] = element;
      else delete next[id];
      return next;
    });
  }, []);

  const buildSnapshot = useCallback(
    (sheet: PanelId | null): DockSnapshot => {
      const open = new Set<PanelId>(stablePanels);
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
    [stablePanels],
  );

  useEffect(() => {
    useDockLayoutStore.getState().sync(buildSnapshot(activeSheet));
  }, [activeSheet, buildSnapshot]);

  const sheetRef = useRef<PanelId | null>(activeSheet);
  sheetRef.current = activeSheet;
  const showMoreRef = useRef(showMoreMenu);
  showMoreRef.current = showMoreMenu;
  const markupRef = useRef(markupActive);
  markupRef.current = markupActive;

  useEffect(() => {
    const g = window as any;
    g.__piStudioHandleBack = (): boolean => {
      if (markupRef.current) {
        setMarkupActiveGlobal(false);
        return true;
      }
      if (showMoreRef.current) {
        setShowMoreMenu(false);
        return true;
      }
      if (sheetRef.current) {
        setActiveSheet(null);
        return true;
      }
      const openDialog = document.querySelector<HTMLElement>('[role="dialog"]');
      if (openDialog) {
        const closeBtn = openDialog.querySelector<HTMLButtonElement>(
          'button[aria-label="Close"], button[aria-label="关闭"], button[data-close]',
        );
        if (closeBtn) {
          closeBtn.click();
          return true;
        }
        window.dispatchEvent(
          new KeyboardEvent("keydown", { key: "Escape", code: "Escape", bubbles: true }),
        );
        return true;
      }
      return false;
    };
    return () => {
      if (g.__piStudioHandleBack) delete g.__piStudioHandleBack;
    };
  }, []);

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
    store.attach(controller, stablePanels);
    store.sync(buildSnapshot(sheetRef.current));
    const pending = store.takePendingActivation();
    if (pending && pending !== "preview" && pending !== "timeline") {
      setActiveSheet(pending);
    }
    return () => {
      useDockLayoutStore.getState().detach();
    };
  }, [projectId, stablePanels, buildSnapshot]);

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
  const effectivePreviewPct = compactPip
    ? 68
    : markupActive
      ? 60
      : activeSheet && !wide
        ? Math.round((1 - sheetHeightRatio) * 100)
        : Math.round(previewRatio * 100);

  const slotCtx = useMemo(() => ({ slots, registerSlot }), [slots, registerSlot]);

  return (
    <SlotsContext.Provider value={slotCtx}>
      <div
        ref={containerRef}
        className={`pi-mobile-dock ${wide ? "is-wide" : "is-portrait"} ${activeSheet ? "has-sheet" : ""} ${compactPip ? "is-compact-pip" : ""}`}
      >
        <div className="pi-mobile-workspace">
          <div className="pi-mobile-main-col">
            <div
              className="pi-mobile-preview-slot"
              style={{ flex: `0 0 ${effectivePreviewPct}%` }}
            >
              <SlotHost id="preview" className="pi-slot-host" registerSlot={registerSlot} />
              {!compactPip && (
                <MobileCanvasMarkup
                  active={markupActive}
                  onClose={() => setMarkupActiveGlobal(false)}
                />
              )}
            </div>

            {!markupActive && !compactPip && (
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
              <SlotHost id="timeline" className="pi-slot-host" registerSlot={registerSlot} />
            </div>
          </div>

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
              <SlotHost id={activeSheet} className="pi-sheet-body" registerSlot={registerSlot} />
            </aside>
          )}
        </div>

        {!wide && !compactPip && activeSheet && !markupActive && (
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
            <SlotHost id={activeSheet} className="pi-sheet-body" registerSlot={registerSlot} />
          </section>
        )}

        {!compactPip && showMoreMenu && (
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

        {!markupActive && !compactPip && (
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
        title={tr("圈点画面发给 AI 修改", "Mark frame for AI")}
        onClick={() => setMarkupActiveGlobal(!markupOn)}
      >
        <span className="pi-header-pill-dot" />
        <span className="pi-header-markup-label">{tr("圈点", "Mark")}</span>
      </button>
      {bridge && (
        <>
          <button
            type="button"
            className="pi-header-icon-btn"
            title={tr("切换悬浮小窗（可拖拽缩放）", "Floating Picture-in-Picture")}
            aria-label={tr("悬浮小窗", "Floating window")}
            onClick={() => bridge.enterFloating?.()}
          >
            <svg width="14" height="14" viewBox="0 0 16 16" fill="none" aria-hidden="true">
              <rect x="2" y="2.5" width="12" height="11" rx="2" stroke="currentColor" strokeWidth="1.4" />
              <rect x="7.5" y="7" width="5" height="4.5" rx="1" fill="currentColor" />
            </svg>
          </button>
          <button
            type="button"
            className="pi-header-icon-btn"
            title={tr("切换工程", "Switch Project")}
            aria-label={tr("工程", "Projects")}
            onClick={() => bridge.openProjectPicker?.()}
          >
            <svg width="14" height="14" viewBox="0 0 16 16" fill="none" aria-hidden="true">
              <path
                d="M2.25 4.25C2.25 3.42 2.92 2.75 3.75 2.75H6.4L7.75 4.25H12.25C13.08 4.25 13.75 4.92 13.75 5.75V11.75C13.75 12.58 13.08 13.25 12.25 13.25H3.75C2.92 13.25 2.25 12.58 2.25 11.75V4.25Z"
                stroke="currentColor"
                strokeWidth="1.4"
                strokeLinejoin="round"
              />
            </svg>
          </button>
          <button
            type="button"
            className="pi-header-icon-btn"
            title={tr("最小化到悬浮球（AI 持续可调用）", "Minimize to Edge Bubble")}
            aria-label={tr("最小化", "Minimize")}
            onClick={() => bridge.minimize?.()}
          >
            <svg width="14" height="14" viewBox="0 0 16 16" fill="none" aria-hidden="true">
              <path d="M3.25 10.75H12.75" stroke="currentColor" strokeWidth="1.75" strokeLinecap="round" />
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
              <path d="M4 4L12 12M12 4L4 12" stroke="currentColor" strokeWidth="1.75" strokeLinecap="round" />
            </svg>
          </button>
        </>
      )}
    </div>
  );
}

export const Dock = { Root, Panel, WindowMenu };
