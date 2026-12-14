package com.apple.siri.clean

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private class AppItem(val label: String, val pkg: String, val icon: ImageBitmap)

/**
 * Type to Siri в том же стекле, что и голосовой режим: чёрная капсула с радужным свечением по нижней кромке,
 * слева маленькая капля-волна Siri, под полем карточка с приложениями и «Ask Siri».
 * Поле вытекает из выреза камеры.
 */
@SuppressLint("NewApi")   // SiriGlass вызывается только при Android 13+ и рабочем шейдере
@Composable
fun TypeToSiriTop(pulled: Boolean, onMic: () -> Unit, onClose: () -> Unit, onSend: (String) -> Unit) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    var q by remember { mutableStateOf("") }
    val fr = remember { FocusRequester() }
    val kb = LocalSoftwareKeyboardController.current

    // Если поле уже «вытянули» жестом, оно сразу на месте; иначе вытекает из камеры здесь.
    val grow = remember { Animatable(if (pulled) 1f else 0f) }
    val unfold = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        withFrameNanos { }
        PullDown.dismissDrip()
        grow.animateTo(1f, spring(0.72f, 320f))
        try { fr.requestFocus() } catch (_: Exception) {}
        delay(60)
        kb?.show()
    }
    LaunchedEffect(Unit) {
        delay(if (pulled) 60 else 220)
        unfold.animateTo(1f, spring(0.75f, 300f))
    }

    // Часы для шейдера стекла и «пульс» маленькой капли при наборе текста
    val clock = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        while (true) withFrameNanos { clock.floatValue = (it % 3_600_000_000_000L) / 1_000_000_000f }
    }
    val pulse = remember { Animatable(0f) }
    LaunchedEffect(q) {
        if (q.isNotEmpty()) {
            pulse.snapTo(1f)
            pulse.animateTo(0f, tween(700))
        }
    }

    var apps by remember { mutableStateOf(emptyList<AppItem>()) }
    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            val pm = ctx.packageManager
            val favorites = listOf("com.whatsapp", "org.telegram.messenger", "com.google.android.youtube", "com.instagram.android")
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .distinctBy { it.activityInfo.packageName }
                .filter { it.activityInfo.packageName != ctx.packageName }
                .sortedBy { favorites.indexOf(it.activityInfo.packageName).let { i -> if (i < 0) 99 else i } }
                .mapNotNull {
                    try {
                        AppItem(it.loadLabel(pm).toString(), it.activityInfo.packageName, it.loadIcon(pm).toBitmap(144, 144).asImageBitmap())
                    } catch (e: Exception) { null }
                }
        }
    }
    val found = remember(q, apps) { apps.filter { q.isBlank() || it.label.contains(q.trim(), true) }.take(4) }

    val blinkT = rememberInfiniteTransition(label = "g")
    val blink by blinkT.animateFloat(0.35f, 1f, infiniteRepeatable(tween(650, easing = LinearEasing), RepeatMode.Reverse), label = "b")

    val barTop = with(density) { PullGeo.barTop(ctx).toDp() }
    val hole = remember { PullGeo.hole(ctx) }
    val glassOk = Build.VERSION.SDK_INT >= 33 && hasSiriShader

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val g = grow.value
        val startSize = with(density) { (hole.third * 2).toDp() }
        val startTop = with(density) { (hole.second - hole.third).toDp() }
        val fullW = maxWidth - (PullGeo.MARGIN * 2).dp
        val w = (startSize + (fullW - startSize) * g).coerceAtLeast(startSize)
        val h = (startSize + (PullGeo.BAR_H.dp - startSize) * g).coerceAtLeast(startSize)
        val y = startTop + (barTop - startTop) * g
        // Масштаб стекла: угол скругления шейдера равен ~30 dp, поэтому капсула и карточка ложатся точно по форме
        val glassUnit = with(density) { maxWidth.toPx() } * 0.62f
        val orbW = 50.dp
        val orbPx = with(density) { orbW.toPx() }

        Box(
            Modifier.align(Alignment.TopCenter).offset(y = y).width(w).height(h)
                .clip(RoundedCornerShape(50))
                .pointerInput(Unit) { detectTapGestures { try { fr.requestFocus() } catch (_: Exception) {}; kb?.show() } }
                .pointerInput(Unit) { detectVerticalDragGestures { _, dy -> if (dy < -14f) onClose() } }
        ) {
            if (glassOk) {
                SiriGlass(Modifier.matchParentSize(), true, glassUnit, { clock.floatValue }, { 0f }, { 0.9f * grow.value.coerceIn(0f, 1f) })
            } else {
                Box(
                    Modifier.matchParentSize().background(Color(0xF5000000))
                        .border(1.dp, Brush.verticalGradient(listOf(Color(0x33FFFFFF), Color(0xCCDCEBFF))), RoundedCornerShape(50))
                )
            }
            Row(
                Modifier.fillMaxSize().padding(start = 6.dp, end = 8.dp).graphicsLayer { alpha = grow.value.coerceIn(0f, 1f) },
                verticalAlignment = Alignment.CenterVertically
            ) {
                // маленькая капля Siri: оживает, когда печатаешь
                if (glassOk) {
                    SiriGlass(
                        Modifier.width(orbW).height(orbW * 0.75f), false, orbPx / 0.4f,
                        { clock.floatValue }, { 0.16f + 0.55f * pulse.value }, { 1f }
                    )
                } else {
                    Box(Modifier.width(orbW).height(orbW * 0.75f).clip(RoundedCornerShape(50)).background(Brush.verticalGradient(listOf(Color.Black, Color(0xFF2A3550), Color(0xFF9FB4D8)))))
                }
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (q.isEmpty()) {
                        Box(Modifier.width(3.dp).height(24.dp).drawBehind {
                            // свечение курсора мягкое, как в beta 2
                            drawRoundRect(Color(0xFF6FB8FF), Offset(-3.dp.toPx(), -2.dp.toPx()), Size(size.width + 6.dp.toPx(), size.height + 4.dp.toPx()), CornerRadius(6.dp.toPx()), alpha = 0.22f * blink)
                            drawRoundRect(Color.White, cornerRadius = CornerRadius(2.dp.toPx()), alpha = blink)
                        })
                        Text("Search or Ask", color = Color(0xFF9A9AA2), fontSize = 18.sp, maxLines = 1, modifier = Modifier.padding(start = 5.dp))
                    }
                    BasicTextField(
                        value = q, onValueChange = { q = it }, singleLine = true,
                        textStyle = TextStyle(fontSize = 18.sp, color = Color.White),
                        cursorBrush = if (q.isEmpty()) Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent)) else Brush.verticalGradient(listOf(Color(0xFF8FD0FF), Color.White, Color(0xFFC79BFF))),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { if (q.isNotBlank()) onSend(q) }),
                        modifier = Modifier.fillMaxWidth().focusRequester(fr)
                    )
                }
                Spacer(Modifier.width(6.dp))
                if (q.isBlank()) {
                    // микрофон — переход к голосовому режиму
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).background(Color(0x1FFFFFFF))
                            .border(0.8.dp, Color(0x2EFFFFFF), CircleShape)
                            .pointerInput(Unit) { detectTapGestures { onMic() } },
                        contentAlignment = Alignment.Center
                    ) {
                        Canvas(Modifier.size(40.dp)) {
                            val c = Color(0xFFE6E6EE)
                            val s = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round)
                            val cx = size.width / 2
                            val u = 1.dp.toPx()
                            drawRoundRect(c, Offset(cx - 3.5f * u, 10 * u), Size(7 * u, 12 * u), CornerRadius(3.5f * u))
                            drawArc(c, 0f, 180f, false, Offset(cx - 7 * u, 13 * u), Size(14 * u, 14 * u), style = s)
                            drawLine(c, Offset(cx, 27 * u), Offset(cx, 30 * u), 1.8f * u, StrokeCap.Round)
                        }
                    }
                } else {
                    // стрелка отправки
                    Box(
                        Modifier.size(40.dp).clip(CircleShape)
                            .background(Brush.linearGradient(listOf(Color(0xFF3D8BFF), Color(0xFFB44CFF))))
                            .pointerInput(q) { detectTapGestures { onSend(q) } },
                        contentAlignment = Alignment.Center
                    ) { Text("↑", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold) }
                }
            }
        }

        val k = unfold.value
        Box(
            Modifier.align(Alignment.TopCenter)
                .offset(y = barTop + PullGeo.BAR_H.dp + 10.dp)
                .padding(horizontal = PullGeo.MARGIN.dp).fillMaxWidth()
                .graphicsLayer {
                    alpha = k.coerceIn(0f, 1f)
                    scaleX = 0.55f + 0.45f * k
                    scaleY = 0.2f + 0.8f * k
                    transformOrigin = TransformOrigin(0.5f, 0f)
                }
                .clip(RoundedCornerShape(30.dp))
                .pointerInput(Unit) { detectTapGestures { } }
        ) {
            if (glassOk) {
                SiriGlass(Modifier.matchParentSize(), true, glassUnit, { clock.floatValue }, { 0f }, { unfold.value.coerceIn(0f, 1f) })
            } else {
                Box(
                    Modifier.matchParentSize().background(Color(0xEB101014))
                        .border(1.dp, Brush.verticalGradient(listOf(Color(0x33FFFFFF), Color(0x99DCEBFF))), RoundedCornerShape(30.dp))
                )
            }
            Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 8.dp)) {
                if (found.isNotEmpty()) Row(Modifier.fillMaxWidth()) {
                    found.forEach { app ->
                        Column(
                            Modifier.weight(1f).clickable {
                                ctx.packageManager.getLaunchIntentForPackage(app.pkg)?.let { ctx.startActivity(it); onClose() }
                            },
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Image(app.icon, app.label, Modifier.size(58.dp).clip(RoundedCornerShape(15.dp)))
                            Text(app.label, color = Color.White, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center, modifier = Modifier.padding(top = 5.dp, start = 4.dp, end = 4.dp))
                        }
                    }
                    repeat(4 - found.size) { Spacer(Modifier.weight(1f)) }
                }
                Box(Modifier.padding(vertical = 10.dp).fillMaxWidth().height(1.dp).background(Color(0x22FFFFFF)))
                Text(
                    if (q.isBlank()) "Ask Siri" else "Ask Siri: $q",
                    color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().clickable { if (q.isBlank()) onMic() else onSend(q) }.padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 12.dp)
                )
            }
        }
    }
}
