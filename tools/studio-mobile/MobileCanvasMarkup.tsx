import { useCallback, useEffect, useRef, useState } from "react";

export interface CanvasPin {
  id: string;
  number: number;
  kind: "pin" | "box";
  x: number; // normalized 0..1 within preview iframe box
  y: number;
  x2?: number;
  y2?: number;
  note: string;
  hit?: {
    hfId?: string | null;
    domId?: string | null;
    selector?: string | null;
    tagName?: string | null;
    textContent?: string | null;
    boundingBox?: { x: number; y: number; width: number; height: number } | null;
  } | null;
}

const QUICK_CHIPS = [
  { zh: "改文字", en: "Edit text", text: "把这里文字改成：" },
  { zh: "放大醒目", en: "Bigger & bolder", text: "放大一点、更醒目，增强对比度" },
  { zh: "换配色", en: "Restyle color", text: "优化这里配色和质感，更协调高级" },
  { zh: "居中对齐", en: "Center align", text: "调整位置对齐，避免遮挡边缘" },
  { zh: "加动效", en: "Add motion", text: "加上丝滑入场/强调动效" },
  { zh: "删掉", en: "Remove", text: "移除这个元素" },
];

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

/** Find the live preview iframe inside the mounted upstream PreviewPane. */
function findPreviewIframe(): HTMLIFrameElement | null {
  return (
    document.querySelector<HTMLIFrameElement>('iframe[data-hf-player-frame="1"]') ||
    document.querySelector<HTMLIFrameElement>(".pi-mobile-preview-slot iframe") ||
    document.querySelector<HTMLIFrameElement>("iframe")
  );
}

/** Query the exact HyperFrames element at normalized (0..1, 0..1) inside the preview iframe. */
function hitTestPreviewIframe(normX: number, normY: number): CanvasPin["hit"] {
  const iframe = findPreviewIframe();
  if (!iframe) return null;
  try {
    const win = iframe.contentWindow as (Window & {
      __hfHitTestAt?: (x: number, y: number) => any;
      __hyperframes?: { getWidth?: () => number; getHeight?: () => number };
    }) | null;
    const doc = iframe.contentDocument;
    if (!win || !doc) return null;

    const compRoot = doc.querySelector<HTMLElement>("[data-composition-id]");
    const compW =
      Number(compRoot?.getAttribute("data-width")) ||
      win.__hyperframes?.getWidth?.() ||
      win.innerWidth ||
      1080;
    const compH =
      Number(compRoot?.getAttribute("data-height")) ||
      win.__hyperframes?.getHeight?.() ||
      win.innerHeight ||
      1920;

    const logicalX = normX * compW;
    const logicalY = normY * compH;

    if (typeof win.__hfHitTestAt === "function") {
      const hit = win.__hfHitTestAt(logicalX, logicalY);
      if (hit && hit.element) {
        const el = hit.element as HTMLElement;
        return describeHitElement(el, compRoot);
      }
    }

    const clientX = normX * (win.innerWidth || compW);
    const clientY = normY * (win.innerHeight || compH);
    const stack = doc.elementsFromPoint(clientX, clientY);
    for (const node of stack) {
      if (!(node instanceof HTMLElement)) continue;
      if (node === doc.documentElement || node === doc.body || node === compRoot) continue;
      if (node.tagName === "SCRIPT" || node.tagName === "STYLE") continue;
      const candidate =
        node.closest<HTMLElement>("[data-hf-id], [id], video, img, h1, h2, h3, p, span, svg, canvas") ||
        node;
      if (candidate === compRoot) continue;
      return describeHitElement(candidate, compRoot);
    }
  } catch {
    // Ignore cross-origin or transient unload errors
  }
  return null;
}

