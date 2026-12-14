package com.apple.siri.clean

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class Phase { Listening, Typing, Thinking, Answer }

private val SiriPink = Color(0xFFFF2A85)
private val SiriPurple = Color(0xFF8A2BE2)
private val SiriBlue = Color(0xFF00BFFF)
private val SiriOrange = Color(0xFFFF8C00)

class SiriOverlayActivity : ComponentActivity() {
    private lateinit var sound: SoundManager
    private var recognizer: SpeechRecognizer? = null
    private val level = mutableFloatStateOf(0f)
    private var phase by mutableStateOf(Phase.Listening)
    private var reply by mutableStateOf<Reply?>(null)
    private var scanning by mutableStateOf(false)
    private var closing by mutableStateOf(false)
    private var ghost by mutableStateOf(false)   // на время скриншота окно Siri невидимо
    private var heard by mutableStateOf("")
    private var launchId by mutableIntStateOf(0)
    private var retries = 0
    private var lensShot by mutableStateOf<android.graphics.Bitmap?>(null)   // фон под стеклом капли
    private var pulled by mutableStateOf(false)

    companion object {
        @Volatile var alive = false
    }

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) beginVoice() else phase = Phase.Typing
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        alive = true
        Foreground.set(this)
        Hotword.pause(applicationContext)          // микрофон нужен окну, слушалку «Привет, Сири» приостанавливаем
        try {
            getSystemService(android.app.NotificationManager::class.java).cancel(Hotword.LAUNCH_NOTIF)
        } catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= 27) {              // показываться и на экране блокировки (при вызове голосом)
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        enableEdgeToEdge()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        window.setBackgroundDrawable(ColorDrawable(0))
        if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced = false
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        sound = SoundManager(this)
        Music.silenceOwnSounds = { sound.stopThinking() }
        setContent { Overlay() }
        startFresh()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        startFresh()
    }

    private fun startFresh() {
        launchId++
        closing = false
        reply = null
        scanning = false
        heard = ""
        retries = 0
        Speaker.stop()
        sound.playActivate()
        pulled = intent?.getBooleanExtra("pulled", false) == true
        val typeOnly = intent?.getBooleanExtra("type", false) == true
        intent?.removeExtra("pulled")
        intent?.removeExtra("type")
        val cmd = intent?.getStringExtra("cmd")
        if (cmd != null) {
            intent.removeExtra("cmd")
            submit(cmd)
        } else if (typeOnly) {
            recognizer?.cancel()
            level.floatValue = 0f
            phase = Phase.Typing
        } else {
            phase = Phase.Listening
            lensShot = null
            grabLens()
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) beginVoice()
            else micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /** Снимок того, что под каплей, для эффекта стекла. Без службы спецвозможностей капля просто прозрачная. */
    private fun grabLens() {
        val svc = SiriAccessibilityService.instance ?: return
        lifecycleScope.launch {
            ghost = true
            try {
                delay(80)
                lensShot = kotlinx.coroutines.withTimeoutOrNull(700L) { svc.capture() }
            } finally { ghost = false }
        }
    }

    /** Остров сворачивается обратно в капсулу, затем окно закрывается. */
    private fun close() {
        if (closing) return
        Speaker.stop()
        closing = true
        lifecycleScope.launch { delay(260); finish() }
    }

    /** Раньше глушил системные потоки и мог сбрасывать беззвучный режим. Теперь ничего не меняет. */
    @Suppress("UNUSED_PARAMETER")
    private fun muteBeeps(on: Boolean) {}

    private fun newRecognizer(): SpeechRecognizer {
        val g = ComponentName("com.google.android.googlequicksearchbox", "com.google.android.voicesearch.serviceapi.GoogleRecognitionService")
        return try {
            packageManager.getServiceInfo(g, 0)
            SpeechRecognizer.createSpeechRecognizer(this, g)
        } catch (e: Exception) {
            SpeechRecognizer.createSpeechRecognizer(this)
        }
    }

    private fun beginVoice() {
        muteBeeps(true)
        recognizer?.destroy()
        val r = newRecognizer()
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) { level.floatValue = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { level.floatValue = 0f }
            override fun onError(error: Int) {
                muteBeeps(false)
                level.floatValue = 0f
                if (phase != Phase.Listening) return
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) restartListening()
                else phase = Phase.Typing
            }
            override fun onResults(results: Bundle?) {
                val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!t.isNullOrBlank()) submit(t) else restartListening()
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!t.isNullOrBlank() && phase == Phase.Listening) heard = t
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
        )
    }

    /** Не закрываемся, если пользователь пока молчит: слушаем дальше, потом показываем ввод текста. */
    private fun restartListening() {
        if (retries++ < 10) {
            lifecycleScope.launch {
                delay(200)
                if (phase == Phase.Listening) beginVoice()
            }
        } else {
            phase = Phase.Typing
        }
    }

    private fun toVoice() {
        retries = 0
        heard = ""
        WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
        phase = Phase.Listening
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) beginVoice()
        else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun toTyping() {
        pulled = false
        muteBeeps(false)
        recognizer?.cancel()
        level.floatValue = 0f
        phase = Phase.Typing
    }

    private fun submit(q: String) {
        if (q.isBlank()) return
        muteBeeps(false)
        recognizer?.cancel()
        level.floatValue = 0f
        WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
        heard = q
        phase = Phase.Thinking
        scanning = Assistant.isScreenCommand(q)
        sound.startThinking()
        lifecycleScope.launch {
            if (Assistant.isScreenCommand(q)) captureScreen()
            val r = try {
                kotlinx.coroutines.withTimeoutOrNull(60000L) { Assistant.handle(applicationContext, q) }
                    ?: Reply("Sorry, that took too long. Please try again.")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Reply("Sorry, something went wrong. ${e.message ?: ""}".trim())
            }
            scanning = false
            sound.playResponse()
            reply = r
            if (!r.big) Speaker.speak(applicationContext, r.speech ?: r.text)
            phase = Phase.Answer
        }
    }

    /** Скрываем окно Siri, снимаем настоящий скриншот экрана под ним и текст приложения. */
    private suspend fun captureScreen() {
        val svc = SiriAccessibilityService.instance ?: return
        try {
            val (text, app) = svc.screenText()
            ghost = true
            delay(350)
            val shot = svc.capture()
            ghost = false
            ScreenContext.bitmap = shot
            ScreenContext.text = text
            ScreenContext.app = app
        } catch (e: Exception) { ghost = false }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        muteBeeps(false)
        Music.silenceOwnSounds = null
        sound.release()
        try { recognizer?.cancel() } catch (_: Exception) {}
        recognizer?.destroy()
        recognizer = null
        ScreenContext.session?.hide()
        alive = false
        Foreground.clear(this)
        super.onDestroy()
        Hotword.resume()                          // вернуть прослушивание «Привет, Сири»
    }

    @Composable
    private fun Overlay() {
        val lvl by animateFloatAsState(level.floatValue, tween(80), label = "lvl")

        // Общие часы для покадровых анимаций (кольцо точек, радужная волна).
        // Читаются только внутри Canvas, поэтому перерисовывается лишь рисунок, а не весь экран.
        val clock = remember { mutableFloatStateOf(0f) }
        LaunchedEffect(Unit) {
            while (true) withFrameNanos { clock.floatValue = (it % 3_600_000_000_000L) / 1_000_000_000f }
        }

        // Положение «острова»: по центру выреза камеры (если он есть), иначе по центру строки состояния.
        val view = LocalView.current
        val density = LocalDensity.current
        var topPad by remember { mutableStateOf(10.dp) }
        LaunchedEffect(view) {
            repeat(20) {
                val ins = view.rootWindowInsets
                if (ins != null) {
                    var cyPx = -1f
                    if (Build.VERSION.SDK_INT >= 28) {
                        val hole = ins.displayCutout?.boundingRects
                            ?.filter { it.top <= 2 && it.height() < view.height / 6 }
                            ?.minByOrNull { kotlin.math.abs(it.exactCenterX() - view.width / 2f) }
                        if (hole != null) cyPx = hole.exactCenterY()
                    }
                    topPad = with(density) {
                        if (cyPx > 0f) maxOf(4.dp, cyPx.toDp() - IdleH / 2)
                        else {
                            val sb = WindowInsetsCompat.toWindowInsetsCompat(ins)
                                .getInsets(WindowInsetsCompat.Type.statusBars()).top
                            maxOf(4.dp, (sb.toDp() - IdleH) / 2)
                        }
                    }
                    return@LaunchedEffect
                }
                delay(30)
            }
        }

        // Появление: сначала обычная «капсула» острова, через кадр она раскрывается в каплю.
        var appeared by remember { mutableStateOf(false) }
        LaunchedEffect(launchId) { appeared = false; delay(260); appeared = true }

        // Этапы «думаю» как на видео: только точки → «Searching» → «Looking into it».
        var stage by remember { mutableIntStateOf(0) }
        LaunchedEffect(phase, launchId) {
            if (phase == Phase.Thinking) {
                stage = 0; delay(1100)
                stage = 1; delay(2800)
                stage = 2
            } else stage = 0
        }
        val statusText = when {
            scanning -> "Looking at screen"
            stage >= 2 -> "Looking into it"
            else -> "Searching"
        }

        val mode = when {
            closing || phase == Phase.Typing || !appeared -> Island.Hidden
            phase == Phase.Listening -> Island.Listen
            phase == Phase.Thinking -> if (stage == 0) Island.ThinkSmall else Island.ThinkWide
            else -> Island.Answer
        }
        val screenW = LocalConfiguration.current.screenWidthDp.dp
        val unitPx = with(density) { screenW.toPx() }
        val wideW = screenW * 0.94f
        // пропорции сняты с референса (доли ширины экрана)
        val (tw, th, tr) = when (mode) {
            Island.Hidden -> Triple(screenW * 0.30f, screenW * 0.087f, screenW * 0.0435f)
            Island.Listen -> Triple(screenW * 0.40f, screenW * 0.30f, screenW * 0.14f)
            Island.ThinkSmall -> Triple(screenW * 0.54f, screenW * 0.14f, screenW * 0.07f)
            Island.ThinkWide -> Triple(wideW, screenW * 0.16f, screenW * 0.08f)
            Island.Answer -> Triple(wideW, screenW * 0.253f, screenW * 0.126f)
        }
        // разная упругость по ширине и высоте даёт «желейное» раскрытие
        val w by animateDpAsState(tw, spring(dampingRatio = 0.62f, stiffness = 300f), label = "w")
        val h by animateDpAsState(th, spring(dampingRatio = 0.55f, stiffness = 230f), label = "h")
        val r by animateDpAsState(tr, spring(dampingRatio = 0.8f, stiffness = 300f), label = "r")
        val top by animateDpAsState(
            when (mode) {
                Island.Hidden -> topPad
                Island.Listen -> screenW * 0.006f
                else -> screenW * 0.028f
            },
            spring(dampingRatio = 0.8f, stiffness = 300f), label = "top"
        )
        val wave by animateFloatAsState(
            if (mode == Island.Listen || mode == Island.Answer) 1f else if (mode == Island.Hidden) 0f else 0.45f,
            tween(420, delayMillis = if (mode == Island.Listen) 160 else 0), label = "wave"
        )
        val islandAlpha by animateFloatAsState(
            if (phase == Phase.Typing || closing) 0f else 1f,
            tween(if (closing) 200 else 150, delayMillis = if (closing) 120 else 0), label = "ia"
        )

        val glass by animateFloatAsState(if (mode == Island.Listen) 1f else 0f, tween(260), label = "glass")
        var islandPos by remember { mutableStateOf(Offset.Zero) }
        Box(
            Modifier.fillMaxSize()
                .graphicsLayer { alpha = if (ghost) 0f else 1f }
                .pointerInput(Unit) { detectTapGestures { close() } }
        ) {
            val group = when (mode) {
                Island.Listen -> 0
                Island.ThinkSmall, Island.ThinkWide -> 1
                Island.Answer -> 2
                Island.Hidden -> 3
            }
            // мягкий отсвет под каплей
            if (mode == Island.Listen) Canvas(
                Modifier.align(Alignment.TopCenter).padding(top = (top + h - 24.dp).coerceAtLeast(0.dp)).width(w).height(60.dp)
            ) {
                drawOval(Brush.radialGradient(listOf(Color.White.copy(alpha = (0.10f + 0.18f * lvl) * wave), Color.Transparent), center, size.width / 2))
            }

            Box(
                Modifier.align(Alignment.TopCenter).padding(top = top.coerceAtLeast(0.dp))
                    .graphicsLayer { alpha = islandAlpha }
                    .then(if (mode == Island.Answer) Modifier.animateContentSize(spring(0.85f, 500f)) else Modifier)
                    .width(w + if (mode == Island.Listen) screenW * (0.02f * lvl) else 0.dp)
                    .then(if (mode == Island.Answer) Modifier.heightIn(min = h.coerceAtLeast(0.dp)) else Modifier.height(h.coerceAtLeast(0.dp)))
                    .clip(if (mode == Island.Listen) DropShape else RoundedCornerShape(r.coerceAtLeast(0.dp)))
                    .drawBehind {
                        when {
                            mode == Island.Hidden || mode == Island.ThinkSmall || mode == Island.ThinkWide -> drawRect(Color.Black)
                            !hasSiriShader && mode == Island.Listen && lensShot == null -> drawRect(smoke(1f))
                            !hasSiriShader && mode != Island.Listen -> drawRect(Color.Black)
                        }
                    }
                    .onGloballyPositioned { islandPos = it.positionInWindow() }
                    .pointerInput(Unit) { detectVerticalDragGestures { _, drag -> if (drag < -12f && phase == Phase.Answer) close() } }
                    .then(
                        if (phase == Phase.Answer)
                            Modifier.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                        else Modifier
                    )
            ) {
                if (hasSiriShader && mode == Island.Answer) {
                    SiriGlass(Modifier.matchParentSize(), true, unitPx, { clock.floatValue }, { 0f }, { wave })
                }
                Crossfade(targetState = group, animationSpec = tween(220), label = "island") { g ->
                    when (g) {
                        0 -> Box(Modifier.fillMaxWidth().height(h.coerceAtLeast(0.dp))) {
                            GlassLens(lensShot, { islandPos }, { glass })
                            if (hasSiriShader) SiriGlass(Modifier.fillMaxSize(), false, unitPx, { clock.floatValue }, { lvl }, { wave })
                            else BlobContent(clock, { lvl })
                        }
                        1 -> Box(Modifier.fillMaxWidth().height(h.coerceAtLeast(0.dp))) { ThinkContent(clock, if (mode == Island.ThinkWide) statusText else "") }
                        2 -> reply?.let { AnswerContent(it, screenW) }
                        else -> Unit
                    }
                }
            }

            // Живая расшифровка речи — под островом.
            AnimatedVisibility(
                visible = heard.isNotBlank() && (phase == Phase.Listening || phase == Phase.Thinking),
                modifier = Modifier.align(Alignment.TopCenter).padding(top = (top + h + 10.dp).coerceAtLeast(0.dp)),
                enter = fadeIn(tween(220)) + scaleIn(initialScale = 0.9f, animationSpec = tween(220)) + slideInVertically { -it / 2 },
                exit = fadeOut(tween(200)) + scaleOut(targetScale = 0.95f)
            ) { HeardPill(heard) }

            if (phase == Phase.Typing && !closing) {
                key(launchId) {
                    TypeToSiriTop(pulled, onMic = { toVoice() }, onClose = { close() }) { submit(it) }
                }
            }

            if (phase != Phase.Typing) {
                Box(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().height(44.dp)
                        .pointerInput(Unit) { detectTapGestures(onDoubleTap = { toTyping() }, onTap = { }) },
                    contentAlignment = Alignment.Center
                ) {
                    Box(Modifier.width(134.dp).height(5.dp).clip(RoundedCornerShape(50)).background(Color.White))
                }
            }
        }
    }
}

