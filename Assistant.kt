package com.apple.siri.clean

import android.Manifest
import android.app.Activity
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.provider.CalendarContract
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.SmsManager
import java.util.Calendar
import java.util.Locale
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.util.Base64
import android.location.LocationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.roundToInt
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference

data class Reply(val text: String, val big: Boolean = false, val speech: String? = null)

object ScreenContext {
    @Volatile var bitmap: Bitmap? = null
    @Volatile var text: String = ""
    @Volatile var app: String = ""
    @Volatile var session: SiriSession? = null
    /** Текст поля ввода, где стоял курсор, и выделенный текст (из контекста ассистента). */
    @Volatile var focusedText: String = ""
    @Volatile var selectedAny: String = ""
}

/** Активное окно Siri: запуск чужих приложений из окна на переднем плане HyperOS пропускает, из фона — блокирует. */
object Foreground {
    private var ref: WeakReference<Activity>? = null
    fun set(a: Activity?) { ref = if (a == null) null else WeakReference(a) }
    fun clear(a: Activity) { if (ref?.get() === a) ref = null }
    fun get(): Activity? = ref?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
}

object Assistant {
    const val SYSTEM = "You are Siri on Apple Intelligence. Answer politely and concisely (max 2 short sentences) in Apple's friendly tone, in the user's language. Plain text only, no markdown."
    const val NO_KEY = "Add a Gemini, Groq or OpenAI key in the Siri app and I can help with that."
    val styles = listOf("Friendly", "Professional", "Concise", "Proofread", "Summary", "Key points")
    private val hints = mapOf(
        "Friendly" to "Rewrite the text in a warm, friendly tone.",
        "Professional" to "Rewrite the text in a polished, professional tone.",
        "Concise" to "Rewrite the text to be as concise as possible, keeping the meaning.",
        "Proofread" to "Fix grammar, spelling and punctuation only. Keep wording.",
        "Summary" to "Summarize the text in 1-3 sentences.",
        "Key points" to "Extract the key points as a short dash list."
    )
    private val aliases = mapOf(
        "ютуб" to "youtube", "камера" to "camera", "настройки" to "settings", "телеграм" to "telegram",
        "ватсап" to "whatsapp", "хром" to "chrome", "браузер" to "chrome", "галерея" to "gallery",
        "часы" to "clock", "калькулятор" to "calculator", "карты" to "maps", "почта" to "gmail",
        "инстаграм" to "instagram", "музыка" to "music", "телефон" to "dialer", "контакты" to "contacts",
        "сообщения" to "messaging", "календарь" to "calendar", "фото" to "photos", "плей маркет" to "vending",
        "вк" to "vkontakte", "тикток" to "tiktok", "гугл" to "googlequicksearchbox", "заметки" to "notes",
        "диктофон" to "recorder", "файлы" to "files"
    )

    private val screenWords = listOf(
        "что на экране", "на моем экране", "на моём экране", "what's on", "whats on", "on my screen", "on the screen",
        "прочитай экран", "прочти экран", "прочитай с экрана", "прочитай что на", "прочитай эту страницу", "прочитай это",
        "что здесь написано", "что тут написано", "что написано", "о чем эта страница", "о чём эта страница",
        "что это за страница", "перескажи экран", "read my screen", "read the screen", "read this page",
        "summarize this page", "summarize this screen", "what does this say"
    )

    // «Переведи китайский», «переведи это», «translate the screen»: перевод того, что видно на экране (без готового текста после двоеточия)
    private val screenTranslate = Regex("(переведи|перевод|translate)")
    private val screenTranslateObj = Regex("экран|screen|китайск|японск|корейск|иероглиф|chinese|japanese|korean|надпис|эту страницу|this page|(^|\\s)(это|этот|эту|this|that)\\s*$|(^|\\s)(переведи|translate)\\s*$")

    fun isScreenCommand(q: String): Boolean {
        val l = q.lowercase()
        if (screenWords.any { l.contains(it) }) return true
        return screenTranslate.containsMatchIn(l) && !l.contains(":") && screenTranslateObj.containsMatchIn(l)
    }

    internal fun go(ctx: Context, i: Intent): Boolean = try {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        (Foreground.get() ?: ctx).startActivity(i); true
    } catch (e: Exception) { false }   // ActivityNotFound, SecurityException (нет разрешения), блокировка запуска из фона

    suspend fun writing(ctx: Context, style: String, text: String): String =
        AiClient.ask(ctx, "Text:\n$text", "You are Apple Intelligence Writing Tools. ${hints[style] ?: ""} Reply in the same language as the text. Return only the result, no preface.") ?: NO_KEY

    suspend fun genmoji(ctx: Context, prompt: String): String {
        val p = prompt.trim()
        val r = AiClient.ask(ctx, p, "You are Genmoji. Reply with ONLY 1 to 3 emoji that combine the described idea. No other text.")
        // при сбое сети или ключа не показываем извинение крупными буквами, а берём локальный эмодзи
        return if (r == null || AiClient.isFailure(r) || r.isBlank()) localEmoji(p) else r
    }

    private fun localEmoji(p: String): String {
        val l = p.lowercase()
        val map = listOf(
            listOf("кот", "cat", "кош") to "🐱", listOf("собак", "dog", "пес") to "🐶",
            listOf("пицц", "pizza") to "🍕", listOf("сердц", "love", "heart") to "❤️",
            listOf("огон", "fire") to "🔥", listOf("космос", "space", "ракет") to "🚀",
            listOf("солнц", "sun") to "☀️", listOf("дракон", "dragon") to "🐲",
            listOf("робот", "robot") to "🤖", listOf("корона", "king", "crown") to "👑"
        )
        val r = map.filter { (k, _) -> k.any { l.contains(it) } }.joinToString("") { it.second }
        return r.ifEmpty { "✨" }
    }

