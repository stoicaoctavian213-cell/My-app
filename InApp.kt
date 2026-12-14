package com.apple.siri.clean

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.PowerManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class Track(val id: String, val title: String, val artist: String) {
    val label: String get() = if (artist.isBlank()) title else "$title — $artist"
}

/**
 * Собственный плеер Siri: ищет трек в бесплатном каталоге Audius (полные треки, ключ не нужен, работает без VPN)
 * и играет его через MediaPlayer. Нужен, когда нет музыкального приложения, которое умеет искать по голосу.
 * Каталог Audius независимый: популярных коммерческих треков там может не быть, тогда играет ближайшее найденное.
 */
object InApp {
    private const val HOST = "https://discoveryprovider.audius.co"
    private const val APP = "SiriClean"

    private var player: MediaPlayer? = null
    private var queue: List<Track> = emptyList()
    private var index = 0
    private var focusReq: AudioFocusRequest? = null
    private var pausedByFocus = false   // поставили на паузу из-за временной потери фокуса (звонок, речь Siri): вернём звук сами
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var appCtx: Context? = null

    var current: Track? = null
        private set

    // ---------- поиск ----------

    private val genres = mapOf(
        "фонк" to "phonk", "фонка" to "phonk", "рэп" to "rap", "реп" to "rap", "рок" to "rock", "поп" to "pop",
        "лофи" to "lofi", "лоуфай" to "lofi", "джаз" to "jazz", "метал" to "metal", "техно" to "techno",
        "хаус" to "house", "транс" to "trance", "дабстеп" to "dubstep", "электроника" to "electronic",
        "классика" to "classical", "регги" to "reggae", "блюз" to "blues", "трэп" to "trap", "дрилл" to "drill",
        "хип-хоп" to "hip hop", "хипхоп" to "hip hop", "эмбиент" to "ambient"
    )

    private val letters = mapOf(
        'а' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'д' to "d", 'е' to "e", 'ё' to "yo", 'ж' to "zh",
        'з' to "z", 'и' to "i", 'й' to "y", 'к' to "k", 'л' to "l", 'м' to "m", 'н' to "n", 'о' to "o",
        'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t", 'у' to "u", 'ф' to "f", 'х' to "h", 'ц' to "ts",
        'ч' to "ch", 'ш' to "sh", 'щ' to "sch", 'ъ' to "", 'ы' to "y", 'ь' to "", 'э' to "e", 'ю' to "yu", 'я' to "ya"
    )

    private fun translit(word: String): String = buildString {
        for (ch in word) append(letters[ch] ?: ch.toString())
    }

