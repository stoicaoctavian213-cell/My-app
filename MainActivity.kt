package com.apple.siri.clean

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Hotword.setBeepMuted(applicationContext, false)   // на случай, если звук остался приглушённым
        if (Hotword.enabled(this)) Hotword.start(applicationContext)
        // Тёмное приложение: значки в строке состояния всегда светлые (раньше в тёмной теме системы они сливались с фоном)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Sk.Cyan, background = Color.Black, surface = Color.Black)) {
                Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
                    Box(Modifier.fillMaxSize()) {
                        Aurora()
                        App()
                    }
                }
            }
        }
    }
}

private fun copyText(ctx: Context, text: String) {
    try {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Siri", text))
        Toast.makeText(ctx, loc("Скопировано", "Copied"), Toast.LENGTH_SHORT).show()
    } catch (_: Exception) {}
}

private fun pasteText(ctx: Context): String = try {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
} catch (_: Exception) { "" }

@Composable
fun App() {
    var screen by remember { mutableStateOf("home") }
    BackHandler(screen != "home") { screen = "home" }
    AnimatedContent(
        targetState = screen, label = "nav",
        transitionSpec = { fadeIn(tween(240, delayMillis = 60)) togetherWith fadeOut(tween(160)) }
    ) { s ->
        when (s) {
            "writing" -> WritingScreen { screen = "home" }
            "genmoji" -> GenmojiScreen { screen = "home" }
            else -> Home { screen = it }
        }
    }
}

