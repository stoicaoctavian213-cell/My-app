package com.apple.siri.clean

import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.KeyEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Результат попытки включить музыку: в каком приложении и подтвердилось ли, что звук пошёл. */
class Played(val app: String, val confirmed: Boolean, val title: String? = null)

/**
 * Реальное воспроизведение. Порядок:
 * 1) тихо через MediaBrowser/MediaController установленного стримингового приложения;
 * 2) через intent PLAY_FROM_SEARCH (только для известных стриминговых приложений);
 * 3) запасной вариант: находим первый ролик на YouTube и открываем его (приложение YouTube само начинает играть);
 * 4) последний вариант: собственный плеер (InApp) с бесплатным каталогом Audius, работает без приложений и без VPN.
 * Каждый шаг проверяется по AudioManager.isMusicActive, поэтому «Включаю…» говорится только если звук правда пошёл.
 */
object Music {
    private const val YOUTUBE = "com.google.android.youtube"

    /**
     * Окно Siri регистрирует сюда выключатель своего звука «думаю»: он играет через MediaPlayer на потоке музыки,
     * из-за чего isMusicActive всегда true и проверка «заиграло» срабатывала сразу, даже когда ничего не играло.
     */
    @Volatile var silenceOwnSounds: (() -> Unit)? = null

    /** Что пробовали и почему не вышло (для понятного сообщения об ошибке). */
    val trace = ArrayList<String>()

    private val preferred = listOf(
        "com.spotify.music", "com.google.android.apps.youtube.music", "ru.yandex.music",
        "com.apple.android.music", "deezer.android.app", "com.soundcloud.android", "com.amazon.mp3",
        "com.uma.musicvk", "com.zvooq.openplay", "ru.mts.music.android"
    )
    private val aliases = listOf(
        listOf("youtube music", "ютуб музык", "ютьюб музык", "ютубе музык") to "com.google.android.apps.youtube.music",
        listOf("spotify", "спотифай", "спотик") to "com.spotify.music",
        listOf("яндекс музык", "yandex music") to "ru.yandex.music",
        listOf("apple music", "эппл музык") to "com.apple.android.music",
        listOf("deezer", "дизер") to "deezer.android.app",
        listOf("soundcloud", "саундклауд") to "com.soundcloud.android",
        listOf("ютубе", "ютуб", "ютьюбе", "ютьюб", "youtube") to YOUTUBE
    )

    fun appHint(l: String): Pair<String?, String> {
        for ((names, pkg) in aliases) {
            val hit = names.firstOrNull { l.contains(it) } ?: continue
            val cleaned = l.replace(Regex("\\s*(?:в|на|через|in|on|with|using)?\\s*" + Regex.escape(hit) + "\\p{L}*"), "").trim()
            return pkg to cleaned
        }
        return null to l
    }

    private fun am(ctx: Context) = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun isPlaying(ctx: Context) = am(ctx).isMusicActive

    fun key(ctx: Context, code: Int) {
        val t = SystemClock.uptimeMillis()
        val a = am(ctx)
        a.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        a.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
    }

    fun pause(ctx: Context): Boolean {
        if (InApp.active) return InApp.pause()
        val was = isPlaying(ctx); key(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE); return was
    }
    fun resume(ctx: Context) { if (!InApp.resume()) key(ctx, KeyEvent.KEYCODE_MEDIA_PLAY) }
    fun next(ctx: Context) { if (!InApp.next(ctx)) key(ctx, KeyEvent.KEYCODE_MEDIA_NEXT) }
    fun previous(ctx: Context) { if (!InApp.previous(ctx)) key(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS) }

    /** Ждём, пока звук пойдёт (до ms миллисекунд). */
    private suspend fun waitPlaying(ctx: Context, ms: Long): Boolean {
        var t = 0L
        while (t < ms) {
            if (isPlaying(ctx)) return true
            delay(250); t += 250
        }
        return isPlaying(ctx)
    }

