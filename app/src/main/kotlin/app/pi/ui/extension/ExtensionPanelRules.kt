package app.pi.ui.extension

// 面板的纯规则：只用 Kotlin 标准库，harness `panel-rules` 在裸 JVM 上编译它。

/**
 * 面板的行：数组里的一个元素可以含换行（扩展把一段文件内容整个推过来），按换行拆开，
 * 否则只画第一行就悄悄丢了其余——宿主最不该有的一种失败。总行数封顶，防止病态输入。
 */
internal fun panelRows(lines: List<String>): List<String> {
    val out = ArrayList<String>()
    for (line in lines) {
        if (!line.contains('\n')) out += line else out += line.split('\n')
        if (out.size >= MAX_PANEL_ROWS) return out.take(MAX_PANEL_ROWS)
    }
    return out
}

/** 面板标题：key 的人话版。宿主不知道 `web-activity` 是什么，所以只换分隔符，不翻译。 */
internal fun widgetCaption(key: String): String? =
    key.trim().replace('-', ' ').replace('_', ' ').takeIf { it.isNotEmpty() }

/** 一行等宽字符 [charPx] 宽、可用像素 [widthPx]（含两侧装饰 [chromePx]）→ 列数，限定在宿主能接受的范围。 */
internal fun columnsFor(widthPx: Int, chromePx: Int, charPx: Int): Int =
    ((widthPx - chromePx) / charPx.coerceAtLeast(1)).coerceIn(MIN_COLUMNS, MAX_COLUMNS)

/** 浮点精确字宽换算列数，避免小字号下整型截断把列数多算 5%–15% 导致右边缘被裁。 */
internal fun columnsForFloat(widthPx: Int, chromePx: Int, charPx: Float): Int =
    if (charPx <= 0f) MAX_COLUMNS
    else kotlin.math.floor(((widthPx - chromePx).coerceAtLeast(0)) / charPx).toInt().coerceIn(MIN_COLUMNS, MAX_COLUMNS)

internal const val COLLAPSED_ROWS = 3
internal const val MAX_PANEL_ROWS = 200
internal const val MIN_COLUMNS = 20
internal const val MAX_COLUMNS = 200

/**
 * 官方 Pi 扩展（TUI 工厂面板、自定义工具/消息/条目渲染）均按桌面标准终端（≥ 80 列）设计。
 * 竖屏手机若直接把 44–48 列回传给宿主，扩展会在内部提前截断为 `...`，同时令卡片横向滚动失去溢出空间；
 * 因此对面板与块级渲染列宽保留 80 列桌面下限，大屏/横屏（> 80 列）仍按实测列宽自然铺开。
 */
internal const val EXTENSION_MIN_RENDER_COLUMNS = 80

internal fun effectiveExtensionColumns(measuredColumns: Int): Int =
    if (measuredColumns <= 0) EXTENSION_MIN_RENDER_COLUMNS
    else measuredColumns.coerceIn(EXTENSION_MIN_RENDER_COLUMNS, MAX_COLUMNS)

/**
 * 交互式表面弹窗的列宽同步规则：
 *  - 适配模式（`fitWidth = true`）：按当前缩放到视口的列数重绘；
 *  - 原字号模式（`fitWidth = false`）：保持已有列宽（或目标内容列宽）不变，仅放大字号并由横向滚动浏览，
 *    绝不向扩展回传窄列数导致内容被二次截断或「适配」按钮消失。
 */
internal fun surfaceSheetResizeColumns(
    fitWidth: Boolean,
    viewportCols: Int,
    currentMeasuredCols: Int,
    targetCols: Int,
): Int {
    val safeViewport = viewportCols.coerceIn(MIN_COLUMNS, MAX_COLUMNS)
    if (fitWidth) return safeViewport
    return maxOf(safeViewport, currentMeasuredCols, targetCols).coerceIn(MIN_COLUMNS, MAX_COLUMNS)
}

internal const val FOOTER_COLLAPSED_ROWS = 2
internal const val HEADER_COLLAPSED_ROWS = 2
internal const val PLACEMENT_BELOW = "belowEditor"

/**
 * 终端按键 → 组件 `handleInput` 收到的字节序列（pi 的 TUI 吃的就是这些）。
 * 按键条上的每个键、文字输入框里的退格都从这里取，不在界面里手写转义码。
 */
internal object SurfaceKeys {
    const val UP = "\u001b[A"
    const val DOWN = "\u001b[B"
    const val RIGHT = "\u001b[C"
    const val LEFT = "\u001b[D"
    const val ENTER = "\r"
    const val ESC = "\u001b"
    const val TAB = "\t"
    const val SHIFT_TAB = "\u001b[Z"
    const val BACKSPACE = "\u007f"
    const val SPACE = " "
    const val PAGE_UP = "\u001b[5~"
    const val PAGE_DOWN = "\u001b[6~"
    const val HOME = "\u001b[H"
    const val END = "\u001b[F"
    const val CTRL_C = "\u0003"
    const val CTRL_D = "\u0004"
}