private enum class Island { Hidden, Listen, ThinkSmall, ThinkWide, Answer }

private val IdleW = 126.dp
private val IdleH = 37.dp
private const val TWO_PI = 6.2831855f

private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t

private val RibbonColors = listOf(
    0xFF2F6BFF, 0xFF33C6FF, 0xFFA8EA6A, 0xFFFFC93C, 0xFFFF6A2B, 0xFFFF2D55, 0xFFB44CFF
).map { Color(it) }

/** Форма капли: суперэллипс, чуть более пухлый, чем овал. */
private val DropShape = object : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val path = Path()
        val a = size.width / 2
        val b = size.height / 2
        val k = 2f / 2.4f
        for (i in 0..120) {
            val t = TWO_PI * i / 120
            val c = kotlin.math.cos(t)
            val sn = kotlin.math.sin(t)
            val x = a + a * Math.signum(c) * Math.pow(kotlin.math.abs(c).toDouble(), k.toDouble()).toFloat()
            val y = b + b * Math.signum(sn) * Math.pow(kotlin.math.abs(sn).toDouble(), k.toDouble()).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        return Outline.Generic(path)
    }
}

/** Дымчатое стекло: чёрное у камеры, прозрачнее книзу. */
private fun smoke(g: Float) = Brush.verticalGradient(
    0f to Color.Black,
    0.32f to Color.Black.copy(alpha = 1f - 0.04f * g),
    0.52f to Color.Black.copy(alpha = 1f - 0.45f * g),
    0.75f to Color.Black.copy(alpha = 1f - 0.70f * g),
    1f to Color.Black.copy(alpha = 1f - 0.80f * g)
)

