package com.apple.siri.clean

import android.Manifest
import android.content.Intent
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private val Phrases = listOf(
    "«Привет, Сири, какая сегодня погода?»",
    "«Привет, Сири, отправь сообщение»",
    "«Сири, поставь таймер на три минуты»",
    "«Привет, Сири, проложи маршрут домой»",
    "«Сири, включи музыку»",
)
private val Intro = listOf(
    "Siri AI" to "Siri — умный помощник: помогает находить информацию и делать дела. Просто говори или печатай своими словами.",
    "Говори с Siri" to "Скажи «Сири» или «Привет, Сири», чтобы поговорить.",
    "Пиши Siri" to "Потяни вниз по центру верхнего края или дважды коснись нижнего края, чтобы напечатать запрос.",
)
private const val READY = 8   // 0..2 вступление, 3..7 фразы, 8 готово

/** Настройка «Привет, Сири»: как в iOS, но на русском и в стеклянном дизайне Siri AI. */
class SiriSetupActivity : ComponentActivity() {
    private var page by mutableIntStateOf(0)
    private val level = mutableFloatStateOf(0f)
    private var waiting by mutableStateOf(false)     // распознаватель молчит: предлагаем повторить
    private var rec: SpeechRecognizer? = null
    private var player: MediaPlayer? = null
    private var tries = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Hotword.pause(applicationContext)
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent { Screen() }
    }

    override fun onStart() {
        super.onStart()
        // после возврата из другого приложения слушаем фразу снова (onStop выключает микрофон)
        val p = page
        if (p in 3..7) { tries = 0; window.decorView.postDelayed({ if (page == p) listen(p) }, 500) }
    }

    override fun onStop() {
        super.onStop()
        stopVoice()
        player?.release(); player = null
    }

    override fun onDestroy() {
        stopVoice()
        Hotword.resume()
        super.onDestroy()
    }

    private fun chime(n: Int) {
        val res = intArrayOf(R.raw.setup_1, R.raw.setup_2, R.raw.setup_3, R.raw.setup_4, R.raw.setup_5, R.raw.setup_6)[n]
        player?.release()
        player = MediaPlayer.create(this, res)?.apply { start() }
    }

    private fun stopVoice() {
        level.floatValue = 0f
        rec?.destroy()
        rec = null
    }

    private fun listen(forPage: Int) {
        stopVoice()
        if (page != forPage || forPage !in 3..7 || !Hotword.hasMic(this)) return
        waiting = false
        val r = Hotword.newRecognizer(this)
        rec = r
        r.setRecognitionListener(object : RecognitionListener {
            private fun heard(b: Bundle?) {
                if (rec !== r || page != forPage) return
                val texts = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                if (texts.any { Hotword.match(it) != null }) {
                    stopVoice()
                    window.decorView.postDelayed({ if (page == forPage) page++ }, 500)
                }
            }
            private fun again() {
                if (rec !== r) return
                level.floatValue = 0f
                if (++tries < 4) window.decorView.postDelayed({ if (rec === r) listen(forPage) }, 600)
                else { stopVoice(); waiting = true }
            }
            override fun onPartialResults(partialResults: Bundle?) = heard(partialResults)
            override fun onResults(results: Bundle?) { heard(results); again() }
            override fun onError(error: Int) = again()
            override fun onRmsChanged(rmsdB: Float) { level.floatValue = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { level.floatValue = 0f }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        )
    }

    private fun finishSetup() {
        Prefs.setHotword(this, true)
        Hotword.paused = false
        Hotword.start(applicationContext)
        finish()
    }

    @Composable
    private fun Screen() {
        val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) page = 3 else finish()
        }
        LaunchedEffect(page) {
            stopVoice()
            tries = 0
            waiting = false
            if (page in 3..READY) chime(page - 3)
            if (page in 3..7) { delay(1300); listen(page) }   // слушаем после звука
        }
        val clock = remember { mutableFloatStateOf(0f) }
        LaunchedEffect(Unit) { while (true) withFrameNanos { clock.floatValue = (it % 3_600_000_000_000L) / 1_000_000_000f } }
        val lvl by animateFloatAsState(level.floatValue, tween(80), label = "lvl")
        val screenW = LocalConfiguration.current.screenWidthDp.dp

        Box(Modifier.fillMaxSize().background(Color.Black)) {
            // тихое серебристо-голубое свечение вместо радужного фона
            Canvas(Modifier.fillMaxSize()) {
                val t = clock.floatValue
                listOf(Color(0xFF2B4C7E), Color(0xFF5A5F73), Color(0xFF4A2F5C)).forEachIndexed { i, c ->
                    val o = Offset(
                        size.width * (0.5f + 0.4f * kotlin.math.sin(t * 0.35f + i * 2.1f)),
                        size.height * (0.45f + 0.25f * kotlin.math.cos(t * 0.27f + i * 1.7f))
                    )
                    drawCircle(Brush.radialGradient(listOf(c.copy(alpha = if (page in 3..7) 0.55f else 0.25f), Color.Transparent), o, size.width), size.width, o)
                }
            }
            AnimatedContent(
                targetState = page, label = "page",
                transitionSpec = { fadeIn(tween(500, delayMillis = 150)) togetherWith fadeOut(tween(300)) }
            ) { p ->
                Column(
                    Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 28.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (p in 3..7) {
                        Box(Modifier.fillMaxWidth()) {
                            Text("Отмена", color = Color.White.copy(0.8f), fontSize = 17.sp, modifier = Modifier.clickable { finish() })
                            Text("${p - 2} из 5", color = Color.White.copy(0.6f), fontSize = 15.sp, modifier = Modifier.align(Alignment.Center))
                        }
                        Spacer(Modifier.height(24.dp))
                        Drop(screenW * 0.55f, clock, { lvl }, Modifier.clickable { tries = 0; listen(p) })
                        Spacer(Modifier.weight(1f))
                        Text(if (p == 7) "И наконец, скажи" else "Скажи", color = Color.White.copy(0.65f), fontSize = 17.sp)
                        Text(Phrases[p - 3], color = Color.White, fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 14.dp))
                        Text(if (waiting) "Не расслышала. Нажми на каплю и повтори" else "своему телефону",
                            color = Color.White.copy(0.65f), fontSize = 15.sp, textAlign = TextAlign.Center)
                        Spacer(Modifier.weight(1.4f))
                        Text("Пропустить", color = Color(0xFF9FC4FF), fontSize = 17.sp, modifier = Modifier.clickable { page++ }.padding(12.dp))
                    } else {
                        Text("Отмена", color = Color(0xFF9FC4FF), fontSize = 17.sp,
                            modifier = Modifier.align(Alignment.Start).clickable { finish() })
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Phone(screenW, clock, p) }
                        val (title, body) = if (p == READY) "Siri готова" to
                            "Теперь говори «Сири» или «Привет, Сири» в начале запроса. Если модель речи ещё не скачана, нужен интернет (~45 МБ)."
                        else Intro[p]
                        Text(title, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                        Text(body, color = Color.White.copy(0.7f), fontSize = 15.sp, textAlign = TextAlign.Center,
                            modifier = Modifier.padding(top = 10.dp, bottom = 22.dp).heightIn(min = 64.dp))
                        Box(
                            Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(50)).background(Color.White).clickable {
                                when {
                                    p == READY -> finishSetup()
                                    p == 2 && !Hotword.hasMic(this@SiriSetupActivity) -> mic.launch(Manifest.permission.RECORD_AUDIO)
                                    else -> page = p + 1
                                }
                            },
                            contentAlignment = Alignment.Center
                        ) { Text(if (p == READY) "Готово" else "Продолжить", color = Color.Black, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
        }
    }

    /** Стеклянная капля Siri AI. */
    @Composable
    private fun Drop(width: Dp, clock: MutableFloatState, level: () -> Float, modifier: Modifier = Modifier) {
        val px = with(LocalDensity.current) { width.toPx() }
        val box = modifier.width(width).height(width * 0.75f)
        if (hasSiriShader) {
            SiriGlass(box, false, px / 0.4f, { clock.floatValue }, level, { 1f })
        } else {
            Box(box.clip(RoundedCornerShape(50)).background(Brush.verticalGradient(listOf(Color.Black, Color(0xFF2A3550), Color(0xFF9FB4D8)))))
        }
    }

    /** Силуэт телефона с каплей сверху. */
    @Composable
    private fun Phone(screenW: Dp, clock: MutableFloatState, p: Int) {
        val w = screenW * 0.56f
        Box(Modifier.width(w).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
            Canvas(Modifier.fillMaxSize()) {
                val cr = CornerRadius(40.dp.toPx())
                drawRoundRect(Color(0xFF0B0B10), cornerRadius = cr)
                drawRoundRect(Brush.verticalGradient(listOf(Color(0xFF9AA4B8), Color(0xFF2C3040))), cornerRadius = cr, style = Stroke(3.dp.toPx()))
                if (p == 2) {
                    val k = (clock.floatValue % 1.4f) / 1.4f
                    val o = Offset(size.width / 2, size.height - 22.dp.toPx())
                    drawCircle(Color.White, 14.dp.toPx() + 22.dp.toPx() * k, o, alpha = 0.35f * (1f - k))
                    drawCircle(Color.White, 13.dp.toPx(), o, alpha = 0.7f)
                }
            }
            Drop(w * 0.62f, clock, { 0.25f + 0.2f * kotlin.math.sin(clock.floatValue * 3f) }, Modifier.padding(top = 4.dp))
        }
    }
}