function describeHitElement(el: HTMLElement, compRoot: HTMLElement | null): CanvasPin["hit"] {
  const hfId = el.getAttribute("data-hf-id");
  const domId = el.id || null;
  const tag = el.tagName.toLowerCase();
  const selector = domId
    ? `#${CSS.escape(domId)}`
    : hfId
      ? `[data-hf-id="${hfId}"]`
      : el.classList.length > 0
        ? `${tag}.${Array.from(el.classList).slice(0, 2).map((c) => CSS.escape(c)).join(".")}`
        : tag;
  const rawText = (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim().slice(0, 120);
  const r = el.getBoundingClientRect();
  const rootR = compRoot?.getBoundingClientRect();
  const bx = rootR ? r.left - rootR.left : r.left;
  const by = rootR ? r.top - rootR.top : r.top;
  return {
    hfId,
    domId,
    selector,
    tagName: tag,
    textContent: rawText || null,
    boundingBox: {
      x: Math.round(bx),
      y: Math.round(by),
      width: Math.round(r.width),
      height: Math.round(r.height),
    },
  };
}

function readCurrentProjectAndTime(): { projectId: string; currentTimeSec: number } {
  let projectId = "";
  const hash = window.location.hash || "";
  const m = hash.match(/^#project\/([^?/#]+)/);
  if (m) {
    try {
      projectId = decodeURIComponent(m[1]);
    } catch {
      projectId = m[1];
    }
  }
  let currentTimeSec = 0;
  try {
    const iframe = findPreviewIframe();
    const hf = (iframe?.contentWindow as any)?.__hyperframes;
    if (hf && typeof hf.getTime === "function") {
      currentTimeSec = Number(hf.getTime()) || 0;
    } else if (hf && typeof hf.currentTime === "number") {
      currentTimeSec = hf.currentTime;
    }
  } catch {
    // fallback 0
  }
  return { projectId, currentTimeSec };
}

function formatTimeSec(sec: number): string {
  const safe = Math.max(0, sec);
  const m = Math.floor(safe / 60);
  const s = (safe % 60).toFixed(2).padStart(5, "0");
  return `${m}:${s}`;
}

export function buildAnnotatedAiPrompt(pins: CanvasPin[], globalNote: string): string {
  const { projectId, currentTimeSec } = readCurrentProjectAndTime();
  const lines: string[] = [
    "## HyperFrames element edit request v1",
    "Schema version: 1",
    "",
    globalNote.trim() ||
      (pins.length > 0
        ? "Apply the numbered visual markup edits shown on the attached annotated preview frame."
        : "Review and refine this HyperFrames composition."),
    "",
    `Project: ${projectId || "(active)"}`,
    `Playback time: ${formatTimeSec(currentTimeSec)} (${currentTimeSec.toFixed(2)}s)`,
  ];

  if (pins.length > 0) {
    lines.push("", "Annotated canvas markers (matching numbered coral pins/boxes on the attached frame):");
    for (const p of pins) {
      const coord =
        p.kind === "box" && p.x2 != null && p.y2 != null
          ? `box (${Math.round(Math.min(p.x, p.x2) * 100)}%,${Math.round(Math.min(p.y, p.y2) * 100)}%)→(${Math.round(Math.max(p.x, p.x2) * 100)}%,${Math.round(Math.max(p.y, p.y2) * 100)}%)`
          : `point (${Math.round(p.x * 100)}%, ${Math.round(p.y * 100)}%)`;
      const hitBits: string[] = [];
      if (p.hit?.selector) hitBits.push(`selector=${p.hit.selector}`);
      if (p.hit?.hfId) hitBits.push(`data-hf-id=${p.hit.hfId}`);
      if (p.hit?.tagName) hitBits.push(`tag=<${p.hit.tagName}>`);
      if (p.hit?.textContent) hitBits.push(`text="${p.hit.textContent.replace(/"/g, "'")}"`);
      if (p.hit?.boundingBox) {
        const b = p.hit.boundingBox;
        hitBits.push(`bounds=(x=${b.x},y=${b.y},w=${b.width},h=${b.height})`);
      }
      const note = p.note.trim() || "(refine this region)";
      lines.push(
        `${p.number}. [${coord}]${hitBits.length ? ` (${hitBits.join("; ")})` : ""}: ${note}`,
      );
    }
  }

  lines.push(
    "",
    "Guardrails:",
    "- Make targeted edits matching the numbered markers while preserving unrelated timing and layers.",
    "- Preserve valid HyperFrames data-* attributes and composition structure.",
  );
  return lines.join("\n");
}

interface MobileCanvasMarkupProps {
  active: boolean;
  onClose: () => void;
}

export function MobileCanvasMarkup({ active, onClose }: MobileCanvasMarkupProps) {
  const [pins, setPins] = useState<CanvasPin[]>([]);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [globalNote, setGlobalNote] = useState("");
  const [sending, setSending] = useState(false);
  const [dragBox, setDragBox] = useState<{ x1: number; y1: number; x2: number; y2: number } | null>(
    null,
  );
  const [frameRect, setFrameRect] = useState<DOMRect | null>(null);
  const dragStartRef = useRef<{ x: number; y: number; clientX: number; clientY: number } | null>(
    null,
  );
  const surfaceRef = useRef<HTMLDivElement | null>(null);

  // Track exact preview iframe bounding box so pins always align 1:1 with the real video picture.
  useEffect(() => {
    if (!active) return;
    const syncRect = () => {
      const iframe = findPreviewIframe();
      const surf = surfaceRef.current;
      if (!iframe || !surf) {
        setFrameRect(null);
        return;
      }
      const ir = iframe.getBoundingClientRect();
      const sr = surf.getBoundingClientRect();
      if (ir.width > 16 && ir.height > 16) {
        setFrameRect(new DOMRect(ir.left - sr.left, ir.top - sr.top, ir.width, ir.height));
      } else {
        setFrameRect(null);
      }
    };
    syncRect();
    const timer = window.setInterval(syncRect, 350);
    window.addEventListener("resize", syncRect);
    return () => {
      window.clearInterval(timer);
      window.removeEventListener("resize", syncRect);
    };
  }, [active]);

  const toNorm = useCallback(
    (clientX: number, clientY: number) => {
      const surf = surfaceRef.current;
      if (!surf) return { x: 0.5, y: 0.5 };
      const sr = surf.getBoundingClientRect();
      const box = frameRect
        ? { left: sr.left + frameRect.left, top: sr.top + frameRect.top, w: frameRect.width, h: frameRect.height }
        : { left: sr.left, top: sr.top, w: sr.width, h: sr.height };
      const x = Math.max(0.01, Math.min(0.99, (clientX - box.left) / Math.max(1, box.w)));
      const y = Math.max(0.01, Math.min(0.99, (clientY - box.top) / Math.max(1, box.h)));
      return { x, y };
    },
    [frameRect],
  );

  const handlePointerDown = (e: React.PointerEvent<HTMLDivElement>) => {
    if ((e.target as HTMLElement).closest("[data-markup-pin]")) return;
    e.currentTarget.setPointerCapture(e.pointerId);
    const pt = toNorm(e.clientX, e.clientY);
    dragStartRef.current = { x: pt.x, y: pt.y, clientX: e.clientX, clientY: e.clientY };
    setDragBox(null);
  };

  const handlePointerMove = (e: React.PointerEvent<HTMLDivElement>) => {
    const start = dragStartRef.current;
    if (!start) return;
    const dist = Math.hypot(e.clientX - start.clientX, e.clientY - start.clientY);
    if (dist > 14) {
      const cur = toNorm(e.clientX, e.clientY);
      setDragBox({ x1: start.x, y1: start.y, x2: cur.x, y2: cur.y });
    }
  };

  const handlePointerUp = (e: React.PointerEvent<HTMLDivElement>) => {
    const start = dragStartRef.current;
    dragStartRef.current = null;
    if (!start) return;
    const cur = toNorm(e.clientX, e.clientY);
    const dist = Math.hypot(e.clientX - start.clientX, e.clientY - start.clientY);
    const isBox = dist > 14;
    const hitX = isBox ? (start.x + cur.x) / 2 : cur.x;
    const hitY = isBox ? (start.y + cur.y) / 2 : cur.y;
    const hit = hitTestPreviewIframe(hitX, hitY);
    const nextNumber = pins.length + 1;
    const id = `pin-${Date.now()}-${nextNumber}`;
    const newPin: CanvasPin = {
      id,
      number: nextNumber,
      kind: isBox ? "box" : "pin",
      x: isBox ? Math.min(start.x, cur.x) : cur.x,
      y: isBox ? Math.min(start.y, cur.y) : cur.y,
      x2: isBox ? Math.max(start.x, cur.x) : undefined,
      y2: isBox ? Math.max(start.y, cur.y) : undefined,
      note: "",
      hit,
    };
    setDragBox(null);
    setPins((prev) => [...prev, newPin]);
    setSelectedId(id);
  };

  const selectedPin = pins.find((p) => p.id === selectedId) || pins[pins.length - 1] || null;

  const updateNote = (id: string, note: string) => {
    setPins((prev) => prev.map((p) => (p.id === id ? { ...p, note } : p)));
  };

  const removePin = (id: string) => {
    setPins((prev) => {
      const filtered = prev.filter((p) => p.id !== id).map((p, idx) => ({ ...p, number: idx + 1 }));
      setSelectedId(filtered[filtered.length - 1]?.id ?? null);
      return filtered;
    });
  };

  const handleSend = () => {
    setSending(true);
    const prompt = buildAnnotatedAiPrompt(pins, globalNote);
    const iframe = findPreviewIframe();
    const ir = iframe?.getBoundingClientRect();
    const bridge = (window as any).__piAndroidStudio;
    try {
      if (bridge && typeof bridge.captureAndSendAnnotated === "function") {
        const payload = JSON.stringify({
          prompt,
          frameRect: ir
            ? { left: ir.left, top: ir.top, width: ir.width, height: ir.height, dpr: window.devicePixelRatio || 1 }
            : null,
          pins: pins.map((p) => ({
            number: p.number,
            kind: p.kind,
            x: p.x,
            y: p.y,
            x2: p.x2 ?? null,
            y2: p.y2 ?? null,
            note: p.note,
          })),
        });
        bridge.captureAndSendAnnotated(payload);
      } else if (bridge && typeof bridge.sendPromptToAi === "function") {
        bridge.sendPromptToAi(prompt);
      } else {
        navigator.clipboard?.writeText?.(prompt).catch(() => {});
      }
      setPins([]);
      setGlobalNote("");
      setSelectedId(null);
      onClose();
    } finally {
      setSending(false);
    }
  };

  if (!active) return null;

  const boxStyle: React.CSSProperties = frameRect
    ? {
        position: "absolute",
        left: frameRect.left,
        top: frameRect.top,
        width: frameRect.width,
        height: frameRect.height,
      }
    : { position: "absolute", inset: 0 };

  return (
    <>
      {/* Transparent interactive annotation surface strictly over the Preview area */}
      <div
        ref={surfaceRef}
        className="pi-markup-surface"
        onPointerDown={handlePointerDown}
        onPointerMove={handlePointerMove}
        onPointerUp={handlePointerUp}
      >
        <div style={boxStyle} className="pi-markup-frame-box">
          {pins.length === 0 && !dragBox && (
            <div className="pi-markup-hint">
              {tr("点画面标 ①②③，或拖动圈框选中区域", "Tap to drop pins ①②③ or drag to box an area")}
            </div>
          )}

          {dragBox && (
            <div
              className="pi-markup-box-draft"
              style={{
                left: `${Math.min(dragBox.x1, dragBox.x2) * 100}%`,
                top: `${Math.min(dragBox.y1, dragBox.y2) * 100}%`,
                width: `${Math.abs(dragBox.x2 - dragBox.x1) * 100}%`,
                height: `${Math.abs(dragBox.y2 - dragBox.y1) * 100}%`,
              }}
            />
          )}

          {pins.map((p) => {
            const isSel = selectedPin?.id === p.id;
            if (p.kind === "box" && p.x2 != null && p.y2 != null) {
              return (
                <div
                  key={p.id}
                  data-markup-pin="1"
                  onClick={(e) => {
                    e.stopPropagation();
                    setSelectedId(p.id);
                  }}
                  className={`pi-markup-box ${isSel ? "is-selected" : ""}`}
                  style={{
                    left: `${p.x * 100}%`,
                    top: `${p.y * 100}%`,
                    width: `${(p.x2 - p.x) * 100}%`,
                    height: `${(p.y2 - p.y) * 100}%`,
                  }}
                >
                  <span className="pi-markup-badge">{p.number}</span>
                </div>
              );
            }
            return (
              <button
                key={p.id}
                type="button"
                data-markup-pin="1"
                onClick={(e) => {
                  e.stopPropagation();
                  setSelectedId(p.id);
                }}
                className={`pi-markup-pin ${isSel ? "is-selected" : ""}`}
                style={{ left: `${p.x * 100}%`, top: `${p.y * 100}%` }}
              >
                {p.number}
              </button>
            );
          })}
        </div>
      </div>

      {/* Bottom compact markup composer sheet */}
      <div className="pi-markup-composer" onClick={(e) => e.stopPropagation()}>
        <div className="pi-markup-composer-head">
          <div className="pi-markup-composer-title">
            <span className="pi-markup-dot" />
            <span>{tr("画面圈点改 AI", "Visual AI Markup")}</span>
            <span className="pi-markup-count">
              {pins.length > 0 ? tr(`${pins.length} 处标注`, `${pins.length} markers`) : tr("点击画面添加标点", "Tap frame to mark")}
            </span>
          </div>
          <div className="pi-markup-composer-actions">
            {pins.length > 0 && (
              <button
                type="button"
                className="pi-markup-text-btn"
                onClick={() => {
                  setPins([]);
                  setSelectedId(null);
                }}
              >
                {tr("清空", "Clear")}
              </button>
            )}
            <button type="button" className="pi-markup-text-btn" onClick={onClose}>
              {tr("退出", "Done")}
            </button>
          </div>
        </div>

        {pins.length > 0 && (
          <div className="pi-markup-pin-strip">
            {pins.map((p) => (
              <button
                key={p.id}
                type="button"
                className={`pi-markup-pin-chip ${selectedPin?.id === p.id ? "is-selected" : ""}`}
                onClick={() => setSelectedId(p.id)}
              >
                <span className="pi-markup-chip-num">{p.number}</span>
                <span className="pi-markup-chip-label">
                  {p.hit?.domId
                    ? `#${p.hit.domId}`
                    : p.hit?.tagName
                      ? `<${p.hit.tagName}>`
                      : tr(`区域 ${p.number}`, `Spot ${p.number}`)}
                </span>
              </button>
            ))}
          </div>
        )}

        {selectedPin ? (
          <div className="pi-markup-note-row">
            <div className="pi-markup-target-meta">
              <span>
                #{selectedPin.number}{" "}
                {selectedPin.hit?.selector || tr("画面位置", "Canvas spot")}
                {selectedPin.hit?.textContent ? ` · "${selectedPin.hit.textContent.slice(0, 28)}"` : ""}
              </span>
              <button
                type="button"
                className="pi-markup-del-btn"
                onClick={() => removePin(selectedPin.id)}
              >
                {tr("删除", "Remove")}
              </button>
            </div>
            <div className="pi-markup-quick-chips">
              {QUICK_CHIPS.map((chip) => (
                <button
                  key={chip.en}
                  type="button"
                  className="pi-markup-quick-chip"
                  onClick={() => {
                    const prev = selectedPin.note.trim();
                    updateNote(selectedPin.id, prev ? `${prev}；${chip.text}` : chip.text);
                  }}
                >
                  {tr(chip.zh, chip.en)}
                </button>
              ))}
            </div>
            <input
              type="text"
              className="pi-markup-input"
              value={selectedPin.note}
              onChange={(e) => updateNote(selectedPin.id, e.target.value)}
              placeholder={tr(
                `告诉 AI 标注 #${selectedPin.number} 要怎么改…`,
                `Tell AI what to change at marker #${selectedPin.number}…`,
              )}
            />
          </div>
        ) : (
          <input
            type="text"
            className="pi-markup-input"
            value={globalNote}
            onChange={(e) => setGlobalNote(e.target.value)}
            placeholder={tr("可直接描述整体修改，或先点画面打标点…", "Describe an edit or tap the video to place markers…")}
          />
        )}

        <button
          type="button"
          className="pi-markup-send-btn"
          disabled={sending || (pins.length === 0 && !globalNote.trim())}
          onClick={handleSend}
        >
          {sending
            ? tr("正在截图发送…", "Capturing & sending…")
            : tr("带标注图发给 AI", "Send annotated frame to AI")}
        </button>
      </div>
    </>
  );
}