/**
 * Преломление: непрозрачная чёткая копия фона, увеличенная в центре, с перевёрнутым отражением у дна.
 * Непрозрачная, чтобы настоящий текст под окном не двоился с преломлённым.
 */
@Composable
private fun GlassLens(shot: android.graphics.Bitmap?, pos: () -> Offset, alpha: () -> Float) {
    val paint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG) }
    Canvas(Modifier.fillMaxSize()) {
        val bmp = shot ?: return@Canvas
        val o = pos()
        val g = alpha().coerceIn(0f, 1f)
        val n = 48
        val verts = FloatArray((n + 1) * (n + 1) * 2)
        val texs = FloatArray(verts.size)
        val colors = IntArray(verts.size)
        paint.shader = android.graphics.BitmapShader(bmp, android.graphics.Shader.TileMode.MIRROR, android.graphics.Shader.TileMode.MIRROR)
        var k = 0
        for (j in 0..n) for (i in 0..n) {
            val x = size.width * i / n
            val y = size.height * j / n
            val nx = 2f * i / n - 1f
            val ny = 2f * j / n - 1f
            val d2 = (nx * nx + ny * ny).coerceAtMost(1.3f)
            val bend = 0.84f + 0.42f * d2 * d2
            // ниже 0.6 картинка идёт обратно вверх: зеркальное сплюснутое отражение
            val fold = if (ny > 0.6f) 0.6f - (ny - 0.6f) * 1.7f else ny
            verts[k] = x
            verts[k + 1] = y
            texs[k] = o.x + size.width / 2 + nx * size.width / 2 * bend
            texs[k + 1] = o.y + size.height / 2 + fold * size.height / 2 * bend
            colors[k / 2] = android.graphics.Color.argb((g * 255).toInt(), 255, 255, 255)
            k += 2
        }
        val idx = ShortArray(n * n * 6)
        var t = 0
        for (j in 0 until n) for (i in 0 until n) {
            val p = (j * (n + 1) + i).toShort()
            val q = (p + 1).toShort()
            val u = (p + n + 1).toShort()
            val v = (u + 1).toShort()
            for (c in shortArrayOf(p, q, u, q, v, u)) idx[t++] = c
        }
        drawIntoCanvas {
            it.nativeCanvas.drawVertices(
                android.graphics.Canvas.VertexMode.TRIANGLES, verts.size, verts, 0, texs, 0,
                colors, 0, idx, 0, idx.size, paint
            )
        }
        if (!hasSiriShader) drawRect(smoke(g), alpha = g)
    }
}

