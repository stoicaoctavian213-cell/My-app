package com.apple.siri.clean

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.content.Intent
import android.graphics.Matrix
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Встроенная камера Siri («Сири, посмотри на камеру»): свой предпросмотр на CameraX, а не камера телефона.
 * Сфотографировал -> спросил голосом или текстом -> ответ ИИ (нужен ключ Gemini/OpenAI/Groq/OpenRouter).
 */
class VisionActivity : ComponentActivity() {
    private var recognizer: SpeechRecognizer? = null
    private var camGranted by mutableStateOf(false)
    private var photo by mutableStateOf<Bitmap?>(null)
    private var question by mutableStateOf("")
    private var answer by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var listening by mutableStateOf(false)
    private var front by mutableStateOf(false)
    private var imageCapture: ImageCapture? = null
    private var boundFront: Boolean? = null
    private var provider: ProcessCameraProvider? = null
    private var autoAsk: String = ""   // например «Переведи…»: после снимка спрашиваем сразу, без голоса

    private val camPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { camGranted = it }
    private val micPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) listen() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Foreground.set(this)
        Hotword.pause(applicationContext)          // микрофон нужен нам
        autoAsk = intent?.getStringExtra("ask").orEmpty()
        // чёрный экран камеры: значки строки состояния всегда светлые
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        camGranted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!camGranted) camPerm.launch(Manifest.permission.CAMERA)
        setContent { Screen() }
    }

    private fun ru() = Locale.getDefault().language == "ru"

    private fun bind(pv: PreviewView) {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            try {
                val p = f.get()
                provider = p
                val prev = Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
                val ic = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
                imageCapture = ic
                p.unbindAll()
                p.bindToLifecycle(this, if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA, prev, ic)
            } catch (e: Exception) {
                answer = (if (ru()) "Не удалось открыть камеру: " else "Couldn't open the camera: ") + (e.message ?: "")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun shoot() {
        val ic = imageCapture ?: return
        ic.takePicture(ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val raw = image.toBitmap()
                    val m = Matrix().apply { postRotate(image.imageInfo.rotationDegrees.toFloat()); if (front) postScale(-1f, 1f) }
                    var bmp = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                    val s = 1280f / maxOf(bmp.width, bmp.height)
                    if (s < 1f) bmp = Bitmap.createScaledBitmap(bmp, (bmp.width * s).toInt(), (bmp.height * s).toInt(), true)
                    photo = bmp
                    answer = ""
                    question = ""
                    Speaker.stop()
                    if (autoAsk.isNotBlank()) { question = autoAsk; ask(autoAsk) }
                    else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) listen()
                } catch (e: Exception) {
                    answer = (if (ru()) "Не удалось сделать снимок." else "Couldn't take the photo.")
                } finally { image.close() }
            }
            override fun onError(exception: ImageCaptureException) {
                answer = (if (ru()) "Не удалось сделать снимок." else "Couldn't take the photo.")
            }
        })
    }

    private fun retake() {
        Speaker.stop()
        stopListening()
        photo = null; answer = ""; question = ""; boundFront = null
    }

    private fun stopListening() {
        listening = false
        try { recognizer?.cancel() } catch (_: Exception) {}
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
    }

    private fun listen() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPerm.launch(Manifest.permission.RECORD_AUDIO); return
        }
        Speaker.stop()
        stopListening()
        val r = Hotword.newRecognizer(this)
        recognizer = r
        listening = true
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onError(error: Int) { listening = false }
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { if (it.isNotBlank()) question = it }
            }
            override fun onResults(results: Bundle?) {
                listening = false
                val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!t.isNullOrBlank()) { question = t; ask(t) }
            }
        })
        try {
            r.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            )
        } catch (e: Exception) { listening = false }
    }

    private fun b64(b: Bitmap): String {
        val o = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 75, o)
        return Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP)
    }

    private fun ask(q0: String) {
        val bmp = photo ?: return
        val q = q0.trim().ifEmpty { if (ru()) "Что на этом фото?" else "What is in this photo?" }
        if (busy) return
        stopListening()
        busy = true
        answer = ""
        lifecycleScope.launch {
            val r = try {
                AiClient.ask(
                    applicationContext, q,
                    "You are Siri on Apple Intelligence. Look at the photo and answer the user's question about it. Be accurate and concise, in the user's language. Plain text only, no markdown. If asked to translate, translate ALL the foreign text visible in the photo (signs, menus, labels) into the requested language (the user's language if not specified); for Chinese add pinyin in brackets for short phrases; do not describe the photo unless asked. Otherwise answer in at most 3 short sentences.",
                    b64(bmp)
                ) ?: Assistant.NO_KEY
            } catch (e: Exception) { (if (ru()) "Что-то пошло не так. " else "Something went wrong. ") + (e.message ?: "") }
            busy = false
            answer = r
            Speaker.speak(applicationContext, r)
        }
    }

    override fun onDestroy() {
        stopListening()
        try { provider?.unbindAll() } catch (_: Exception) {}
        Speaker.stop()
        Foreground.clear(this)
        super.onDestroy()
        Hotword.resume()
    }

    @Composable
    private fun RoundBtn(label: String, size: Int = 48, onClick: () -> Unit) {
        Box(
            Modifier.size(size.dp).clip(CircleShape).background(Color(0x66000000))
                .border(0.8.dp, Color(0x40FFFFFF), CircleShape)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick),
            contentAlignment = Alignment.Center
        ) { Text(label, color = Color.White, fontSize = 22.sp) }
    }

    @Composable
    private fun Screen() {
        val ph = photo
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (ph == null) {
                if (camGranted) {
                    AndroidView(
                        factory = { c -> PreviewView(c).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE; scaleType = PreviewView.ScaleType.FILL_CENTER } },
                        update = { pv -> if (boundFront != front) { boundFront = front; bind(pv) } },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(if (ru()) "Нужен доступ к камере" else "Camera access is needed", color = Color.White, fontSize = 20.sp)
                        Spacer(Modifier.height(16.dp))
                        Text(
                            if (ru()) "Разрешить" else "Allow", color = Color(0xFF0A84FF), fontSize = 20.sp,
                            modifier = Modifier.clickable { camPerm.launch(Manifest.permission.CAMERA) }.padding(12.dp)
                        )
                    }
                }
                Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 32.dp).fillMaxWidth()) {
                    Box(
                        Modifier.align(Alignment.Center).size(78.dp).clip(CircleShape).border(4.dp, Color.White, CircleShape).padding(7.dp)
                            .clip(CircleShape).background(Color.White)
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { shoot() }
                    )
                    Box(Modifier.align(Alignment.CenterEnd).padding(end = 32.dp)) { RoundBtn("⟳") { front = !front } }
                }
                if (answer.isNotBlank()) Glass(Modifier.align(Alignment.Center).padding(24.dp)) {
                    Text(answer, color = Color.White, fontSize = 16.sp, modifier = Modifier.padding(18.dp))
                }
            } else {
                Image(ph.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().imePadding().navigationBarsPadding().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (busy || answer.isNotBlank()) {
                        Box(
                            Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(RoundedCornerShape(26.dp)).background(Color(0xE60A0A10))
                                .border(0.8.dp, Brush.verticalGradient(listOf(Color(0x66FFFFFF), Color(0x1AB44CFF))), RoundedCornerShape(26.dp)).padding(18.dp)
                        ) {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                Text(if (busy) loc("Siri думает…", "Siri is thinking…") else answer, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            (if (ru()) "Что это?" else "What is this?"),
                            (if (ru()) "Прочитай текст" else "Read the text"),
                            (if (ru()) "Переведи" else "Translate")
                        ).forEach { c ->
                            Text(
                                c, color = Color.White, fontSize = 15.sp,
                                modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0x99000000))
                                    .border(0.8.dp, Color(0x40FFFFFF), RoundedCornerShape(50))
                                    .clickable { question = c; ask(c) }.padding(horizontal = 14.dp, vertical = 8.dp)
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(50)).background(Color(0xE60A0A10))
                            .border(0.8.dp, Brush.verticalGradient(listOf(Color(0x66FFFFFF), Color(0x1AFFFFFF))), RoundedCornerShape(50)).padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier.size(40.dp).clip(CircleShape).background(if (listening) Color(0xFFFF3B30) else Color(0xFF007AFF))
                                .clickable { if (listening) stopListening() else listen() },
                            contentAlignment = Alignment.Center
                        ) { Text("🎤", fontSize = 18.sp) }
                        Spacer(Modifier.width(10.dp))
                        Box(Modifier.weight(1f)) {
                            if (question.isEmpty()) Text(if (listening) (if (ru()) "Слушаю…" else "Listening…") else (if (ru()) "Спроси про фото" else "Ask about the photo"), color = Color(0xFF8A8A96), fontSize = 17.sp)
                            BasicTextField(
                                value = question, onValueChange = { question = it }, singleLine = true,
                                textStyle = TextStyle(fontSize = 17.sp, color = Color.White),
                                cursorBrush = SolidColor(Color(0xFF6FB8FF)),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                keyboardActions = KeyboardActions(onSend = { ask(question) }),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Text(
                            if (ru()) "Отправить" else "Send", color = Color(0xFF6FB8FF), fontSize = 16.sp,
                            modifier = Modifier.clickable { ask(question) }.padding(horizontal = 10.dp, vertical = 8.dp)
                        )
                    }
                    Text(
                        if (ru()) "Переснять" else "Retake", color = Color.White, fontSize = 16.sp,
                        modifier = Modifier.align(Alignment.CenterHorizontally).clickable { retake() }.padding(8.dp)
                    )
                }
            }
            Box(Modifier.align(Alignment.TopStart).statusBarsPadding().padding(16.dp)) { RoundBtn("✕") { finish() } }
        }
    }
}
