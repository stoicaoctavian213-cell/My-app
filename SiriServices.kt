package com.apple.siri.clean

import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.text.InputType
import android.view.View

class SiriVoiceInteractionService : VoiceInteractionService()

class SiriSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = SiriSession(this)
}

class SiriSession(ctx: Context) : VoiceInteractionSession(ctx) {
    override fun onCreate() {
        super.onCreate()
        setUiEnabled(false)
        ScreenContext.session = this
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        ScreenContext.bitmap = null
        ScreenContext.text = ""
        ScreenContext.app = ""
        ScreenContext.focusedText = ""
        ScreenContext.selectedAny = ""
        startAssistantActivity(
            Intent(context, SiriOverlayActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        )
    }

    override fun onHandleAssist(data: Bundle?, structure: AssistStructure?, content: AssistContent?) {
        super.onHandleAssist(data, structure, content)
        if (structure == null) return
        try {
            val pkg = structure.activityComponent?.packageName.orEmpty()
            if (pkg == context.packageName) return
            ScreenContext.app = try {
                context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
            } catch (e: Exception) { pkg }
            ScreenContext.text = extractText(structure)
        } catch (_: Exception) {}
    }

    private fun extractText(s: AssistStructure): String {
        val out = LinkedHashSet<String>()
        var total = 0
        var focusedText = ""
        var selectedAny = ""
        fun walk(n: AssistStructure.ViewNode) {
            if (n.visibility != View.VISIBLE || total > 6000) return
            val isPassword = (n.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT &&
                (n.inputType and InputType.TYPE_MASK_VARIATION).let {
                    it == InputType.TYPE_TEXT_VARIATION_PASSWORD || it == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD || it == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                }
            if (!isPassword) {
                // Для Writing Tools: поле, в котором стоит курсор, и выделенный текст
                val raw = n.text?.toString().orEmpty()
                val s0 = n.textSelectionStart
                val e0 = n.textSelectionEnd
                if (focusedText.isEmpty() && n.isFocused && (n.inputType and InputType.TYPE_MASK_CLASS) != 0 && raw.isNotBlank()) focusedText = raw
                if (selectedAny.isEmpty() && s0 >= 0 && e0 > s0 && e0 <= raw.length) selectedAny = raw.substring(s0, e0)
                val t = n.text?.toString()?.trim().orEmpty()
                val d = n.contentDescription?.toString()?.trim().orEmpty()
                val piece = t.ifEmpty { d }
                if (piece.isNotEmpty() && piece.length < 2000 && out.add(piece)) total += piece.length
            }
            for (i in 0 until n.childCount) walk(n.getChildAt(i))
        }
        for (i in 0 until s.windowNodeCount) walk(s.getWindowNodeAt(i).rootViewNode)
        ScreenContext.focusedText = focusedText
        ScreenContext.selectedAny = selectedAny
        return out.joinToString("\n")
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        ScreenContext.bitmap = screenshot
    }

    override fun onDestroy() {
        if (ScreenContext.session === this) ScreenContext.session = null
        super.onDestroy()
    }
}

/** Stub: required by Android to list the app as a digital assistant. Speech is handled by the Google recognizer. */
class SiriRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        listener?.error(SpeechRecognizer.ERROR_CLIENT)
    }
    override fun onCancel(listener: Callback?) {}
    override fun onStopListening(listener: Callback?) {}
}
