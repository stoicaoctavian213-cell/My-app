package com.apple.siri.clean

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

class CleanUpActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // тёмный экран: значки строки состояния всегда светлые
        enableEdgeToEdge(
            statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Sk.Cyan)) {
                Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
                    Box(Modifier.fillMaxSize()) { Aurora(); CleanUpScreen { finish() } }
                }
            }
        }
    }
}

private fun decode(ctx: Context, uri: Uri): Bitmap? = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2
    val o = BitmapFactory.Options().apply { inSampleSize = sample }
    ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
} catch (e: Exception) { null }

private fun save(ctx: Context, b: Bitmap) {
    try {
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "CleanUp_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/CleanUp")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)!!
        ctx.contentResolver.openOutputStream(uri)!!.use { b.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        Toast.makeText(ctx, "Saved to Photos", Toast.LENGTH_SHORT).show()
    } catch (e: Exception) {
        Toast.makeText(ctx, "Couldn't save", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun CleanUpScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var bmp by remember { mutableStateOf<Bitmap?>(null) }
    var undo by remember { mutableStateOf<List<Bitmap>>(emptyList()) }
    val strokes = remember { mutableStateListOf<List<Offset>>() }
    var current by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val d = decode(ctx, uri)
            if (d == null) Toast.makeText(ctx, loc("Не удалось открыть фото", "Couldn't open the photo"), Toast.LENGTH_SHORT).show()
            else { bmp = d; undo = emptyList(); strokes.clear(); current = emptyList() }
        }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 16.dp)) {
        TopBar("Clean Up", onBack)
        Glass(Modifier.weight(1f).fillMaxWidth(), radius = 26.dp) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val b = bmp
                if (b == null) {
                    Column(Modifier.align(Alignment.Center).padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("🪄", fontSize = 52.sp)
                        Text(
                            loc("Выбери фото и закрась то, что нужно убрать", "Pick a photo and paint over what to remove"),
                            color = Sk.Sub, fontSize = 15.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 12.dp, bottom = 20.dp)
                        )
                        PrimaryButton(loc("Выбрать фото", "Choose photo")) { picker.launch("image/*") }
                    }
                } else {
                    val img = remember(b) { b.asImageBitmap() }
                    fun fit(sz: Size): Triple<Float, Float, Float> {
                        val s = min(sz.width / b.width, sz.height / b.height)
                        return Triple(s, (sz.width - b.width * s) / 2, (sz.height - b.height * s) / 2)
                    }
                    Canvas(
                        Modifier.fillMaxSize().pointerInput(b) {
                            fun map(o: Offset): Offset {
                                val (s, ox, oy) = fit(Size(size.width.toFloat(), size.height.toFloat()))
                                return Offset((o.x - ox) / s, (o.y - oy) / s)
                            }
                            detectDragGestures(
                                onDragStart = { current = listOf(map(it)) },
                                onDrag = { ch, _ -> current = current + map(ch.position) },
                                onDragEnd = { if (current.isNotEmpty()) strokes.add(current); current = emptyList() },
                                onDragCancel = { current = emptyList() }
                            )
                        }
                    ) {
                        val (s, ox, oy) = fit(size)
                        drawImage(img, dstOffset = IntOffset(ox.toInt(), oy.toInt()), dstSize = IntSize((b.width * s).toInt(), (b.height * s).toInt()))
                        val bw = max(b.width, b.height) * 0.035f * s
                        for (st in strokes + listOf(current)) {
                            if (st.size < 2) continue
                            val p = Path()
                            st.forEachIndexed { i, o ->
                                val x = o.x * s + ox; val y = o.y * s + oy
                                if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
                            }
                            drawPath(p, Color(0x99FF2A85), style = Stroke(bw, cap = StrokeCap.Round, join = StrokeJoin.Round))
                        }
                    }
                    if (busy) Box(Modifier.fillMaxSize().background(Color(0x88000000)), contentAlignment = Alignment.Center) {
                        Text(loc("Siri убирает…", "Siri is cleaning up…"), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            GlassButton(loc("Фото", "Photo"), Modifier.weight(1f), enabled = !busy) { picker.launch("image/*") }
            GlassButton(loc("Отмена", "Undo"), Modifier.weight(1f), enabled = !busy && (undo.isNotEmpty() || strokes.isNotEmpty())) {
                if (strokes.isNotEmpty()) strokes.removeAt(strokes.lastIndex)
                else if (undo.isNotEmpty()) { bmp = undo.last(); undo = undo.dropLast(1) }
            }
            GlassButton(loc("Сохранить", "Save"), Modifier.weight(1f), enabled = bmp != null && !busy) { bmp?.let { save(ctx, it) } }
        }
        Spacer(Modifier.height(10.dp))
        PrimaryButton(loc("Убрать", "Clean Up"), Modifier.fillMaxWidth(), enabled = bmp != null && strokes.isNotEmpty() && !busy) {
            val b = bmp
            if (b != null) {
                val list = strokes.toList()
                scope.launch {
                    busy = true
                    val out = try {
                        withContext(Dispatchers.Default) { Inpaint.run(b, list, max(b.width, b.height) * 0.035f) }
                    } catch (e: Throwable) { null }
                    if (out != null) { undo = undo + b; bmp = out; strokes.clear() }
                    else Toast.makeText(ctx, loc("Не получилось обработать фото", "Couldn't process the photo"), Toast.LENGTH_SHORT).show()
                    busy = false
                }
            }
        }
        Spacer(Modifier.height(14.dp))
    }
}