/** Радужная волна без размытия: чёткие слои света с белым ядром. */
@Composable
private fun BlobContent(clock: MutableFloatState, level: () -> Float) {
    Canvas(Modifier.fillMaxSize()) {
        val t = clock.floatValue
        val amp = 0.55f + 0.45f * level()
        val cy = size.height * 0.52f

        fun petal(color: Color, center: Float, width: Float, up: Float, down: Float, a: Float) {
            val cx = size.width * center
            // три слоя: мягкий ореол и чёткая середина
            for ((scale, la) in listOf(1.35f to 0.16f, 1.15f to 0.34f, 1f to 1f)) {
                val half = size.width * width / 2
                val hu = up * scale
                val hd = down * scale
                val path = Path().apply {
                    moveTo(cx - half, cy)
                    cubicTo(cx - half * 0.45f, cy, cx - half * 0.35f, cy - hu, cx, cy - hu)
                    cubicTo(cx + half * 0.35f, cy - hu, cx + half * 0.45f, cy, cx + half, cy)
                    cubicTo(cx + half * 0.45f, cy, cx + half * 0.35f, cy + hd, cx, cy + hd)
                    cubicTo(cx - half * 0.35f, cy + hd, cx - half * 0.45f, cy, cx - half, cy)
                    close()
                }
                val brush = Brush.horizontalGradient(
                    0f to color.copy(alpha = 0f), 0.3f to color, 0.7f to color, 1f to color.copy(alpha = 0f),
                    startX = cx - half, endX = cx + half
                )
                drawPath(path, brush = brush, alpha = a * la)
            }
        }
        fun move(speed: Float, phase: Float) = kotlin.math.sin(t * speed + phase)
        val u = size.height * 0.11f * amp

        petal(Color(0xFF3D7BFF), 0.52f + 0.03f * move(1.3f, 0f), 0.96f, u * 0.40f, u * 0.35f, 0.85f)
        petal(Color(0xFF4DFFA6), 0.40f + 0.06f * move(2.1f, 1f), 0.60f, u * (1.05f + 0.2f * move(3.1f, 0f)), u * 0.10f, 0.95f)
        petal(Color(0xFFA66BFF), 0.67f + 0.05f * move(1.7f, 2f), 0.52f, u * (0.80f + 0.2f * move(2.6f, 2f)), u * 0.30f, 0.95f)
        petal(Color(0xFFFF2E4D), 0.36f + 0.05f * move(2.4f, 4f), 0.52f, u * 0.05f, u * (0.85f + 0.15f * move(2.9f, 1f)), 0.95f)
        petal(Color(0xFF45D6FF), 0.60f + 0.06f * move(1.9f, 3f), 0.46f, u * 0.20f, u * 0.65f, 0.90f)
        petal(Color(0xFFE9FFB0), 0.47f + 0.05f * move(2.0f, 2f), 0.44f, u * 0.62f, u * 0.08f, 0.85f)
        petal(Color.White, 0.53f + 0.04f * move(2.2f, 5f), 0.64f, u * 0.36f, u * 0.22f, 1f)
    }
}