    private fun pick(ctx: Context, hint: String?): String? {
        val pm = ctx.packageManager
        val h = pm.queryIntentActivities(Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH), 0).map { it.activityInfo.packageName }
        val s = pm.queryIntentServices(Intent("android.media.browse.MediaBrowserService"), 0).map { it.serviceInfo.packageName }
        val pool = (h + s).distinct().filter { it != "com.google.android.googlequicksearchbox" && it != ctx.packageName }
        if (hint != null && hint in pool) return hint
        return preferred.firstOrNull { it in pool } ?: h.firstOrNull { it != ctx.packageName } ?: pool.firstOrNull()
    }

    private fun label(ctx: Context, pkg: String) = try {
        ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) { pkg }

    /** Запуск экрана из активного окна Siri (HyperOS пропускает), иначе из контекста приложения. */
    private fun launch(ctx: Context, i: Intent): Boolean = try {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        (Foreground.get() ?: ctx).startActivity(i); true
    } catch (e: Exception) { false }

    private fun browserPlay(ctx: Context, pkg: String, query: String) {
        val svc = ctx.packageManager.queryIntentServices(Intent("android.media.browse.MediaBrowserService").setPackage(pkg), 0).firstOrNull() ?: return
        var browser: MediaBrowser? = null
        browser = MediaBrowser(ctx, ComponentName(pkg, svc.serviceInfo.name), object : MediaBrowser.ConnectionCallback() {
            override fun onConnected() {
                try {
                    val b = browser ?: return
                    val c = MediaController(ctx, b.sessionToken)
                    if (query.isBlank()) c.transportControls.play() else c.transportControls.playFromSearch(query, Bundle())
                } catch (_: Exception) {}
                Handler(Looper.getMainLooper()).postDelayed({ try { browser?.disconnect() } catch (_: Exception) {} }, 4000)
            }
        }, null)
        browser?.connect()
    }

    /** id первого ролика по запросу (страница поиска YouTube, без ключей). null — если YouTube недоступен. */
    private suspend fun youtubeId(query: String): String? = withContext(Dispatchers.IO) {
        try {
            val url = URL("https://www.youtube.com/results?search_query=" + URLEncoder.encode(query, "UTF-8") + "&sp=EgIQAQ%253D%253D")
            val c = url.openConnection() as HttpURLConnection
            c.connectTimeout = 4000
            c.readTimeout = 5000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
            c.setRequestProperty("Accept-Language", "ru,en;q=0.8")
            c.setRequestProperty("Cookie", "CONSENT=YES+1; SOCS=CAI")
            val html = try { c.inputStream.bufferedReader().use { it.readText() } } finally { c.disconnect() }
            Regex("\"videoRenderer\":\\{\"videoId\":\"([A-Za-z0-9_-]{11})\"").find(html)?.groupValues?.get(1)
                ?: Regex("\"videoId\":\"([A-Za-z0-9_-]{11})\"").find(html)?.groupValues?.get(1)
        } catch (e: Exception) { null }
    }

    private suspend fun playOnYoutube(ctx: Context, query: String): Played? {
        val id = youtubeId(query)
        if (id == null) { trace.add("YouTube: нет доступа (нужен VPN)"); return null }
        val uri = Uri.parse("https://www.youtube.com/watch?v=$id")
        val inApp = launch(ctx, Intent(Intent.ACTION_VIEW, uri).setPackage(YOUTUBE))
        val opened = inApp || launch(ctx, Intent(Intent.ACTION_VIEW, uri))
        if (!opened) { trace.add("YouTube: не удалось открыть"); return null }
        return Played(if (inApp) "YouTube" else "браузере", waitPlaying(ctx, 5000))
    }

    /** Собственный плеер + каталог Audius. */
    private suspend fun playInApp(ctx: Context, query: String): Played? {
        val tracks = InApp.search(query)
        if (tracks.isEmpty()) { trace.add("Audius: ничего не нашлось или нет сети"); return null }
        val t = InApp.start(ctx, tracks)
        if (t == null) { trace.add("Audius: трек не загрузился"); return null }
        return Played("Audius", true, t.label)
    }

    /** null — не удалось включить ничем; что пробовали, лежит в trace. */
    suspend fun play(ctx: Context, query: String, hintPkg: String?): Played? {
        trace.clear()
        InApp.stop()
        // Сначала глушим собственный звук Siri, иначе isMusicActive будет true из-за него
        try { silenceOwnSounds?.invoke() } catch (_: Exception) {}
        delay(300)
        // Если уже что-то играет, ставим на паузу: так проверка «заиграло» честная
        if (isPlaying(ctx)) { key(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE); delay(500) }

        // Пользователь прямо сказал «в ютубе»
        if (hintPkg == YOUTUBE) {
            if (query.isBlank()) return null
            return playOnYoutube(ctx, query) ?: playInApp(ctx, query)
        }

        // Только стриминговые сервисы или тот, которого назвал пользователь: локальные плееры (Mi Music) ищут лишь файлы
        // на телефоне и могут включить случайную песню вместо запрошенной.
        val pkg = pick(ctx, hintPkg)?.takeIf { it in preferred || it == hintPkg }
        if (pkg != null) {
            val name = label(ctx, pkg)
            withContext(Dispatchers.Main) { try { browserPlay(ctx, pkg, query) } catch (_: Exception) {} }
            if (waitPlaying(ctx, 3000)) return Played(name, true)

            // Intent с открытием экрана приложения: только для известных стриминговых сервисов.
            // Неизвестные (например, локальный плеер Xiaomi) искали бы только файлы на телефоне.
            if (pkg in preferred) {
                launch(
                    ctx,
                    Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(pkg)
                        .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                        .putExtra(SearchManager.QUERY, query)
                )
                if (waitPlaying(ctx, 3500)) return Played(name, true)
                if (query.isBlank()) { resume(ctx); if (waitPlaying(ctx, 1500)) return Played(name, true) }
            }
            trace.add("$name: не нашла трек")
        }

        if (query.isBlank()) return null
        return playOnYoutube(ctx, query) ?: playInApp(ctx, query)
    }
}
