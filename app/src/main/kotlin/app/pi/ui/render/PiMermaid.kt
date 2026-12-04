package app.pi.ui.render

/**
 * pi's `markdown.mermaid` setting: `settings-manager.ts:62-66` (`MermaidRenderingMode`,
 * `"off" | "final" | "streaming"`, documented default `"streaming"`).
 *
 * `off` never renders a mermaid fence; `final` renders once the message has stopped
 * streaming; `streaming` renders during the stream as well. Diagrams are rendered as
 * native SVG by [app.pi.ui.render.rich.svg.PiMermaidRenderEngine].
 */
internal enum class PiMermaidMode { Off, Final, Streaming }
