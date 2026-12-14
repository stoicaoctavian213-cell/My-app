package com.apple.siri.clean

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.Locale

/** Палитра приложения: чёрный фон, стекло и цвета радужной волны Siri. */
object Sk {
    val Blue = Color(0xFF3D8BFF)
    val Cyan = Color(0xFF33C6FF)
    val Purple = Color(0xFFB44CFF)
    val Pink = Color(0xFFFF2D55)
    val Orange = Color(0xFFFF8C00)
    val Green = Color(0xFF34C759)
    val Sub = Color(0xFF9A9AA6)
    val Hint = Color(0xFF6C6C78)
    val GlassTop = Color(0x24FFFFFF)
    val GlassBottom = Color(0x0FFFFFFF)
    val Hair = Color(0x1FFFFFFF)
}

/** Строка на языке телефона: русская для ru, иначе английская. */
fun loc(ru: String, en: String): String = if (Locale.getDefault().language == "ru") ru else en

/** Растёт при каждом возвращении на экран (из настроек, разрешений…), чтобы статусы обновлялись. */
@Composable
fun rememberResumeTick(): Int {
    val owner = LocalLifecycleOwner.current
    var tick by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    return tick
}

/** Siri выбрана цифровым помощником по умолчанию? */
fun isDefaultAssistant(ctx: Context): Boolean {
    fun byService(): Boolean = try {
        val cr = ctx.contentResolver
        listOf("voice_interaction_service", "assistant").any {
            Settings.Secure.getString(cr, it)?.contains(ctx.packageName) == true
        }
    } catch (e: Exception) { false }
    return try {
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = ctx.getSystemService(Context.ROLE_SERVICE) as android.app.role.RoleManager
            rm.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT) || byService()
        } else byService()
    } catch (e: Exception) { byService() }
}

/** Медленно плывущие цветные пятна на чёрном фоне. */
@Composable
fun Aurora(modifier: Modifier = Modifier.fillMaxSize()) {
    val t = rememberInfiniteTransition(label = "aurora")
    val a by t.animateFloat(
        0f, 6.2831855f,
        infiniteRepeatable(tween(32000, easing = LinearEasing), RepeatMode.Restart),
        label = "a"
    )
    Canvas(modifier) {
        val w = size.width
        val colors = listOf(Color(0xFF2B5CFF), Color(0xFF8A3DFF), Color(0xFFFF3D7F))
        colors.forEachIndexed { i, c ->
            val o = Offset(
                w * (0.5f + 0.45f * kotlin.math.sin(a + i * 2.1f)),
                size.height * (0.10f + 0.16f * kotlin.math.cos(a * 0.8f + i * 1.7f))
            )
            drawCircle(
                Brush.radialGradient(listOf(c.copy(alpha = 0.26f), Color.Transparent), o, w * 0.8f),
                w * 0.8f, o
            )
        }
    }
}

/** Стеклянная капля Siri (та же, что в голосовом режиме). Без шейдера (Android < 13) рисуется запасной вариант. */
@SuppressLint("NewApi")
@Composable
fun SiriOrb(width: Dp, modifier: Modifier = Modifier, level: () -> Float = { 0.25f }) {
    val clock = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        while (true) androidx.compose.runtime.withFrameNanos { clock.floatValue = (it % 3_600_000_000_000L) / 1_000_000_000f }
    }
    val px = with(LocalDensity.current) { width.toPx() }
    val box = modifier.width(width).height(width * 0.75f)
    if (Build.VERSION.SDK_INT >= 33 && hasSiriShader) {
        SiriGlass(box, false, px / 0.4f, { clock.floatValue }, level, { 1f })
    } else {
        Box(box.clip(RoundedCornerShape(50)).background(Brush.verticalGradient(listOf(Color.Black, Color(0xFF2A3550), Color(0xFF9FB4D8)))))
    }
}

/** Стеклянная карточка. */
@Composable
fun Glass(modifier: Modifier = Modifier, radius: Dp = 22.dp, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(radius)
    Column(
        modifier.clip(shape)
            .background(Brush.verticalGradient(listOf(Sk.GlassTop, Sk.GlassBottom)))
            .border(0.8.dp, Brush.verticalGradient(listOf(Color(0x4DFFFFFF), Color(0x0DFFFFFF))), shape),
        content = content
    )
}

@Composable
fun SectionTitle(text: String) {
    Text(
        text.uppercase(), color = Sk.Sub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp,
        modifier = Modifier.padding(start = 20.dp, bottom = 8.dp)
    )
}

@Composable
fun HairLine(startPad: Dp = 62.dp) {
    Box(Modifier.fillMaxWidth().padding(start = startPad).height(0.5.dp).background(Sk.Hair))
}

/** Цветная плитка с эмодзи, как значок в «Настройках» iOS. */
@Composable
fun IconTile(glyph: String, from: Color, to: Color) {
    Box(
        Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(Brush.linearGradient(listOf(from, to))),
        contentAlignment = Alignment.Center
    ) { Text(glyph, fontSize = 17.sp, color = Color.White) }
}