    private fun findContact(ctx: Context, name: String): Pair<String, String>? {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val hits = ArrayList<Pair<String, String>>()
        ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val n = c.getString(0) ?: continue
                val num = c.getString(1) ?: continue
                if (Fuzzy.matches(name, n)) hits.add(n to num)
            }
        }
        return hits.minByOrNull { it.first.length }
    }

    private fun toB64(b: Bitmap): String {
        val s = 1024f / maxOf(b.width, b.height)
        val sc = if (s < 1f) Bitmap.createScaledBitmap(b, (b.width * s).toInt(), (b.height * s).toInt(), true) else b
        val o = ByteArrayOutputStream()
        sc.compress(Bitmap.CompressFormat.JPEG, 70, o)
        return Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP)
    }

    private fun httpGet(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 15000
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun wmo(c: Int, ru: Boolean): String {
        val p = when (c) {
            0 -> "Clear|Ясно"
            1, 2 -> "Partly cloudy|Переменная облачность"
            3 -> "Overcast|Пасмурно"
            45, 48 -> "Fog|Туман"
            in 51..57 -> "Drizzle|Морось"
            in 61..67 -> "Rain|Дождь"
            in 71..77 -> "Snow|Снег"
            in 80..82 -> "Showers|Ливень"
            in 85..86 -> "Snow showers|Снегопад"
            in 95..99 -> "Thunderstorm|Гроза"
            else -> "Unknown|—"
        }
        val (e, r) = p.split("|")
        return if (ru) r else e
    }

    private suspend fun weather(ctx: Context, q: String): Reply = withContext(Dispatchers.IO) {
        val ru = q.any { it in 'а'..'я' || it in 'А'..'Я' }
        try {
            val city = Regex("""(?i)(?:\bв\s+|\bin\s+)([\p{L} .-]+?)\s*$""").find(q.trim())?.groupValues?.get(1)?.trim()
            val lat: Double
            val lon: Double
            var name = if (ru) "Сейчас" else "Now"
            if (!city.isNullOrEmpty()) {
                var hit: JSONObject? = null
                for (n in listOf(city, city.dropLast(1), city.dropLast(2)).filter { it.length >= 3 }) {
                    val g = JSONObject(httpGet("https://geocoding-api.open-meteo.com/v1/search?name=" + URLEncoder.encode(n, "UTF-8") + "&count=1&language=" + (if (ru) "ru" else "en")))
                    hit = g.optJSONArray("results")?.getJSONObject(0)
                    if (hit != null) break
                }
                if (hit == null) return@withContext Reply(if (ru) "Не удалось найти город $city." else "I couldn't find $city.")
                lat = hit.getDouble("latitude"); lon = hit.getDouble("longitude"); name = hit.getString("name")
            } else {
                if (ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                    return@withContext Reply(if (ru) "Разреши геолокацию в приложении Siri или скажи: погода в Париже." else "Allow location in the Siri app, or say 'weather in Paris'.")
                val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                val loc = lm.getProviders(true).mapNotNull { try { lm.getLastKnownLocation(it) } catch (e: SecurityException) { null } }.maxByOrNull { it.time }
                    ?: return@withContext Reply(if (ru) "Не могу определить, где ты. Скажи: погода в Париже." else "I can't tell where you are. Say 'weather in Paris'.")
                lat = loc.latitude; lon = loc.longitude
            }
            val w = JSONObject(httpGet("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code,wind_speed_10m&daily=temperature_2m_max,temperature_2m_min&timezone=auto&forecast_days=1"))
            val cur = w.getJSONObject("current")
            val d = w.getJSONObject("daily")
            val t = cur.getDouble("temperature_2m").roundToInt()
            val hi = d.getJSONArray("temperature_2m_max").getDouble(0).roundToInt()
            val lo = d.getJSONArray("temperature_2m_min").getDouble(0).roundToInt()
            val wind = cur.getDouble("wind_speed_10m").roundToInt()
            val desc = wmo(cur.getInt("weather_code"), ru)
            Reply(if (ru) "$name: $t°, $desc. Сегодня от $lo° до $hi°, ветер $wind км/ч." else "$name: $t°, $desc. Today $lo° to $hi°, wind $wind km/h.")
        } catch (e: Exception) {
            Reply(if (ru) "Не удалось получить погоду." else "I couldn't get the weather.")
        }
    }

    private suspend fun briefing(ctx: Context, ru: Boolean): Reply {
        val now = LocalDateTime.now()
        val hour = now.hour
        val greet = when {
            hour < 5 -> tr(ru, "Доброй ночи", "Good night")
            hour < 12 -> tr(ru, "Доброе утро", "Good morning")
            hour < 18 -> tr(ru, "Добрый день", "Good afternoon")
            else -> tr(ru, "Добрый вечер", "Good evening")
        }
        val date = if (ru) now.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale("ru")))
        else now.format(DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.ENGLISH))
        val sb = StringBuilder(tr(ru, "$greet${Intelligence.addr(ctx)}! Сегодня $date, ${now.format(DateTimeFormatter.ofPattern("HH:mm"))}.", "$greet${Intelligence.addr(ctx)}! It's $date, ${now.format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH))}."))
        try {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            sb.append(tr(ru, " Заряд: ${bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%.", " Battery: ${bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%."))
        } catch (_: Exception) {}
        val w = weather(ctx, tr(ru, "погода", "weather"))
        if (!w.text.startsWith("Разреши") && !w.text.startsWith("Не ") && !w.text.startsWith("Allow") && !w.text.startsWith("I can")) sb.append("\n").append(w.text)
        if (NotifStore.enabled(ctx)) {
            val fresh = NotifStore.recent(ctx, true).count { !it.read }
            sb.append("\n").append(if (fresh > 0) tr(ru, "Новых сообщений: $fresh. Скажи «что мне писали», и я их перескажу.", "New messages: $fresh. Say 'what did I miss' and I'll read them.") else tr(ru, "Новых сообщений нет.", "No new messages."))
        }
        return Reply(sb.toString())
    }

    // ======================= новые возможности =======================

    private fun tr(ru: Boolean, r: String, e: String) = if (ru) r else e

    private val phoneRe = Regex("^[+\\d][\\d\\s\\-()]{3,}$")
    private val leadRe = Regex("(?i)^(что|that|saying|:|,|-)\\s*")
    private fun stripLead(s: String) = s.trim().replace(leadRe, "").trim()

    private fun granted(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Длительность в секундах: «5 минут», «полчаса», «через час», «1.5 часа». */
    private fun duration(l: String): Int? {
        if (l.contains("полчаса") || l.contains("half an hour")) return 1800
        val m = Regex("(\\d+(?:[.,]\\d+)?)\\s*(секунд\\p{L}*|сек\\p{L}*|минут\\p{L}*|мин\\p{L}*|час\\p{L}*|seconds?|secs?|minutes?|mins?|hours?|hrs?|h\\b|m\\b|s\\b)").find(l)
        if (m != null) {
            val n = m.groupValues[1].replace(',', '.').toDouble()
            val u = m.groupValues[2]
            val mult = when {
                u.startsWith("с") || u.startsWith("sec") || u == "s" -> 1
                u.startsWith("м") || u.startsWith("min") || u == "m" -> 60
                else -> 3600
            }
            return (n * mult).toInt()
        }
        if (Regex("через\\s+час(?!\\p{L})|на\\s+час(?!\\p{L})|an hour").containsMatchIn(l)) return 3600
        return null
    }

    private fun fmtDur(sec: Int, ru: Boolean): String = when {
        sec % 3600 == 0 -> "${sec / 3600} " + tr(ru, "ч", "h")
        sec % 60 == 0 -> "${sec / 60} " + tr(ru, "мин", "min")
        else -> "$sec " + tr(ru, "сек", "s")
    }

    /** Время суток: «7:30», «в 7 утра», «на 7 30», «at 6 pm». */
    private fun clock(l: String): Pair<Int, Int>? {
        var h: Int
        var mi = 0
        val c = Regex("(\\d{1,2})[:.](\\d{2})").find(l)
        if (c != null) {
            h = c.groupValues[1].toInt(); mi = c.groupValues[2].toInt()
        } else {
            val a = Regex("(?:на|в|к|at|for)\\s+(\\d{1,2})(?:\\s*(?:час\\p{L}*|ч(?!\\p{L})))?(?:\\s+(\\d{1,2})(?:\\s*мин\\p{L}*)?)?").find(l)
                ?: Regex("(\\d{1,2})\\s*(?:am|pm|утра|вечера|дня|ночи)").find(l)
                ?: Regex("(\\d{1,2})(?:\\s+(\\d{2}))?").find(l)
                ?: return null
            h = a.groupValues[1].toInt()
            mi = if (a.groupValues.size > 2) a.groupValues[2].toIntOrNull() ?: 0 else 0
        }
        val pm = Regex("\\bpm\\b|вечера|вечером|дня|после обеда").containsMatchIn(l)
        val am = Regex("\\bam\\b|утра|утром").containsMatchIn(l)
        val night = l.contains("ночи")
        if (pm && h < 12) h += 12
        if (am && h == 12) h = 0
        if (night && h in 7..11) h += 12
        if (night && h == 12) h = 0
        if (h > 23 || mi > 59) return null
        return h to mi
    }

    private fun daysOf(l: String): ArrayList<Int>? {
        if (Regex("кажд\\p{L}* день|ежедневно|every day|daily").containsMatchIn(l)) return arrayListOf(1, 2, 3, 4, 5, 6, 7)
        if (Regex("по будням|будни|weekdays").containsMatchIn(l)) return arrayListOf(2, 3, 4, 5, 6)
        if (Regex("по выходным|выходные|weekends?").containsMatchIn(l)) return arrayListOf(1, 7)
        val map = listOf(
            "понедельн" to 2, "monday" to 2, "вторник" to 3, "tuesday" to 3, "сред" to 4, "wednesday" to 4,
            "четверг" to 5, "thursday" to 5, "пятниц" to 6, "friday" to 6, "суббот" to 7, "saturday" to 7,
            "воскресен" to 1, "sunday" to 1
        )
        val out = ArrayList<Int>()
        for ((k, v) in map) if (l.contains(k) && v !in out) out.add(v)
        return if (out.isEmpty() || !Regex("кажд|по |every|on ").containsMatchIn(l)) null else out
    }

    /** Известные пакеты приложения «Часы»: AOSP/Google, Xiaomi (HyperOS/MIUI), Samsung, OnePlus, Oppo, Huawei. */
    private val clockPkgs = listOf(
        "com.android.deskclock", "com.google.android.deskclock", "com.sec.android.app.clockpackage",
        "com.oneplus.deskclock", "com.coloros.alarmclock", "com.heytap.alarmclock", "com.huawei.deskclock",
        "com.android.alarmclock", "com.miui.clock"
    )

    private fun installed(ctx: Context, pkg: String) = try { ctx.packageManager.getPackageInfo(pkg, 0); true } catch (e: Exception) { false }

    /** Сначала обычный intent, потом явно в каждое установленное «Часы», сначала без UI, потом с UI. */
    private fun startClock(ctx: Context, make: (Boolean) -> Intent): Boolean {
        for (skip in listOf(true, false)) {
            if (go(ctx, make(skip))) return true
            for (p in clockPkgs) if (installed(ctx, p) && go(ctx, make(skip).setPackage(p))) return true
        }
        return false
    }

    private fun setAlarm(ctx: Context, h: Int, m: Int, label: String, days: ArrayList<Int>?): Boolean {
        val ok = startClock(ctx) { skip ->
            val i = Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, m)
                .putExtra(AlarmClock.EXTRA_MESSAGE, label).putExtra(AlarmClock.EXTRA_SKIP_UI, skip)
            if (days != null) i.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, days)
            i
        }
        if (ok) return true
        // «Часы» недоступны — ставим собственный будильник Siri
        val c = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        return LocalAlarm.schedule(ctx, c.timeInMillis, label, false)
    }

    private fun setTimer(ctx: Context, secs: Int, label: String): Boolean {
        val ok = startClock(ctx) { skip ->
            Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, secs)
                .putExtra(AlarmClock.EXTRA_MESSAGE, label).putExtra(AlarmClock.EXTRA_SKIP_UI, skip)
        }
        if (ok) return true
        // «Часы» недоступны — ставим собственный таймер Siri
        return LocalAlarm.schedule(ctx, System.currentTimeMillis() + secs * 1000L, label, true)
    }

    private fun call(ctx: Context, target: String, ru: Boolean): Reply {
        val t = target.trim()
        var number: String? = null
        var shown = t
        if (t.matches(phoneRe)) number = t.filter { it.isDigit() || it == '+' }
        else if (t.isNotEmpty()) {
            if (!granted(ctx, Manifest.permission.READ_CONTACTS)) {
                go(ctx, Intent(Intent.ACTION_DIAL))
                return Reply(tr(ru, "Мне нужен доступ к контактам: открой приложение Siri → Permissions. Пока открываю телефон.", "I need contacts access: open the Siri app → Permissions. Opening Phone for now."))
            }
            val c = findContact(ctx, t)
            if (c != null) { number = c.second; shown = c.first }
        }
        if (number == null) {
            go(ctx, Intent(Intent.ACTION_DIAL))
            return Reply(if (t.isEmpty()) tr(ru, "Открываю телефон.", "Opening Phone.")
            else tr(ru, "Не нашла «$t» в контактах. Открываю телефон.", "I couldn't find $t in your contacts. Opening Phone."))
        }
        val can = granted(ctx, Manifest.permission.CALL_PHONE)
        val ok = go(ctx, Intent(if (can) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)))
        if (!ok) return Reply(tr(ru, "Не удалось начать звонок.", "I couldn't start the call."))
        return Reply(if (can) tr(ru, "Звоню: $shown.", "Calling $shown.")
        else tr(ru, "Набрала номер $shown. Дай разрешение на звонки в приложении Siri, и я буду звонить сама.", "Dialed $shown. Grant the call permission in the Siri app and I'll place calls myself."))
    }

    private fun endOrAnswerCall(ctx: Context, answer: Boolean, ru: Boolean): Reply {
        if (!granted(ctx, Manifest.permission.ANSWER_PHONE_CALLS))
            return Reply(tr(ru, "Дай разрешение на управление звонками: приложение Siri → Permissions.", "Grant call-control permission: Siri app → Permissions."))
        return try {
            val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            if (answer) { tm.acceptRingingCall(); Reply(tr(ru, "Отвечаю на звонок.", "Answering the call.")) }
            else if (Build.VERSION.SDK_INT >= 28) { tm.endCall(); Reply(tr(ru, "Звонок завершён.", "Call ended.")) }
            else Reply(tr(ru, "Завершить звонок можно только на Android 9+.", "Ending calls needs Android 9+."))
        } catch (e: Exception) { Reply(tr(ru, "Не получилось управлять звонком.", "I couldn't control the call.")) }
    }

    private fun <T> splitTarget(rest: String, find: (String) -> T?): Triple<String, T?, String> {
        val words = rest.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        for (k in 1..2) {
            if (words.size <= k) break
            val name = words.take(k).joinToString(" ")
            val hit = find(name)
            if (hit != null) return Triple(name, hit, stripLead(words.drop(k).joinToString(" ")))
        }
        return Triple(words.firstOrNull().orEmpty(), null, stripLead(words.drop(1).joinToString(" ")))
    }

    private fun sendSms(ctx: Context, rest: String, ru: Boolean, strict: Boolean): Reply? {
        val (name, hit, text) = splitTarget(rest) { n -> if (n.matches(phoneRe)) n to n.filter { it.isDigit() || it == '+' } else findContact(ctx, n) }
        if (hit == null) return if (strict) Reply(tr(ru, "Не нашла контакт «$name».", "I couldn't find $name in your contacts.")) else null
        if (!granted(ctx, Manifest.permission.SEND_SMS))
            return Reply(tr(ru, "Дай разрешение на SMS: приложение Siri → Permissions.", "Grant SMS permission: Siri app → Permissions."))
        if (text.isBlank()) return Reply(tr(ru, "Что написать для ${hit.first}?", "What should I tell ${hit.first}?"))
        return try {
            val sm = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
            sm.sendMultipartTextMessage(hit.second, null, sm.divideMessage(text), null, null)
            Reply(tr(ru, "Отправила SMS для ${hit.first}: «$text».", "Sent an SMS to ${hit.first}: \"$text\"."))
        } catch (e: Exception) { Reply(tr(ru, "SMS не отправилось: ${e.message ?: ""}", "The SMS failed: ${e.message ?: ""}")) }
    }

    private fun replyMsg(ctx: Context, rest: String, ru: Boolean): Reply {
        if (!NotifStore.enabled(ctx) || NotifStore.service == null)
            return Reply(tr(ru, "Чтобы отвечать на сообщения, включи для Siri «Доступ к уведомлениям» в приложении.", "To reply to messages, turn on Notification access for Siri in the app."))
        val t = rest.trim()
        val noName = Regex("(?i)^(что|that|saying)\\s+(.+)$").find(t)
        if (noName != null) {
            val to = NotifStore.reply(ctx, null, noName.groupValues[2])
            return if (to != null) Reply(tr(ru, "Ответила ($to): «${noName.groupValues[2]}».", "Replied ($to): \"${noName.groupValues[2]}\"."))
            else Reply(tr(ru, "Нет сообщения, на которое можно ответить.", "There's no message to reply to."))
        }
        val words = t.split(Regex("\\s+")).filter { it.isNotEmpty() }
        for (k in 1..2) {
            if (words.size <= k) break
            val txt = stripLead(words.drop(k).joinToString(" "))
            if (txt.isBlank()) continue
            val to = NotifStore.reply(ctx, words.take(k).joinToString(" "), txt)
            if (to != null) return Reply(tr(ru, "Ответила ($to): «$txt».", "Replied ($to): \"$txt\"."))
        }
        return Reply(tr(ru, "Не нашла сообщение от «${words.firstOrNull().orEmpty()}», на которое можно ответить.", "I couldn't find a message from ${words.firstOrNull().orEmpty()} to reply to."))
    }

    private suspend fun describeMessages(ctx: Context, q: String, onlyMsg: Boolean): Reply {
        val ru = cyr(q)
        if (!NotifStore.enabled(ctx)) {
            go(ctx, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            return Reply(tr(ru, "Чтобы я читала сообщения, включи для Siri «Доступ к уведомлениям». Открываю настройки.", "To read your messages, turn on Notification access for Siri. Opening settings."))
        }
        val all = NotifStore.recent(ctx, onlyMsg)
        if (all.isEmpty()) return Reply(tr(ru, "Новых сообщений нет.", "No new messages."))
        val fresh = all.filter { !it.read }
        val list = (if (fresh.isNotEmpty()) fresh else all.takeLast(5)).takeLast(30)
        val tf = java.text.SimpleDateFormat("HH:mm", Locale.getDefault())
        val local = StringBuilder()
        local.append(if (fresh.isNotEmpty()) tr(ru, "Новых: ${list.size}. ", "${list.size} new. ") else tr(ru, "Новых нет, вот последние. ", "Nothing new. Here are the latest. "))
        for ((_, ms) in list.groupBy { it.who + "|" + it.app }) {
            val f = ms.first()
            local.append("${f.who}, ${f.app}: ").append(ms.joinToString("; ") { it.text }).append(". ")
        }
        var out = local.toString().trim()
        if (Prefs.key(ctx).isNotBlank()) {
            val data = list.joinToString("\n") { "[${tf.format(java.util.Date(it.time))}] ${it.who} via ${it.app}: ${it.text}" }
            val r = AiClient.ask(
                ctx, data,
                "You are Siri reading the user's incoming messages aloud. Retell EVERY message: who wrote it, in which app and what it says. Do not skip any. Group by sender, keep it short and natural. Plain text only, no markdown, no lists. Reply in ${if (ru) "Russian" else "English"}."
            )
            if (r != null && !r.startsWith("Sorry, I couldn't reach")) out = r
        }
        NotifStore.markRead(ctx, list)
        return Reply(out)
    }

    private suspend fun screen(ctx: Context, q: String): Reply {
        val ru = cyr(q)
        val l = q.lowercase()
        val text = ScreenContext.text
        val bmp = ScreenContext.bitmap
        if (text.isBlank() && bmp == null) {
            if (!SiriAccessibilityService.enabled(ctx)) {
                go(ctx, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                return Reply(tr(ru,
                    "Чтобы я видела экран, включи для Siri «Специальные возможности». Открываю настройки. Если пункт серый: Настройки → Приложения → Siri → ⋮ → «Разрешить ограниченные настройки».",
                    "To see your screen, turn on Accessibility for Siri. Opening settings. If it's greyed out: Settings → Apps → Siri → ⋮ → Allow restricted settings."))
            }
            return Reply(tr(ru, "Не получилось снять экран. Попробуй ещё раз.", "I couldn't capture the screen. Please try again."))
        }
        val readIt = Regex("прочита|прочти|прочесть|read|что написано|what does this say").containsMatchIn(l)
        if (readIt && text.isNotBlank()) return Reply(text.take(3000))
        if (Prefs.key(ctx).isNotBlank()) {
            val p = "The user asked: \"$q\". Look at the screenshot and answer. If they only asked what is on the screen, describe it briefly and say what I could do next. If they ask to translate (for example Chinese, Japanese or Korean text), translate the visible foreign text into the language they asked for (Russian if not specified); for short Chinese text add pinyin in brackets. Reply in ${if (ru) "Russian" else "English"}." +
                (if (text.isNotBlank()) "\nApp: ${ScreenContext.app}\nScreen text:\n${text.take(5000)}" else "")
            val r = AiClient.ask(ctx, p, SYSTEM, bmp?.let { toB64(it) })
            if (r != null && !r.startsWith("Sorry, I couldn't reach")) return Reply(r)
        }
        if (text.isNotBlank()) return Reply(tr(ru, "На экране (${ScreenContext.app}): ", "On screen (${ScreenContext.app}): ") + text.take(1500))
        return Reply(NO_KEY)
    }

    private suspend fun playMusic(ctx: Context, l: String, ru: Boolean): Reply {
        val (pkg, rest) = Music.appHint(l)
        var query = rest.replace(Regex("^(включи|поставь|запусти|играй|сыграй|воспроизведи|play|put on|start)\\s*"), "").trim()
        val filler = setOf("мне", "песню", "песня", "трек", "музыку", "музыка", "композицию", "исполнителя", "группу", "альбом",
            "song", "track", "music", "me", "some", "something", "что-нибудь", "что", "нибудь", "любую", "my", "a", "the")
        val words = query.split(Regex("\\s+")).filter { it.isNotEmpty() }.toMutableList()
        while (words.isNotEmpty() && words.first() in filler) words.removeAt(0)
        query = words.joinToString(" ")
        val p = Music.play(ctx, query, pkg)
            ?: return Reply(tr(ru,
                "Не получилось включить${if (query.isBlank()) "" else " «$query»"}. Пробовала: ${Music.trace.joinToString("; ").ifBlank { "музыкальных приложений нет" }}. Проверь интернет.",
                "I couldn't play${if (query.isBlank()) "" else " $query"}. Tried: ${Music.trace.joinToString("; ").ifBlank { "no music apps found" }}. Check your internet connection."))
        val appEn = if (p.app == "браузере") "the browser" else p.app
        return Reply(when {
            p.title != null -> tr(ru, "Включаю «${p.title}» (${p.app}).", "Playing ${p.title} (${p.app}).")
            !p.confirmed -> tr(ru, "Открыла ${if (query.isBlank()) "музыку" else "«$query»"} в ${p.app}. Если не заиграло, нажми ▶.", "Opened ${if (query.isBlank()) "music" else query} in $appEn. If it doesn't start, tap play.")
            query.isBlank() -> tr(ru, "Включаю музыку в ${p.app}.", "Playing music in $appEn.")
            else -> tr(ru, "Включаю «$query» в ${p.app}.", "Playing $query in $appEn.")
        })
    }

    private fun volume(ctx: Context, l: String, dl: String, ru: Boolean): Reply {
        fun has(vararg w: String) = w.any { l.contains(it) }
        val a = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val st = AudioManager.STREAM_MUSIC
        val max = a.getStreamMaxVolume(st)
        val n = Regex("(\\d{1,3})").find(dl)?.groupValues?.get(1)?.toIntOrNull()
        when {
            has("без звука", "mute", "заглуши") -> a.setStreamVolume(st, 0, AudioManager.FLAG_SHOW_UI)
            n != null -> a.setStreamVolume(st, (max * n.coerceIn(0, 100) / 100.0).roundToInt(), AudioManager.FLAG_SHOW_UI)
            has("максим", "на полную", "full", "max") -> a.setStreamVolume(st, max, AudioManager.FLAG_SHOW_UI)
            has("громче", "louder", "прибав", "увелич", "повыс", "volume up", "turn up") ->
                repeat(3) { a.adjustStreamVolume(st, AudioManager.ADJUST_RAISE, if (it == 2) AudioManager.FLAG_SHOW_UI else 0) }
            has("тише", "quieter", "убав", "уменьш", "пониз", "volume down", "turn down", "lower") ->
                repeat(3) { a.adjustStreamVolume(st, AudioManager.ADJUST_LOWER, if (it == 2) AudioManager.FLAG_SHOW_UI else 0) }
            else -> a.adjustStreamVolume(st, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
        }
        val pct = a.getStreamVolume(st) * 100 / max
        return Reply(tr(ru, "Громкость: $pct%.", "Volume: $pct%."))
    }

    private fun settingsPanel(ctx: Context, l: String, ru: Boolean): Reply? {
        fun has(vararg w: String) = w.any { l.contains(it) }
        if (!has("включ", "выключ", "отключ", "настро", "открой", "turn", "toggle", "open", "enable", "disable", "switch")) return null
        val (act, name) = when {
            has("wi-fi", "wifi", "вай-фай", "вайфай", "вай фай") ->
                (if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIFI_SETTINGS) to "Wi-Fi"
            has("bluetooth", "блютуз", "блютус", "блутус") -> Settings.ACTION_BLUETOOTH_SETTINGS to "Bluetooth"
            has("авиарежим", "режим полета", "режим полёта", "airplane") -> Settings.ACTION_AIRPLANE_MODE_SETTINGS to tr(ru, "режима полёта", "airplane mode")
            has("не беспокоить", "do not disturb") -> "android.settings.ZEN_MODE_SETTINGS" to tr(ru, "«Не беспокоить»", "Do Not Disturb")
            has("яркость", "brightness") -> Settings.ACTION_DISPLAY_SETTINGS to tr(ru, "экрана", "display")
            has("геолокац", "местоположен", "gps") -> Settings.ACTION_LOCATION_SOURCE_SETTINGS to tr(ru, "геолокации", "location")
            has("мобильный интернет", "мобильные данные", "mobile data") ->
                (if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_DATA_ROAMING_SETTINGS) to tr(ru, "мобильных данных", "mobile data")
            else -> return null
        }
        go(ctx, Intent(act))
        return Reply(tr(ru, "Открыла настройки $name: Android не разрешает приложениям переключать это самим.", "Opened $name settings: Android doesn't let apps flip this switch directly."))
    }

    private fun helpText(ru: Boolean) = tr(ru,
        "Я умею: ставить будильники и таймеры, напоминать, включать музыку, звонить и писать SMS, читать и отправлять ответы на сообщения, читать экран, смотреть через встроенную камеру («посмотри на камеру»), говорить погоду, время, заряд батареи, менять громкость, считать, прокладывать маршруты, искать в интернете, переводить, включать фонарик, открывать приложения, Writing Tools голосом («измени мой текст на более вежливый», «исправь ошибки», «сократи»), Compose («напиши письмо…»), умные ответы («предложи ответ»), важные уведомления, память («запомни…», «называй меня Арбуз»), картинки («нарисуй…»), Genmoji и Clean Up.",
        "I can set alarms and timers, remind you, play music, call and text, read and answer your messages, read your screen, look through the built-in camera, tell the weather, time and battery, change volume, calculate, navigate, search the web, translate, toggle the flashlight, open apps, and use Writing Tools by voice (\"make my text more polite\"), Compose, smart replies, priority notifications, memory (\"remember…\"), image generation (\"draw…\"), Genmoji and Clean Up.")

    /** Название (по-русски и по-английски) -> пакеты, в том числе приложения Xiaomi/HyperOS. */
    private val appKeys: List<Pair<List<String>, List<String>>> = listOf(
        listOf("часы", "clock", "будильники") to clockPkgs,
        listOf("калькулятор", "calculator") to listOf("com.miui.calculator", "com.android.calculator2", "com.google.android.calculator"),
        listOf("камера", "camera") to listOf("com.android.camera", "com.mi.android.camera", "com.google.android.GoogleCamera", "com.sec.android.app.camera"),
        listOf("галерея", "gallery") to listOf("com.miui.gallery", "com.google.android.apps.photos", "com.sec.android.gallery3d"),
        listOf("фото", "photos") to listOf("com.google.android.apps.photos", "com.miui.gallery"),
        listOf("настройки", "settings") to listOf("com.android.settings"),
        listOf("телефон", "звонилка", "dialer", "phone") to listOf("com.android.contacts", "com.google.android.dialer", "com.android.dialer", "com.samsung.android.dialer"),
        listOf("контакты", "contacts") to listOf("com.android.contacts", "com.google.android.contacts"),
        listOf("сообщения", "смс", "messages") to listOf("com.android.mms", "com.google.android.apps.messaging", "com.samsung.android.messaging"),
        listOf("заметки", "notes") to listOf("com.miui.notes", "com.google.android.keep"),
        listOf("диктофон", "recorder") to listOf("com.android.soundrecorder", "com.miui.soundrecorder"),
        listOf("файлы", "проводник", "files") to listOf("com.mi.android.globalFileexplorer", "com.android.fileexplorer", "com.google.android.apps.nbu.files"),
        listOf("погода", "weather") to listOf("com.miui.weather2", "com.google.android.googlequicksearchbox"),
        listOf("календарь", "calendar") to listOf("com.android.calendar", "com.google.android.calendar", "com.miui.calendar"),
        listOf("браузер", "browser") to listOf("com.android.browser", "com.mi.globalbrowser", "com.android.chrome"),
        listOf("хром", "chrome") to listOf("com.android.chrome"),
        listOf("ютуб", "youtube") to listOf("com.google.android.youtube"),
        listOf("ватсап", "вотсап", "whatsapp") to listOf("com.whatsapp", "com.whatsapp.w4b"),
        listOf("телеграм", "телеграмм", "telegram") to listOf("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram"),
        listOf("инстаграм", "instagram") to listOf("com.instagram.android"),
        listOf("тикток", "tiktok") to listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"),
        listOf("вк", "вконтакте", "vk") to listOf("com.vkontakte.android"),
        listOf("почта", "gmail", "джимейл") to listOf("com.google.android.gm", "com.android.email"),
        listOf("карты", "maps") to listOf("com.google.android.apps.maps"),
        listOf("плей маркет", "гугл плей", "google play", "play market", "play store") to listOf("com.android.vending"),
        listOf("безопасность", "security") to listOf("com.miui.securitycenter"),
        listOf("темы", "themes") to listOf("com.android.thememanager"),
        listOf("музыка", "music") to listOf("com.miui.player", "com.google.android.apps.youtube.music", "com.spotify.music"),
        listOf("спотифай", "spotify") to listOf("com.spotify.music"),
        listOf("гугл", "google") to listOf("com.google.android.googlequicksearchbox"),
        listOf("ассистент", "assistant") to listOf("com.google.android.apps.googleassistant", "com.google.android.googlequicksearchbox")
    )
    private val noiseWords = setOf("приложение", "приложуху", "программу", "программа", "мне", "пожалуйста", "app", "the", "please", "application", "my", "мою", "моё", "мой")

    private fun keyMatch(name: String, key: String): Boolean =
        name == key || (key.length >= 4 && name.length >= 3 &&
            (name.startsWith(key.dropLast(1)) || (name.length >= 4 && key.startsWith(name.dropLast(1)))))

    private fun findApp(ctx: Context, name: String): android.content.pm.ResolveInfo? {
        val pm = ctx.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val n = Fuzzy.norm(name)
        fun lab(r: android.content.pm.ResolveInfo) = Fuzzy.norm(r.loadLabel(pm).toString())
        return apps.firstOrNull { lab(it) == n }
            ?: apps.firstOrNull { lab(it).startsWith(n) }
            ?: apps.firstOrNull { lab(it).contains(n) }
            ?: apps.firstOrNull { it.activityInfo.packageName.contains(n.replace(" ", "")) }
            ?: apps.firstOrNull { Fuzzy.matches(n, lab(it)) }
    }

    /** Возвращает название запущенного приложения или null. */
    private fun openApp(ctx: Context, rawName: String): String? {
        val pm = ctx.packageManager
        val name = Fuzzy.norm(rawName).split(Regex("\\s+")).filter { it.isNotEmpty() && it !in noiseWords }.joinToString(" ").trim(' ', '.', ',', '!')
        if (name.isEmpty()) return null
        fun labelOf(p: String) = try { pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString() } catch (e: Exception) { p }
        for ((keys, pkgs) in appKeys) {
            if (keys.none { keyMatch(name, it) }) continue
            for (p in pkgs) {
                val li = pm.getLaunchIntentForPackage(p) ?: continue
                if (go(ctx, li)) return labelOf(p)
            }
            if (keys.first() == "часы" && go(ctx, Intent(AlarmClock.ACTION_SHOW_ALARMS))) return "Часы"
        }
        val hit = findApp(ctx, name) ?: return null
        val pkg = hit.activityInfo.packageName
        val li = pm.getLaunchIntentForPackage(pkg)
            ?: Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(pkg, hit.activityInfo.name)
        return if (go(ctx, li)) hit.loadLabel(pm).toString() else null
    }

    suspend fun handle(ctx: Context, raw: String): Reply {
        val ru = cyr(raw)
        val q = raw.trim().replace(Regex("(?i)^((привет|здравствуй\\p{L}*|окей|ок|okay|эй|хей|хэй|слушай|hey|hi|ok)[,!]?\\s+)?(сири|siri)[,!.:\\s]*"), "").trim()
        if (q.isEmpty()) return Reply(tr(ru, "Слушаю.", "I'm listening."))
        val l = q.lowercase()
        val dl = Digits.convert(l)
        fun has(vararg w: String) = w.any { l.contains(it) }

        if (Regex("^(привет|здравствуй\\p{L}*|hello|hi|hey)[!. ]*$").matches(l)) return Reply(tr(ru, "Привет${Intelligence.addr(ctx)}! Чем помочь?", "Hi${Intelligence.addr(ctx)}! How can I help?"))
        if (Regex("^(спасибо|благодарю|thanks|thank you)[!. ]*").containsMatchIn(l)) return Reply(tr(ru, "Всегда пожалуйста${Intelligence.addr(ctx)}!", "You're welcome${Intelligence.addr(ctx)}!"))
        if (l == "help" || has("что ты умеешь", "что умеешь", "твои функции", "what can you do", "твои возможности")) return Reply(helpText(ru))

        Intelligence.memoryCommand(ctx, q, l, ru)?.let { return it }
        Intelligence.undo(ctx, l, ru)?.let { return it }
        Intelligence.sendSuggestion(ctx, l, ru)?.let { return it }
        if (Regex("^(доброе утро|добрый день|добрый вечер|good morning|good afternoon|good evening)[!. ]*$").matches(l) ||
            has("что у меня сегодня", "сводка дня", "утренняя сводка", "брифинг", "daily briefing", "brief me", "what's my day", "what is my day") ||
            Regex("мой день(?! рожд)").containsMatchIn(l)) return briefing(ctx, ru)

        val camTranslate = Regex("(переведи|перевод|translate).*(камер|camera)|(камер|camera).*(переведи|перевод|translate)").containsMatchIn(l)
        if (camTranslate || Regex("посмотри\\s+(на|в|через)\\s+(мою\\s+|свою\\s+|твою\\s+)?камер|посмотри\\s+(на\\s+)?(это|эт[оу])(?!\\p{L})|включи\\s+камеру\\s+и\\s+посмотри|look\\s+(at|through)\\s+(the\\s+|my\\s+)?camera|what\\s+am\\s+i\\s+looking\\s+at|что\\s+я\\s+(сейчас\\s+)?вижу").containsMatchIn(l)) {
            val vi = Intent(ctx, VisionActivity::class.java)
            if (camTranslate) vi.putExtra("ask", tr(ru, "Переведи весь иностранный текст на фото на русский", "Translate all the foreign text in the photo into English"))
            return if (go(ctx, vi)) Reply(tr(ru, if (camTranslate) "Открываю камеру: наведи на текст и сфотографируй, я переведу." else "Открываю камеру: сфотографируй и спроси.", if (camTranslate) "Opening the camera: point at the text and take a photo, I'll translate." else "Opening the camera: take a photo and ask me."))
            else Reply(tr(ru, "Не получилось открыть камеру.", "I couldn't open the camera."))
        }

        if (isScreenCommand(q)) return screen(ctx, q)

        if (Intelligence.isWriting(l)) return Intelligence.writing(ctx, q, l, ru)
        if (Intelligence.isSmartReply(l)) return Intelligence.smartReply(ctx, ru)
        if (Intelligence.isPriority(l)) return Intelligence.priority(ctx, ru)

        if (has("положи трубку", "сбрось звонок", "сбрось вызов", "заверши вызов", "завершить звонок", "end the call", "hang up", "end call")) return endOrAnswerCall(ctx, false, ru)
        if (has("ответь на звонок", "ответь на вызов", "возьми трубку", "answer the call", "accept the call", "pick up the call")) return endOrAnswerCall(ctx, true, ru)

        Regex("(?i)^(ответь|ответить|reply)\\s+(.*)$").find(q)?.let { return replyMsg(ctx, it.groupValues[2], ru) }

        val sm = Regex("(?i)^(отправь|отправить|пошли|напиши|написать|send|text)\\s+(.*)$").find(q)
        if (sm != null) {
            val rest0 = sm.groupValues[2]
            val explicit = Regex("(?i)^(смс|sms|сообщение|message)(?!\\p{L})").containsMatchIn(rest0)
            val strict = sm.groupValues[1].lowercase() !in setOf("напиши", "написать", "text") || explicit
            val rest = rest0.replace(Regex("(?i)^(смс|sms|сообщение|message|text)\\s+"), "").replace(Regex("(?i)^to\\s+"), "")
            sendSms(ctx, rest, ru, strict)?.let { return it }
        }

        if (Intelligence.isCompose(l)) return Intelligence.compose(ctx, q, ru)
        Intelligence.image(ctx, q, ru)?.let { return it }

        val askMsgs = has("что мне писали", "что мне написали", "кто мне писал", "кто мне написал", "кто писал", "что писали", "что написали",
            "что я пропустил", "что мне пришло", "что пришло", "есть новые", "новые сообщения", "мои сообщения",
            "read my messages", "read messages", "any messages", "new messages", "what did i miss", "who texted", "who messaged") ||
            (has("сообщени", "message", "смс", "sms") && has("прочит", "прочт", "расскаж", "покаж", "есть ", "какие", "read", "any", "show", "tell"))
        if (askMsgs) return describeMessages(ctx, q, true)
        if (has("уведомлен", "notifications")) return describeMessages(ctx, q, false)

        if (has("погод", "weather", "температур")) return weather(ctx, q)
        if (has("ластик", "clean up", "cleanup")) {
            go(ctx, Intent(ctx, CleanUpActivity::class.java)); return Reply(tr(ru, "Открываю Clean Up.", "Opening Clean Up."))
        }
        if (has("генмодзи", "genmoji", "сделай эмодзи", "создай эмодзи")) {
            val p = q.replace(Regex("(?i)(создай|сделай|create|make)?\\s*(генмодзи|genmoji)\\s*"), "")
            return Reply(genmoji(ctx, p.ifBlank { "sparkle" }), big = true)
        }
        if (has("фонар", "flashlight", "torch", "вспышк")) {
            val off = has("выключ", "отключ", "погаси", "потуши", "убери", "turn off", "switch off", " off")
            val onWord = has("включ", "зажги", "засвети", "turn on", "switch on", " on")
            val want: Boolean? = when { off -> false; onWord -> true; else -> null }   // без слов «включи/выключи» — переключаем
            val r = Torch.set(ctx, want)
            return Reply(when (r.status) {
                Torch.Status.OK -> tr(ru, if (r.on) "Фонарик включён." else "Фонарик выключен.", if (r.on) "Flashlight is on." else "Flashlight is off.")
                Torch.Status.NO_FLASH -> tr(ru, "На этом устройстве нет вспышки.", "This device has no flash.")
                Torch.Status.BUSY -> tr(ru, "Камеру сейчас использует другое приложение, фонарик включить не получилось.", "Another app is using the camera, so I can't use the flashlight.")
                Torch.Status.FAILED ->
                    if (ctx.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                        tr(ru, "Не получилось. Дай Siri разрешение «Камера» (приложение Siri → Permissions) и повтори.", "That didn't work. Give Siri the Camera permission (Siri app → Permissions) and try again.")
                    else tr(ru, "Не получилось переключить фонарик.", "I couldn't switch the flashlight.")
            })
        }

        if (has("напомни", "remind me")) {
            val rel = if (Regex("через|\\bin\\b").containsMatchIn(dl)) duration(dl) else null
            var task = q.replace(Regex("(?i)^(напомни(\\s+мне)?|remind me)\\s*"), "")
                .replace(Regex("(?i)через\\s+(?:полчаса|час(?!\\p{L}))"), "")
                .replace(Regex("(?i)(через|in)\\s+(?:\\d+|\\p{L}+)\\s+(?:сек\\p{L}*|мин\\p{L}*|час\\p{L}*|sec\\p{L}*|min\\p{L}*|hour\\p{L}*|hr\\p{L}*)"), "")
                .replace(Regex("(?i)(в|на|at)\\s+\\d{1,2}([:.]\\d{2})?\\s*(утра|вечера|дня|ночи|am|pm)?"), "")
                .replace(Regex("(?i)(?<!\\p{L})(завтра|сегодня|tomorrow|today)(?!\\p{L})"), "")
                .trim().replace(Regex("(?i)^(что|о|об|про|to|that|about)\\s+"), "").trim(' ', ',', '.')
            if (task.isBlank()) task = tr(ru, "Напоминание", "Reminder")
            if (rel != null) {
                return if (setTimer(ctx, rel, task)) Reply(tr(ru, "Напомню через ${fmtDur(rel, ru)}: $task.", "I'll remind you in ${fmtDur(rel, ru)}: $task."))
                else Reply(tr(ru, "Не получилось поставить: HyperOS блокирует запуск. Открой приложение Siri → «Фоновая работа» и дай все разрешения.", "I couldn't set it: HyperOS blocked the launch. Open the Siri app → Background access and allow everything."))
            }
            val cue = Regex("\\d{1,2}[:.]\\d{2}|(?:в|на|at)\\s+\\d").containsMatchIn(dl)
            val hm = if (cue) clock(dl) else null
            if (hm != null) {
                return if (setAlarm(ctx, hm.first, hm.second, task, null))
                    "%02d:%02d".format(hm.first, hm.second).let { hhmm -> Reply(tr(ru, "Напомню в $hhmm: $task.", "I'll remind you at $hhmm: $task.")) }
                else Reply(tr(ru, "Не получилось поставить: HyperOS блокирует запуск. Открой приложение Siri → «Фоновая работа» и дай все разрешения.", "I couldn't set it: HyperOS blocked the launch. Open the Siri app → Background access and allow everything."))
            }
            return Reply(tr(ru, "Когда напомнить? Например: «напомни через 30 минут позвонить маме».", "When? Try: 'remind me in 30 minutes to call mom'."))
        }

        if (has("таймер", "timer")) {
            if (has("отмени", "удали", "останови", "cancel", "stop", "покажи", "show")) {
                LocalAlarm.cancelAll(ctx); go(ctx, Intent(AlarmClock.ACTION_SHOW_TIMERS)); return Reply(tr(ru, "Открыла таймеры.", "Opened your timers."))
            }
            val d = duration(dl) ?: return Reply(tr(ru, "На сколько? Например: «таймер на 5 минут».", "For how long? Try 'set a timer for 5 minutes'."))
            return if (setTimer(ctx, d, "Siri")) Reply(tr(ru, "Таймер на ${fmtDur(d, ru)} запущен.", "Timer set for ${fmtDur(d, ru)}."))
            else Reply(tr(ru, "Не получилось поставить: HyperOS блокирует запуск. Открой приложение Siri → «Фоновая работа» и дай все разрешения.", "I couldn't set it: HyperOS blocked the launch. Open the Siri app → Background access and allow everything."))
        }

        if (has("будильник", "alarm", "разбуди", "wake me")) {
            if (has("отмени", "удали", "убери", "выключи", "покажи", "список", "cancel", "delete", "remove", "turn off", "show")) {
                LocalAlarm.cancelAll(ctx)
                go(ctx, Intent(AlarmClock.ACTION_SHOW_ALARMS))
                return Reply(tr(ru, "Открыла список будильников: удалить нужный можно одним свайпом.", "Opened your alarms: swipe the one you want to remove."))
            }
            val rel = if (Regex("через|\\bin\\b").containsMatchIn(dl)) duration(dl) else null
            val hm = if (rel != null) {
                val c = Calendar.getInstance().apply { add(Calendar.SECOND, rel) }
                c.get(Calendar.HOUR_OF_DAY) to c.get(Calendar.MINUTE)
            } else clock(dl)
            if (hm == null) return Reply(tr(ru, "На какое время? Например: «будильник на 7:30».", "What time? Try 'set an alarm for 7:30'."))
            val days = daysOf(dl)
            return if (setAlarm(ctx, hm.first, hm.second, "Siri", days))
                Reply(tr(ru, "Будильник на %02d:%02d поставлен${if (days != null) " (с повтором)" else ""}.", "Alarm set for %02d:%02d${if (days != null) " (repeating)" else ""}.").format(hm.first, hm.second))
            else Reply(tr(ru, "Не получилось поставить: HyperOS блокирует запуск. Открой приложение Siri → «Фоновая работа» и дай все разрешения.", "I couldn't set it: HyperOS blocked the launch. Open the Siri app → Background access and allow everything."))
        }

        if (l.startsWith("call ") || has("позвони", "набери", "вызови", "звони ")) {
            val t = q.replace(Regex("(?i)^(call|позвони|набери|вызови|звони)\\s*"), "").trim()
            return call(ctx, t, ru)
        }

        if (has("пауза", "паузу", "pause", "останови музыку", "выключи музыку", "stop the music", "stop music")) {
            return Reply(if (Music.pause(ctx)) tr(ru, "Пауза.", "Paused.") else tr(ru, "Сейчас ничего не играет.", "Nothing is playing."))
        }
        if (has("продолжи", "возобнови", "resume", "continue playing", "unpause")) { Music.resume(ctx); return Reply(tr(ru, "Продолжаю.", "Resuming.")) }
        if (has("следующ", "next song", "next track", "skip", "пропусти трек", "переключи трек")) { Music.next(ctx); return Reply(tr(ru, "Следующий трек.", "Next track.")) }
        if (has("предыдущ", "previous song", "previous track", "прошлый трек")) { Music.previous(ctx); return Reply(tr(ru, "Предыдущий трек.", "Previous track.")) }

        if (has("громкост", "громче", "тише", "volume", "louder", "quieter", "без звука", "mute", "заглуши")) return volume(ctx, l, dl, ru)

        settingsPanel(ctx, l, ru)?.let { return it }

        if (Regex("^(включи|поставь|играй|сыграй|воспроизведи|play|put on)(?!\\p{L})").containsMatchIn(l)) return playMusic(ctx, l, ru)

        if (has("заряд", "батаре", "battery")) {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val st = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val ch = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
            return Reply(tr(ru, "Заряд: $pct%${if (ch) ", телефон заряжается" else ""}.", "Battery: $pct%${if (ch) ", charging" else ""}."))
        }
        if (has("который час", "сколько времени", "what time", "current time", "время сейчас", "сколько сейчас времени")) {
            val t = LocalDateTime.now()
            return Reply(tr(ru, "Сейчас ${t.format(DateTimeFormatter.ofPattern("HH:mm"))}.", "It's ${t.format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH))}."))
        }
        if (has("какое сегодня число", "какое число", "какой сегодня день", "какая сегодня дата", "какой день недели", "what's the date", "what is the date", "what day", "today's date")) {
            val t = LocalDateTime.now()
            return Reply(if (ru) t.format(DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy", Locale("ru")))
            else t.format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.ENGLISH)))
        }

        Calc.tryEval(q)?.let { return Reply(tr(ru, "Получается $it.", "That's $it.")) }

        if (has("маршрут", "проложи", "навигац", "как доехать", "как добраться", "navigate", "directions to", "route to")) {
            val dest = (Regex("(?i)(?:(?<!\\p{L})(?:до|в|к|на|to)(?!\\p{L}))\\s+(.+)$").find(q)?.groupValues?.get(1)
                ?: q.replace(Regex("(?i)(проложи|построй|маршрут|навигацию|навигация|как доехать|как добраться|navigate|directions|route)"), "")).trim()
            if (dest.isBlank()) return Reply(tr(ru, "Куда ехать?", "Where to?"))
            val ok = go(ctx, Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(dest))).setPackage("com.google.android.apps.maps")) ||
                go(ctx, Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(dest))))
            return Reply(if (ok) tr(ru, "Прокладываю маршрут: $dest.", "Navigating to $dest.") else tr(ru, "Не нашла приложение с картами.", "I couldn't find a maps app."))
        }

        if (has("загугли", "погугли", "найди в интернете", "поищи в интернете", "поищи", "search for", "look up", "google ")) {
            val s = q.replace(Regex("(?i)(загугли|погугли|найди в интернете|поищи в интернете|поищи|search for|look up|google)\\s*"), "").trim()
            if (s.isBlank()) return Reply(tr(ru, "Что искать?", "What should I search for?"))
            val ok = go(ctx, Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, s))
            return Reply(if (ok) tr(ru, "Ищу: $s.", "Searching: $s.") else tr(ru, "Не нашла браузер.", "I couldn't find a browser."))
        }

        if (has("сфотографируй", "сфоткай", "сделай фото", "сделай снимок", "сделай селфи", "сними видео", "take a photo", "take a picture", "take a selfie", "record a video")) {
            val video = has("видео", "video")
            val i = Intent(if (video) MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.ACTION_IMAGE_CAPTURE)
            if (has("селфи", "selfie")) i.putExtra("android.intent.extras.CAMERA_FACING", 1)
            return Reply(if (go(ctx, i)) tr(ru, "Открыла камеру: осталось нажать на затвор.", "Opened the camera: just tap the shutter.") else tr(ru, "Не нашла камеру.", "I couldn't find a camera app."))
        }

        if (has("в календарь", "создай событие", "добавь событие", "запланируй", "schedule a", "schedule an", "add to calendar", "create an event", "create event")) {
            val tomorrow = has("завтра", "tomorrow")
            val cue = Regex("\\d{1,2}[:.]\\d{2}|(?:в|на|at)\\s+\\d").containsMatchIn(dl)
            val hm = if (cue) clock(dl) else null
            val c = Calendar.getInstance()
            if (tomorrow) c.add(Calendar.DAY_OF_YEAR, 1)
            if (hm != null) { c.set(Calendar.HOUR_OF_DAY, hm.first); c.set(Calendar.MINUTE, hm.second) } else c.add(Calendar.HOUR_OF_DAY, 1)
            c.set(Calendar.SECOND, 0)
            var title = q.replace(Regex("(?i)(добавь|создай|запланируй|поставь|schedule|add|create)\\s*(в календарь|событие|встречу|an?\\s+event|a\\s+meeting|to calendar)?"), "")
                .replace(Regex("(?i)(в|на|at)\\s+\\d{1,2}([:.]\\d{2})?\\s*(утра|вечера|дня|ночи|am|pm)?"), "")
                .replace(Regex("(?i)(?<!\\p{L})(завтра|сегодня|tomorrow|today)(?!\\p{L})"), "").trim(' ', ',', '.')
            if (title.isBlank()) title = tr(ru, "Событие", "Event")
            val ok = go(ctx, Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, title)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, c.timeInMillis)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, c.timeInMillis + 3600_000))
            return Reply(if (ok) tr(ru, "Открыла календарь: «$title». Осталось нажать «Сохранить».", "Opened Calendar: \"$title\". Just tap Save.") else tr(ru, "Не нашла календарь.", "I couldn't find a calendar app."))
        }

        if (has("переведи", "translate")) {
            val r = AiClient.ask(ctx, q, "You are a translator. Perform the translation the user asks for. Return only the translation, no comments.")
            return Reply(r ?: NO_KEY)
        }

        if (has("открой", "open ", "запусти", "launch")) {
            val name = Regex("(?:открой|open|запусти|launch)\\s+(.+)$").find(l)?.groupValues?.get(1)?.trim().orEmpty()
            val opened = if (name.isNotEmpty()) openApp(ctx, name) else null
            if (opened != null) return Reply(tr(ru, "Открываю $opened.", "Opening $opened."))
            return Reply(tr(ru, "Не нашла приложение «$name».", "I couldn't find an app called $name."))
        }

        if (has("перепиши", "rewrite", "summar", "сводк", "proofread", "key points", "ключев") || (has("проверь") && q.contains(":"))) {
            val style = when {
                has("professional", "профессиональ", "делов") -> "Professional"
                has("concise", "кратк", "коротк") -> "Concise"
                has("proofread", "проверь") -> "Proofread"
                has("key points", "ключев") -> "Key points"
                has("summar", "сводк") -> "Summary"
                else -> "Friendly"
            }
            val body = if (q.contains(":")) q.substringAfter(":").trim() else ""
            if (body.isEmpty()) return Reply(tr(ru, "Скажи текст так: «перепиши дружелюбно: твой текст».", "Tell me the text, like 'rewrite friendly: your text'."))
            return Reply(writing(ctx, style, body))
        }
        return Reply(Intelligence.chat(ctx, q) ?: NO_KEY)
    }
}