/** Режим «думаю»: кольцо из пульсирующих точек слева и (на втором этапе) подпись. */
@Composable
private fun ThinkContent(clock: MutableFloatState, label: String) {
    Box(Modifier.fillMaxSize()) {
        DotRing(clock, Modifier.align(Alignment.CenterStart).padding(start = 20.dp).size(36.dp))
        Crossfade(
            targetState = label, animationSpec = tween(350), label = "status",
            modifier = Modifier.align(Alignment.CenterStart).padding(start = 72.dp)
        ) { l ->
            if (l.isNotEmpty()) Text(l, color = Color.White.copy(alpha = 0.92f), fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

/** Семь светящихся точек по кругу: вращаются, «дышат» волной и периодически сжимаются в диагональ (как на видео). */
@Composable
private fun DotRing(clock: MutableFloatState, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val t = clock.floatValue
        val n = 7
        val cx = size.width / 2
        val cy = size.height / 2
        val ringR = size.minDimension * 0.36f
        val cyc = (t % 4.6f) / 4.6f
        val morph = if (cyc < 0.35f) kotlin.math.sin(3.1415927f * cyc / 0.35f) else 0f
        val squeeze = 1f - 0.65f * morph
        val m = morph * 0.9f
        val rot = t * 0.9f
        for (i in 0 until n) {
            val ang = rot + i * TWO_PI / n
            val wob = 0.82f + 0.18f * kotlin.math.sin(t * 2.1f + i * 0.9f)
            val x = kotlin.math.cos(ang) * ringR * wob
            val y = kotlin.math.sin(ang) * ringR * wob * squeeze
            val xr = x * kotlin.math.cos(m) - y * kotlin.math.sin(m)
            val yr = x * kotlin.math.sin(m) + y * kotlin.math.cos(m)
            val pulse = 0.5f + 0.5f * kotlin.math.sin(t * 3.2f - i * 0.9f)
            val dr = size.minDimension * (0.055f + 0.035f * pulse)
            val p = Offset(cx + xr, cy + yr)
            drawCircle(Color.White, dr * 2.4f, p, alpha = 0.16f + 0.10f * pulse)
            drawCircle(Color.White, dr, p, alpha = 0.65f + 0.35f * pulse)
        }
    }
}

/** Ответ прямо в острове: текст плавно проявляется слева, длинные ответы раскрывают остров вниз. */
@Composable
private fun AnswerContent(r: Reply, screenW: Dp) {
    var shown by remember(r) { mutableStateOf(false) }
    LaunchedEffect(r) { delay(160); shown = true }
    val a by animateFloatAsState(if (shown) 1f else 0f, tween(380), label = "ans")
    val long = r.text.length > 160
    Box(
        Modifier.fillMaxWidth().heightIn(min = screenW * 0.253f),
        contentAlignment = if (r.big) Alignment.Center else Alignment.CenterStart
    ) {
        Column(
            Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())
                .padding(start = screenW * 0.092f, end = screenW * 0.092f, top = screenW * 0.095f, bottom = screenW * 0.095f)
                .graphicsLayer { alpha = a }
                .blur(((1f - a) * 8f).dp, BlurredEdgeTreatment.Unbounded)     // текст «проявляется из тумана»
        ) {
            Text(
                r.text, color = Color.White,
                fontSize = if (r.big) 56.sp else if (long) 17.sp else 20.sp,
                fontWeight = FontWeight.Medium,
                textAlign = if (r.big) androidx.compose.ui.text.style.TextAlign.Center else androidx.compose.ui.text.style.TextAlign.Start,
                modifier = if (r.big) Modifier.fillMaxWidth() else Modifier
            )
        }
    }
}

/** Живая расшифровка речи под островом. */
@Composable
private fun HeardPill(text: String) {
    val shape = RoundedCornerShape(50)
    val shown = if (text.length > 32) "…" + text.takeLast(32).trimStart() else text
    Box(
        Modifier.padding(horizontal = 24.dp)
            .shadow(18.dp, shape, ambientColor = Color(0x55000000), spotColor = Color(0x88000000))
            .clip(shape)
            .background(Color(0xB32C2C34))
            .border(1.dp, Brush.linearGradient(listOf(Color(0x66FFFFFF), Color(0x1AFFFFFF), Color(0x66FFFFFF))), shape)
            .padding(horizontal = 20.dp, vertical = 9.dp)
            .animateContentSize(tween(120)),
        contentAlignment = Alignment.Center
    ) {
        Text(shown, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}
