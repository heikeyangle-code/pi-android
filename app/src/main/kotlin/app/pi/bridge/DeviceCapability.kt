package app.pi.bridge

/**
 * The three native media & GPU capability groups in「设置 → 设备能力」.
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
        summary = "MediaStore 检索相册图片/视频/音频、Media3 Inspector 读元数据与抽关键帧、写入相册",
        defaultEnabled = false,
    ),

    VideoEngine(
        id = "video_engine",
        title = "硬件视频剪辑",
        summary = "Media3 Transformer 硬件裁剪拼接、静图转视频、叠字/贴纸、多轨混音与 GLSL GPU 滤镜",
        defaultEnabled = false,
    ),

    GpuRenderer(
        id = "gpu_renderer",
        title = "GPU 画面渲染",
        summary = "WebView + MediaCodec 确定性逐帧渲染 HTML/SVG/WebGL 动画，与 AGSL RuntimeShader 着色器出图/视频",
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
