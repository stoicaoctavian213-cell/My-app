package com.apple.siri.clean

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/** Озвучка ответов. Живёт на уровне процесса, чтобы речь не обрывалась при открытии приложения. */
object Speaker {
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null

    private fun clean(t: String): String =
        t.replace(Regex("[\\x{1F000}-\\x{1FFFF}\\x{2600}-\\x{27BF}\\x{FE0F}]"), "")
            .replace(Regex("[*_#`>]"), "")
            .trim()

    fun speak(ctx: Context, text: String) {
        if (!Prefs.speak(ctx)) return
        val t = clean(text)
        if (t.isEmpty()) return
        val e = tts
        if (e != null && ready) { say(e, t); return }
        pending = t
        if (e == null) {
            tts = TextToSpeech(ctx.applicationContext) { st ->
                ready = st == TextToSpeech.SUCCESS
                val p = pending
                pending = null
                val engine = tts
                if (ready && p != null && engine != null) say(engine, p)
                // Если движок не поднялся, забываем его: иначе озвучка молчала бы до перезапуска приложения
                if (!ready) {
                    try { engine?.shutdown() } catch (_: Exception) {}
                    tts = null
                }
            }
        }
    }

    private fun say(e: TextToSpeech, t: String) {
        val cjk = t.any { it in '\u4e00'..'\u9fff' }
        val kana = t.any { it in '\u3040'..'\u30ff' }
        val hangul = t.any { it in '\uac00'..'\ud7af' }
        e.setLanguage(when {
            cyr(t) -> Locale("ru", "RU")
            kana -> Locale.JAPANESE
            hangul -> Locale.KOREAN
            cjk -> Locale.CHINESE
            else -> Locale.getDefault()
        })
        e.stop()
        val parts = ArrayList<String>()
        var cur = StringBuilder()
        for (s in t.split(Regex("(?<=[.!?\\n])\\s+"))) {
            // у TextToSpeech есть предел длины одной реплики (~4000 символов): режем и слишком длинные «предложения»
            for (piece in s.chunked(3000)) {
                if (cur.isNotEmpty() && cur.length + piece.length > 3000) { parts.add(cur.toString()); cur = StringBuilder() }
                cur.append(piece).append(' ')
            }
        }
        if (cur.isNotBlank()) parts.add(cur.toString())
        parts.forEachIndexed { i, p ->
            e.speak(p, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "siri$i")
        }
    }

    fun stop() {
        pending = null          // иначе недосказанная реплика прозвучала бы после закрытия окна
        try { tts?.stop() } catch (_: Exception) {}
    }
}
