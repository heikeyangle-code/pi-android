package app.pi.bridge

/**
 * The four native device capability groups in「设置 → 设备能力」.
 *
 * Every group is an explicit user opt-in (`defaultEnabled = false`), so when all
 * groups are off, the Pi bridge extension injects zero device tools and consumes
 * strictly 0 prompt tokens.
 */
enum class DeviceCapability(
    val id: String,
    val title: String,
    val summary: String,
    val defaultEnabled: Boolean,
) {
    MediaLibrary(
        id = "media_library",
        title = "相册与素材库",
        summary = "MediaStore 检索相册图片/视频/音频、轨道元数据探测、抽关键帧与写入相册",
        defaultEnabled = false,
    ),

    VideoEngine(
        id = "video_engine",
        title = "硬件视频剪辑",
        summary = "HyperFrames HTML 原生硬件生产端（Media3 无损直通 / 混合叠层 / WebView+MediaCodec）与 pimedia CLI",
        defaultEnabled = false,
    ),

    GpuRenderer(
        id = "gpu_renderer",
        title = "GPU 与网页渲染",
        summary = "持久化硬件加速无头 WebView 浏览器（点击、输入、抓包、PDF、Cookie）",
        defaultEnabled = false,
    ),

    ShizukuShell(
        id = "shizuku_shell",
        title = "Shizuku 设备 Shell",
        summary = "通过 Shizuku 官方 UserService（兼容 Sui）以 ADB（uid=2000）或 Root 身份执行系统命令",
        defaultEnabled = false,
    ),

    ;

    companion object {
        fun fromId(id: String?): DeviceCapability? =
            if (id == null) null else entries.firstOrNull { it.id == id }
    }
}

/**
 * Live state of a capability group, shown in Settings and reported by `/app/health`.
 */
data class DeviceCapabilityState(
    val capability: DeviceCapability,
    val enabled: Boolean,
    val enabledForSession: Boolean,
    val usable: Boolean,
    val reason: String?,
)
