package com.apple.siri.clean

import android.content.Context
import android.media.MediaPlayer

class SoundManager(private val ctx: Context) {
    private var activate: MediaPlayer? = null
    private var thinking: MediaPlayer? = null
    private var response: MediaPlayer? = null

    private fun once(res: Int): MediaPlayer? =
        MediaPlayer.create(ctx, res)?.also { mp ->
            mp.setOnCompletionListener { it.release() }
            mp.start()
        }

    private fun kill(mp: MediaPlayer?) {
        try { mp?.stop() } catch (_: Exception) {}
        try { mp?.release() } catch (_: Exception) {}
    }

    fun playActivate() {
        stopAll()
        activate = once(R.raw.activate_sound)
    }

    fun startThinking() {
        kill(thinking)
        thinking = MediaPlayer.create(ctx, R.raw.thinking_sound)?.also {
            it.isLooping = true
            it.start()
        }
    }

    fun stopThinking() {
        kill(thinking)
        thinking = null
    }

    fun playResponse() {
        stopThinking()
        kill(response)
        response = once(R.raw.response_sound)
    }

    private fun stopAll() {
        kill(activate); activate = null
        stopThinking()
        kill(response); response = null
    }

    fun release() = stopAll()
}