@Composable
fun Home(go: (String) -> Unit) {
    val ctx = LocalContext.current
    val tick = rememberResumeTick()
    var hotword by remember { mutableStateOf(Prefs.hotword(ctx) && Hotword.hasMic(ctx)) }
    // Статусы перечитываются при каждом возвращении на экран (из настроек, разрешений…)
    val isDefault = remember(tick) { isDefaultAssistant(ctx) }
    val micOk = remember(tick) { Hotword.hasMic(ctx) }
    val notifOn = remember(tick) { NotifStore.enabled(ctx) }
    val a11yOn = remember(tick) { SiriAccessibilityService.enabled(ctx) }
    var hasKey by remember { mutableStateOf(Prefs.key(ctx).isNotBlank()) }
    LaunchedEffect(tick) {
        hotword = Prefs.hotword(ctx) && Hotword.hasMic(ctx)
        hasKey = Prefs.key(ctx).isNotBlank()
    }

    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (Prefs.hotword(ctx)) { hotword = Hotword.hasMic(ctx); if (hotword) Hotword.start(ctx) }
    }
    val setup = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        hotword = Prefs.hotword(ctx) && Hotword.hasMic(ctx)
    }
    fun permList(): Array<String> {
        val l = arrayListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA, Manifest.permission.CALL_PHONE, Manifest.permission.READ_CONTACTS, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.SEND_SMS, Manifest.permission.ANSWER_PHONE_CALLS)
        if (android.os.Build.VERSION.SDK_INT >= 33) l.add(Manifest.permission.POST_NOTIFICATIONS)
        return l.toTypedArray()
    }

    var provider by remember { mutableStateOf(Prefs.provider(ctx)) }
    var key by remember(provider) { mutableStateOf(Prefs.keyFor(ctx, provider)) }
    var model by remember(provider) { mutableStateOf(Prefs.modelFor(ctx, provider)) }
    var models by remember(provider) {
        // модель, сохранённая старой версией (OpenRouter/Groq), превращается в «свою», чтобы она была видна в списке
        if (model.isNotEmpty()) Prefs.addModel(ctx, provider, model)
        mutableStateOf(Prefs.modelsFor(ctx, provider))
    }
    var newModel by remember(provider) { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var speakOn by remember { mutableStateOf(Prefs.speak(ctx)) }
    var saved by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun overlay(cmd: String?, type: Boolean = false) {
        val i = Intent(ctx, SiriOverlayActivity::class.java)
        if (cmd != null) i.putExtra("cmd", cmd)
        if (type) i.putExtra("type", true)
        ctx.startActivity(i)
    }
    fun pick(id: String) {
        if (id == provider) return
        Prefs.setProvider(ctx, id)     // выбор провайдера применяется сразу, без отдельного «Save»
        provider = id
        saved = false; status = ""; show = false
        hasKey = Prefs.key(ctx).isNotBlank()
    }

    val stepsDone = listOf(isDefault, micOk, hasKey).count { it }
    val ready = stepsDone == 3

    LazyColumn(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        // ---------------------------------------------------------------- шапка
        item {
            Column(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                SiriOrb(150.dp)
                Spacer(Modifier.height(10.dp))
                Text(
                    "Siri",
                    style = TextStyle(
                        brush = Brush.horizontalGradient(listOf(Color.White, Color(0xFFBFD8FF), Color(0xFFE6C9FF))),
                        fontSize = 42.sp, fontWeight = FontWeight.Bold
                    )
                )
                Text(
                    loc("Apple Intelligence на твоём телефоне", "Apple Intelligence on your phone"),
                    color = Sk.Sub, fontSize = 15.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 2.dp)
                )
                Glass(Modifier.padding(top = 16.dp), radius = 50.dp) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(if (ready) Sk.Green else Sk.Orange))
                        Spacer(Modifier.size(8.dp))
                        Text(
                            if (ready) loc("Готова к работе", "Ready to go")
                            else loc("Осталось шагов: ${3 - stepsDone}", "Steps left: ${3 - stepsDone}"),
                            color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium
                        )
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PrimaryButton(loc("Говорить", "Talk"), Modifier.weight(1f)) { overlay(null) }
                    GlassButton(loc("Печатать", "Type"), Modifier.weight(1f)) { overlay(null, true) }
                }
            }
        }

        // ---------------------------------------------------------------- настройка
        item {
            Section(loc("Настройка", "Setup")) {
                SettingRow(
                    "🧠", Color(0xFF3D8BFF), Color(0xFF6A5CFF), loc("Помощник по умолчанию", "Default assistant"),
                    if (isDefault) loc("Siri выбрана помощником", "Siri is your assistant") else loc("Выбери Siri в настройках системы", "Choose Siri in system settings"),
                    trailing = { StatusBadge(isDefault, loc("Вкл", "On"), loc("Выкл", "Off")) }
                ) {
                    HyperOs.safe(ctx, Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) ||
                        HyperOs.safe(ctx, Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) || HyperOs.appDetails(ctx)
                }
                HairLine()
                SettingRow(
                    "🔐", Color(0xFF34C759), Color(0xFF0FA38A), loc("Разрешения", "Permissions"),
                    loc("Микрофон, звонки, SMS, контакты, геолокация", "Microphone, calls, SMS, contacts, location"),
                    trailing = { StatusBadge(micOk, loc("Вкл", "On"), loc("Выкл", "Off")) }
                ) { perms.launch(permList()) }
                HairLine()
                SettingRow(
                    "🎙", Color(0xFFFF8C00), Color(0xFFFF4F4F), "Привет, Сири",
                    if (hotword) loc("Включено: скажи «Привет, Сири» или «Hey Siri»", "On: say “Привет, Сири” or “Hey Siri” any time")
                    else loc("Выключено: нажми, чтобы включить голосовую активацию", "Off: tap to turn on voice activation"),
                    trailing = { SiriSwitch(hotword) }
                ) {
                    if (hotword) {
                        hotword = false
                        Prefs.setHotword(ctx, false)
                        Hotword.stop(ctx)
                    } else setup.launch(Intent(ctx, SiriSetupActivity::class.java))
                }
                HairLine()
                SettingRow(
                    "⚙️", Color(0xFF8E8E93), Color(0xFF5A5A60), loc("Дополнительно (HyperOS)", "Advanced (HyperOS)"),
                    loc("Фоновый доступ, автозапуск, батарея", "Background access, autostart, battery"),
                    trailing = { Text(if (advanced) "⌃" else "⌄", color = Sk.Hint, fontSize = 20.sp) }
                ) { advanced = !advanced }
                AnimatedVisibility(advanced, enter = expandVertically(tween(260)) + fadeIn(tween(260)), exit = shrinkVertically(tween(200)) + fadeOut(tween(160))) {
                    Column {
                        HairLine()
                        SettingRow("🪟", Color(0xFF5E5CE6), Color(0xFF3D3BC4), loc("Фоновый доступ", "Background access"), loc("Всплывающие окна в фоне, экран блокировки", "Pop-ups in background, lock screen")) { HyperOs.otherPermissions(ctx) }
                        HairLine()
                        SettingRow("🚀", Color(0xFF0A84FF), Color(0xFF0057C2), loc("Автозапуск", "Autostart"), loc("Запуск Siri после перезагрузки", "Allow Siri to start after reboot")) { HyperOs.autostart(ctx) }
                        HairLine()
                        SettingRow("🔋", Color(0xFF30D158), Color(0xFF1B9A3C), loc("Батарея: без ограничений", "Battery: no restrictions"), loc("Держит «Привет, Сири» живой", "Keeps “Привет, Сири” alive")) { HyperOs.battery(ctx) }
                        HairLine()
                        SettingRow("🫧", Color(0xFFBF5AF2), Color(0xFF8A2BE2), loc("Поверх других приложений", "Display over other apps"), loc("Чтобы «Привет, Сири» открывалась из фона", "Lets “Привет, Сири” open from background")) { HyperOs.overlayPermission(ctx) }
                    }
                }
            }
        }

        // ---------------------------------------------------------------- возможности
        item {
            Section(loc("Возможности", "Features")) {
                SettingRow(
                    "⌨️", Color(0xFF64D2FF), Color(0xFF0A84FF), "Type to Siri",
                    loc("Потяни вниз от камеры или дважды коснись нижней полоски", "Pull down from the camera or double-tap the bottom bar")
                ) { overlay(null, true) }
                HairLine()
                SettingRow(
                    "👁", Color(0xFFBF5AF2), Color(0xFF6E3DE0), "Screen vision",
                    if (a11yOn) loc("Включено: спроси «Что на экране?»", "On: say “Siri, what's on my screen?”")
                    else loc("Выключено: включи «Специальные возможности» для Siri", "Off: turn on Accessibility so Siri can see the screen"),
                    trailing = { StatusBadge(a11yOn, loc("Вкл", "On"), loc("Выкл", "Off")) }
                ) {
                    HyperOs.safe(ctx, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) || HyperOs.appDetails(ctx)
                }
                HairLine()
                SettingRow(
                    "🔔", Color(0xFFFF453A), Color(0xFFC72B21), loc("Доступ к уведомлениям", "Notification access"),
                    if (notifOn) loc("Включено: Siri читает и отвечает на сообщения", "On: Siri can read and answer your messages")
                    else loc("Выключено: включи, чтобы Siri читала сообщения", "Off: turn on so Siri can read your messages"),
                    trailing = { StatusBadge(notifOn, loc("Вкл", "On"), loc("Выкл", "Off")) }
                ) {
                    HyperOs.safe(ctx, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) || HyperOs.appDetails(ctx)
                }
                HairLine()
                SettingRow(
                    "🔊", Color(0xFF30B0C7), Color(0xFF1B7F95), loc("Голосовые ответы", "Voice replies"),
                    if (speakOn) loc("Siri озвучивает ответы", "Siri speaks her answers") else loc("Только текст", "Answers are text only"),
                    trailing = { SiriSwitch(speakOn) }
                ) {
                    speakOn = !speakOn; Prefs.setSpeak(ctx, speakOn)
                }
            }
        }

        // ---------------------------------------------------------------- Apple Intelligence
        item {
            Section("Apple Intelligence") {
                SettingRow("✍️", Color(0xFFFF9F0A), Color(0xFFFF6A00), "Writing Tools", loc("Переписать, исправить, сократить", "Rewrite, proofread, summarize")) { go("writing") }
                HairLine()
                SettingRow("😀", Color(0xFFFFD60A), Color(0xFFFFA800), "Genmoji", loc("Свой эмодзи по описанию", "Custom emoji from a description")) { go("genmoji") }
                HairLine()
                SettingRow("🪄", Color(0xFFFF375F), Color(0xFFC81E6A), "Clean Up", loc("Убрать лишнее с фото", "Remove objects from a photo")) { ctx.startActivity(Intent(ctx, CleanUpActivity::class.java)) }
                HairLine()
                SettingRow("🖥", Color(0xFF5E5CE6), Color(0xFF3634A3), "Screen Context", loc("Разобрать, что на экране", "Scan the screen")) { overlay("what's on my screen") }
            }
        }

        // ---------------------------------------------------------------- ИИ-модель
        item {
            Section(loc("ИИ-модель", "AI model")) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    // переключатель провайдера
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0x66000000)).padding(3.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        listOf("gemini" to "Gemini", "openai" to "OpenAI", "groq" to "Groq", "openrouter" to "OpenRouter").forEach { (id, name) ->
                            val sel = provider == id
                            Box(
                                Modifier.weight(1f).clip(RoundedCornerShape(11.dp))
                                    .background(if (sel) Brush.horizontalGradient(listOf(Color(0x773D8BFF), Color(0x77B44CFF))) else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent)))
                                    .clickable { pick(id) }.padding(vertical = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(name, color = if (sel) Color.White else Color(0xFFB0B0BA), fontSize = 12.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, softWrap = false)
                            }
                        }
                    }

                    GlassField(key, { key = Prefs.cleanKey(it); saved = false; status = "" }, loc("Ключ API", "API key"), password = !show, singleLine = true, secret = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextAction(if (show) loc("Скрыть", "Hide") else loc("Показать", "Show")) { show = !show }
                        TextAction(loc("Вставить", "Paste")) {
                            val t = pasteText(ctx)
                            if (t.isNotBlank()) { key = Prefs.cleanKey(t); saved = false; status = "" }
                        }
                        TextAction(loc("Проверить", "Test"), key.isNotBlank()) {
                            scope.launch { status = loc("Проверяю…", "Testing…"); status = AiClient.test(provider, key, model) }
                        }
                        TextAction(loc("Очистить", "Clear"), key.isNotEmpty(), color = Sk.Pink) { key = ""; saved = false; status = "" }
                    }
                    if (status.isNotBlank()) {
                        Text(status, fontSize = 13.sp, lineHeight = 18.sp, color = if (status.startsWith("Key works")) Sk.Green else Sk.Sub)
                    }

                    Text(loc("Модель", "Model"), color = Sk.Sub, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Chip("Auto", model.isEmpty()) { model = ""; saved = false; status = "" }
                        models.forEach { name ->
                            val custom = name in Prefs.customModels(ctx, provider)
                            Chip(name + if (custom) "  •" else "", model == name) { model = name; saved = false; status = "" }
                        }
                    }
                    Text(
                        loc("Auto: ${AiClient.defaults(provider).first()}. Точкой отмечены твои модели.", "Auto: ${AiClient.defaults(provider).first()}. Your own models are marked with a dot."),
                        color = Sk.Hint, fontSize = 12.sp
                    )
                    if (model.isNotEmpty() && model in Prefs.customModels(ctx, provider)) {
                        TextAction(loc("Удалить модель «$model»", "Remove model “$model”"), color = Sk.Pink) {
                            Prefs.removeModel(ctx, provider, model)
                            models = Prefs.modelsFor(ctx, provider)
                            model = ""
                            status = ""
                        }
                    }
                    GlassField(newModel, { newModel = it }, loc("Своя модель, например ${AiClient.defaults(provider).first()}", "Add model, e.g. ${AiClient.defaults(provider).first()}"), singleLine = true, code = true)
                    TextAction(loc("Добавить модель", "Add model"), newModel.isNotBlank()) {
                        Prefs.addModel(ctx, provider, newModel)?.let { added ->
                            models = Prefs.modelsFor(ctx, provider)
                            model = added
                            newModel = ""
                            saved = false; status = ""
                        }
                    }
                    PrimaryButton(if (saved) loc("Сохранено ✓", "Saved ✓") else loc("Сохранить", "Save"), Modifier.fillMaxWidth()) {
                        Prefs.save(ctx, provider, key)
                        Prefs.saveModel(ctx, provider, model)
                        hasKey = key.isNotBlank()
                        saved = true
                    }
                }
            }
        }

        item {
            Text(
                "Siri 2.3 · " + loc("ключ хранится только на телефоне", "your key never leaves this phone"),
                color = Sk.Hint, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/** Заголовок раздела и стеклянная группа под ним. Обёрнуто в Column, иначе элементы LazyColumn наложились бы друг на друга. */
@Composable
private fun Section(title: String, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        SectionTitle(title)
        Glass(Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
private fun SiriSwitch(on: Boolean) {
    Switch(
        checked = on, onCheckedChange = null,
        colors = SwitchDefaults.colors(
            checkedThumbColor = Color.White, checkedTrackColor = Sk.Green, checkedBorderColor = Color.Transparent,
            uncheckedThumbColor = Color.White, uncheckedTrackColor = Color(0x33FFFFFF), uncheckedBorderColor = Color.Transparent
        )
    )
}

@Composable
fun WritingScreen(back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var style by remember { mutableStateOf(Assistant.styles.first()) }
    var result by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val labels = mapOf(
        "Friendly" to loc("Дружелюбно", "Friendly"), "Professional" to loc("Профессионально", "Professional"),
        "Concise" to loc("Кратко", "Concise"), "Proofread" to loc("Исправить", "Proofread"),
        "Summary" to loc("Резюме", "Summary"), "Key points" to loc("Главное", "Key points")
    )
    Column(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()
            .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)
    ) {
        TopBar("Writing Tools", back)
        GlassField(text, { text = it }, loc("Вставь или напиши текст", "Paste or type your text"), minHeight = 150.dp)
        Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp), horizontalArrangement = Arrangement.End) {
            TextAction(loc("Вставить", "Paste")) { val t = pasteText(ctx); if (t.isNotBlank()) text = t }
            TextAction(loc("Очистить", "Clear"), text.isNotEmpty() || result.isNotEmpty(), color = Sk.Pink) { text = ""; result = "" }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Assistant.styles.forEach { st -> Chip(labels[st] ?: st, st == style) { style = st } }
        }
        PrimaryButton(
            if (busy) loc("Siri пишет…", "Siri is writing…") else loc("Переписать", "Rewrite"),
            Modifier.fillMaxWidth().padding(top = 18.dp), enabled = !busy && text.isNotBlank()
        ) {
            scope.launch { busy = true; result = Assistant.writing(ctx, style, text); busy = false }
        }
        if (busy || result.isNotEmpty()) {
            Glass(Modifier.fillMaxWidth().padding(top = 20.dp)) {
                Column(Modifier.padding(18.dp)) {
                    Text(loc("Результат", "Result"), color = Sk.Sub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp)
                    Spacer(Modifier.height(8.dp))
                    SelectionContainer { Text(if (busy) "…" else result, color = Color.White, fontSize = 17.sp, lineHeight = 24.sp) }
                    if (!busy && result.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TextAction(loc("Копировать", "Copy")) { copyText(ctx, result) }
                            TextAction(loc("Заменить текст", "Use as text")) { text = result }
                        }
                    }
                }
            }
        }
        BottomSpace()
    }
}

@Composable
fun GenmojiScreen(back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var p by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()
            .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)
    ) {
        TopBar("Genmoji", back)
        GlassField(p, { p = it }, loc("Опиши эмодзи, например «кот-космонавт»", "Describe an emoji, e.g. “astronaut cat”"), singleLine = true)
        PrimaryButton(
            if (busy) loc("Создаю…", "Creating…") else loc("Создать", "Create"),
            Modifier.fillMaxWidth().padding(top = 16.dp), enabled = !busy && p.isNotBlank()
        ) {
            scope.launch { busy = true; result = Assistant.genmoji(ctx, p); busy = false }
        }
        Glass(Modifier.fillMaxWidth().padding(top = 20.dp), radius = 28.dp) {
            Box(Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) {
                if (busy) Text("…", color = Sk.Sub, fontSize = 40.sp)
                else if (result.isEmpty()) Text("✨", fontSize = 56.sp, color = Color(0x55FFFFFF))
                else Text(result, fontSize = 96.sp, textAlign = TextAlign.Center)
            }
        }
        if (!busy && result.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.Center) {
                TextAction(loc("Копировать", "Copy")) { copyText(ctx, result) }
            }
        }
        BottomSpace()
    }
}
