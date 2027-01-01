package ernest.ascrcpy.scrcpy

/** @param maxSize Maximum video dimension in pixels, or zero for no requested size limit. */
data class ScrcpyConfig(
    val maxSize: Int = 1920,
    val videoBitRate: Int = 8_000_000,
    val maxFps: Int = 60,
    val audioEnabled: Boolean = true,
    /** Null disables the experimental UDP video gateway. */
    val udpGatewayHost: String? = null,
    val udpGatewayPort: Int = 41690,
    /** Enables adaptive bitrate switching when using the UDP video gateway. */
    val adaptiveBitrate: Boolean = false,
) {
    init {
        require(maxSize >= 0)
        require(videoBitRate > 0)
        require(maxFps > 0)
        require(udpGatewayHost == null || udpGatewayHost.isNotBlank())
        require(udpGatewayPort in 1..65535)
    }
}

data class VideoSize(val width: Int, val height: Int)

sealed interface ScrcpyState {
    data object Idle : ScrcpyState
    data object InstallingServer : ScrcpyState
    data object StartingServer : ScrcpyState
    data object ConnectingStreams : ScrcpyState
    data class Streaming(
        val videoSize: VideoSize,
        val stats: kotlinx.coroutines.flow.StateFlow<VideoStats>? = null,
    ) : ScrcpyState
    data class Failed(val cause: Throwable) : ScrcpyState
}