    /** Варианты запроса: исходный, латиницей, без жанров, только жанры (в Audius названия в основном латиницей). */
    private fun variants(query: String): List<String> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val full = words.joinToString(" ") { genres[it] ?: translit(it) }
        val noGenre = words.filter { it !in genres }.joinToString(" ") { translit(it) }
        val onlyGenre = words.mapNotNull { genres[it] }.joinToString(" ")
        return listOf(query, full, noGenre, onlyGenre).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    private fun httpGet(url: String): String? = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5000
        c.readTimeout = 7000
        c.setRequestProperty("Accept", "application/json")
        try {
            if (c.responseCode in 200..299) c.inputStream.bufferedReader().use { it.readText() } else null
        } finally { c.disconnect() }
    } catch (e: Exception) { null }

    suspend fun search(query: String): List<Track> = withContext(Dispatchers.IO) {
        for (v in variants(query)) {
            val body = httpGet("$HOST/v1/tracks/search?limit=10&app_name=$APP&query=" + URLEncoder.encode(v, "UTF-8")) ?: continue
            val arr = (try { JSONObject(body).optJSONArray("data") } catch (e: Exception) { null }) ?: continue
            val out = ArrayList<Track>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.has("is_streamable") && !o.optBoolean("is_streamable", true)) continue
                val id = o.optString("id")
                if (id.isBlank()) continue
                out.add(Track(id, o.optString("title"), o.optJSONObject("user")?.optString("name") ?: ""))
            }
            if (out.isNotEmpty()) return@withContext out
        }
        emptyList<Track>()
    }

    private fun streamUrl(t: Track): String {
        val direct = "$HOST/v1/tracks/${t.id}/stream?app_name=$APP"
        val body = httpGet("$direct&no_redirect=true") ?: return direct
        return try { JSONObject(body).optString("data").ifBlank { direct } } catch (e: Exception) { direct }
    }

    // ---------- воспроизведение ----------

    val active: Boolean get() = player != null

    fun isPlaying(): Boolean = try { player?.isPlaying == true } catch (e: Exception) { false }

    /** Ставит очередь и играет первый трек, который удалось загрузить. Возвращает его или null. */
    suspend fun start(ctx: Context, tracks: List<Track>): Track? {
        queue = tracks
        index = 0
        return playFrom(ctx.applicationContext, 0)
    }

    private suspend fun playFrom(ctx: Context, from: Int): Track? {
        var i = from
        while (i in queue.indices) {
            val t = queue[i]
            val url = withContext(Dispatchers.IO) { streamUrl(t) }
            if (prepare(ctx, url)) { index = i; current = t; return t }
            i++
        }
        return null
    }

    private suspend fun prepare(ctx: Context, url: String): Boolean = withContext(Dispatchers.Main) {
        release()
        val done = CompletableDeferred<Boolean>()
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(attrs())
            mp.setWakeMode(ctx, PowerManager.PARTIAL_WAKE_LOCK)
            // start() внутри слушателя: музыка пойдёт, даже если окно Siri к этому моменту закрылось
            mp.setOnPreparedListener { requestFocus(ctx); it.start(); done.complete(true) }
            mp.setOnErrorListener { _, _, _ -> done.complete(false); true }
            mp.setOnCompletionListener { onEnded(ctx) }
            mp.setDataSource(url)
            mp.prepareAsync()
        } catch (e: Exception) {
            try { mp.release() } catch (_: Exception) {}
            return@withContext false
        }
        player = mp
        val ok = withTimeoutOrNull(12000L) { done.await() } ?: false
        if (!ok && player === mp) release()
        ok
    }

    private fun abandonFocus() {
        val req = focusReq ?: return
        focusReq = null
        try {
            val am = appCtx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.abandonAudioFocusRequest(req)
        } catch (_: Exception) {}
    }

    private fun attrs() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private fun requestFocus(ctx: Context) {
        appCtx = ctx.applicationContext
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs())
                .setOnAudioFocusChangeListener { change ->
                    when (change) {
                        AudioManager.AUDIOFOCUS_LOSS -> { pausedByFocus = false; pause() }
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { if (pause()) pausedByFocus = true }
                        AudioManager.AUDIOFOCUS_GAIN -> if (pausedByFocus) { pausedByFocus = false; resume() }
                        else -> Unit
                    }
                }
                .build()
            focusReq = req
            am.requestAudioFocus(req)
        } catch (_: Exception) {}
    }

    private fun onEnded(ctx: Context) {
        scope.launch {
            if (index + 1 in queue.indices) playFrom(ctx, index + 1) else release()
        }
    }

    private fun release() {
        val p = player
        player = null
        current = null
        pausedByFocus = false
        abandonFocus()
        try { p?.stop() } catch (_: Exception) {}
        try { p?.release() } catch (_: Exception) {}
    }

    // ---------- управление ----------

    /** true, если играло и поставили на паузу. */
    fun pause(): Boolean {
        val p = player ?: return false
        return try { if (p.isPlaying) { p.pause(); true } else false } catch (e: Exception) { false }
    }

    fun resume(): Boolean {
        val p = player ?: return false
        return try { if (!p.isPlaying) p.start(); true } catch (e: Exception) { false }
    }

    fun next(ctx: Context): Boolean {
        if (player == null || index + 1 !in queue.indices) return false
        scope.launch { playFrom(ctx.applicationContext, index + 1) }
        return true
    }

    fun previous(ctx: Context): Boolean {
        if (player == null || index - 1 !in queue.indices) return false
        scope.launch { playFrom(ctx.applicationContext, index - 1) }
        return true
    }

    fun stop() {
        release()
        queue = emptyList()
    }
}