/** Строка настроек: плитка, заголовок, подпись и что-то справа (стрелка, переключатель, галочка). */
@Composable
fun SettingRow(
    glyph: String, from: Color, to: Color, title: String, sub: String? = null,
    trailing: @Composable (() -> Unit)? = null, onClick: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconTile(glyph, from, to)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub != null) Text(sub, color = Sk.Sub, fontSize = 13.sp, lineHeight = 17.sp, modifier = Modifier.padding(top = 1.dp))
        }
        Spacer(Modifier.width(10.dp))
        if (trailing != null) trailing() else Text("›", color = Sk.Hint, fontSize = 24.sp)
    }
}

@Composable
fun StatusBadge(on: Boolean, onText: String, offText: String) {
    val c = if (on) Sk.Green else Sk.Hint
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(c.copy(alpha = 0.16f)).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(c))
        Spacer(Modifier.width(6.dp))
        Text(if (on) onText else offText, color = if (on) Sk.Green else Sk.Sub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Кнопка с градиентом цветов Siri. */
@Composable
fun PrimaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Box(
        modifier.heightIn(min = 50.dp).alpha(if (enabled) 1f else 0.38f).clip(shape)
            .background(Brush.horizontalGradient(listOf(Sk.Blue, Sk.Purple, Color(0xFFFF4F9A))))
            .clickable(enabled = enabled, interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 13.dp),
        contentAlignment = Alignment.Center
    ) { Text(text, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
}

/** Спокойная стеклянная кнопка. */
@Composable
fun GlassButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Box(
        modifier.heightIn(min = 46.dp).alpha(if (enabled) 1f else 0.38f).clip(shape)
            .background(Color(0x1FFFFFFF))
            .border(0.8.dp, Color(0x2EFFFFFF), shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center
    ) { Text(text, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1) }
}

/** Текстовое действие синего цвета (как в iOS). */
@Composable
fun TextAction(text: String, enabled: Boolean = true, color: Color = Sk.Cyan, onClick: () -> Unit) {
    Text(
        text, color = if (enabled) color else Sk.Hint, fontSize = 15.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.clickable(enabled = enabled, interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 8.dp)
    )
}

@Composable
fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Box(
        Modifier.clip(shape)
            .background(if (selected) Brush.horizontalGradient(listOf(Color(0x663D8BFF), Color(0x66B44CFF))) else SolidColor(Color(0x14FFFFFF)))
            .border(0.8.dp, if (selected) Color(0x80FFFFFF) else Color(0x1FFFFFFF), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = if (selected) Color.White else Color(0xFFC4C4CE), fontSize = 14.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
    }
}

/** Верхняя панель с большим заголовком и кнопкой «назад». */
@Composable
fun TopBar(title: String, onBack: (() -> Unit)?, trailing: @Composable (BoxScope.() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(Color(0x1FFFFFFF)).border(0.8.dp, Color(0x2EFFFFFF), CircleShape).clickable(onClick = onBack),
                contentAlignment = Alignment.Center
            ) { Text("‹", color = Color.White, fontSize = 26.sp, modifier = Modifier.padding(bottom = 3.dp)) }
            Spacer(Modifier.width(14.dp))
        }
        Text(title, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), maxLines = 1)
        if (trailing != null) Box(content = trailing)
    }
}

/**
 * Поле ввода в стеклянной рамке. Тап в любом месте рамки ставит курсор и открывает клавиатуру.
 * secret = true: ключ/токен — клавиатура без подсказок и автоисправления (иначе ключ портится).
 * code = true: идентификатор (имя модели) — без заглавной буквы и автоисправления.
 */
@Composable
fun GlassField(
    value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier = Modifier, minHeight: Dp = 50.dp,
    password: Boolean = false, singleLine: Boolean = false, secret: Boolean = false, code: Boolean = false
) {
    val focus = remember { FocusRequester() }
    val keyboard = when {
        secret -> KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrect = false, keyboardType = KeyboardType.Password)
        code -> KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrect = false, keyboardType = KeyboardType.Ascii)
        else -> KeyboardOptions.Default
    }
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier.fillMaxWidth().heightIn(min = minHeight).clip(shape)
            .background(Color(0x66000000))
            .border(0.8.dp, Brush.verticalGradient(listOf(Color(0x40FFFFFF), Color(0x14FFFFFF))), shape)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { focus.requestFocus() }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart
    ) {
        if (value.isEmpty()) Text(hint, color = Sk.Hint, fontSize = 16.sp, maxLines = if (singleLine) 1 else 3)
        BasicTextField(
            value, onChange, Modifier.fillMaxWidth().focusRequester(focus),
            textStyle = TextStyle(fontSize = 16.sp, color = Color.White),
            cursorBrush = Brush.verticalGradient(listOf(Color(0xFF8FD0FF), Color.White, Color(0xFFC79BFF))),
            singleLine = singleLine,
            keyboardOptions = keyboard,
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None
        )
    }
}

/** Пустое место под системной панелью снизу, чтобы последняя карточка не упиралась в край. */
@Composable
fun BottomSpace() { Spacer(Modifier.fillMaxWidth().height(28.dp)) }
