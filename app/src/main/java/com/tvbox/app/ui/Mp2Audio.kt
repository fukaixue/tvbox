package com.tvbox.app.ui

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer

/**
 * 直播 MPEG-1/2 音频（mp2）兜底。
 * 部分 IPTV 组播流（尤其 /PLTV/ 与 live.php 透传源）携带 MPEG-1 Layer II 音轨，
 * 设备 MediaCodec 不支持时音频渲染器反复初始化失败导致整条流黑屏。
 * 检测到音频解码失败时禁用音轨重启加载，保证画面可看；再次切换频道后自动恢复。
 */
@OptIn(UnstableApi::class)
internal class Mp2Audio {

    /** 用户设置：允许 mp2 音轨兜底（AppSettings.mp2AudioEnabled）。 */
    var enabled: Boolean = false

    /** 本次流内是否已触发过禁音兜底，避免无限重启。 */
    private var fallbackUsed: Boolean = false

    /** 每次换源/换线路时复位。 */
    fun startStream() {
        fallbackUsed = false
    }

    /**
     * 播放错误若为 MPEG 音频解码失败且尚未兜底过：禁用音轨并重新 prepare，返回 true 表示已处理。
     */
    fun retryWithSystem(player: ExoPlayer, error: PlaybackException): Boolean {
        if (!enabled || fallbackUsed) return false
        if (!error.isMp2AudioFailure()) return false
        fallbackUsed = true
        runCatching {
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
            player.prepare()
        }
        return true
    }

    private fun PlaybackException.isMp2AudioFailure(): Boolean {
        val renderer = this as? ExoPlaybackException ?: return false
        if (renderer.type != ExoPlaybackException.TYPE_RENDERER) return false
        // MPEG-1 Layer II / MPEG-1 Layer III 音轨（含小写变体）。
        val mime = renderer.rendererFormat?.sampleMimeType?.lowercase() ?: return false
        val isMpegAudio = mime == "audio/mpeg" || mime == "audio/mpeg-l2"
        return isMpegAudio &&
            errorCode in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..
            PlaybackException.ERROR_CODE_DECODING_FAILED
    }
}

