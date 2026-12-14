package com.apple.siri.clean

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object AiClient {
    /** ask() при сбое сети или ключа возвращает текст-извинение; так его отличают от настоящего ответа. */
    fun isFailure(r: String?): Boolean = r != null && r.startsWith("Sorry, I couldn't reach the service")

    suspend fun ask(ctx: Context, prompt: String, system: String, imageB64: String? = null): String? =
        withContext(Dispatchers.IO) {
            val key = Prefs.key(ctx)
            if (key.isBlank()) return@withContext null
            try {
                val r = call(Prefs.provider(ctx), key, Prefs.model(ctx), prompt, system, imageB64)
                // пустой ответ тоже сбой: иначе в окне Siri показывалась бы пустая строка
                if (r.isBlank()) "Sorry, I couldn't reach the service. The model returned an empty answer, please try again." else r
            } catch (e: Exception) {
                "Sorry, I couldn't reach the service. ${e.message ?: ""}".trim()
            }
        }

    class HttpErr(val code: Int, detail: String) : Exception("HTTP $code" + if (detail.isBlank()) "" else ": $detail")

    private fun call(provider: String, key: String, model: String, prompt: String, system: String, img: String?, strict: Boolean = false): String =
        when (provider) {
            "openai" -> chat("https://api.openai.com/v1/chat/completions", key, model.ifBlank { OPENAI_DEFAULT_MODEL }, prompt, system, img, emptyMap())
            "groq" -> groq(key, model, prompt, system, img)
            "openrouter" -> chat(
                "https://openrouter.ai/api/v1/chat/completions", key, model.ifBlank { "openrouter/auto" }, prompt, system, img,
                mapOf("HTTP-Referer" to "https://localhost", "X-Title" to "Siri")
            )
            else -> gemini(key, model, prompt, system, img, strict)
        }

    /** Проверка ключа из настроек: короткий запрос и понятный результат. */
    suspend fun test(provider: String, key: String, model: String): String = withContext(Dispatchers.IO) {
        val k = Prefs.cleanKey(key)
        if (k.isBlank()) return@withContext "Enter a key first."
        try {
            lastUsedModel = ""
            val r = call(provider, k, Prefs.cleanModel(model), "Reply with the single word OK.", "You are a connection test.", null, strict = true)
            "Key works ✓ " + (if (lastUsedModel.isNotBlank()) "[$lastUsedModel] " else "") + r.take(30)
        } catch (e: Exception) {
            val code = (e as? HttpErr)?.code
            when (code) {
                503, 429, 500, 504 -> "Failed: ${e.message}. Серверы Google перегружены или лимит запросов исчерпан — ключ принят. Подожди минуту и нажми Test ещё раз, либо выбери другую модель."
                401, 403 -> "Failed: ${e.message}. Ключ не принят: проверь, что он от Google AI Studio и без лишних символов."
                404 -> "Failed: ${e.message}. Такой модели нет (проверь id в списке Model)."
                else -> "Failed: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private fun post(url: String, body: JSONObject, headers: Map<String, String>): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 8000
        c.readTimeout = 20000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) {
            val detail = try {
                val j = JSONObject(text)
                val err = j.opt("error")
                (if (err is JSONObject) err.optString("message") else j.optString("message")).take(140)
            } catch (_: Exception) { "" }
            throw HttpErr(code, detail)
        }
        return text
    }

    /** Какая модель Gemini реально ответила (для проверки ключа). */
    @Volatile var lastUsedModel: String = ""

    const val OPENAI_DEFAULT_MODEL = "gpt-4o-mini"

    /** Встроенные модели Gemini: новейшая первой, остальные — запасные, если выбранная недоступна. */
    val GEMINI_MODELS = listOf("gemini-4-hydrogen", "gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite")

    /** Встроенные модели каждого провайдера (пользователь добавляет свои поверх этого списка). */
    fun defaults(provider: String): List<String> = when (provider) {
        "gemini" -> GEMINI_MODELS
        "openai" -> listOf(OPENAI_DEFAULT_MODEL)
        "groq" -> listOf(GROQ_DEFAULT_MODEL)
        else -> listOf("openrouter/auto")
    }

    /**
     * Gemini. Если модель выбрана, пробуем её первой, затем встроенные запасные
     * (404 — модель закрыта или id неверный, 429/5xx — перегрузка). При strict (проверка ключа)
     * пробуем только выбранную модель, чтобы ошибка не пряталась за запасной.
     */
    private fun gemini(key: String, model: String, prompt: String, system: String, img: String?, strict: Boolean): String {
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (img != null) parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", img)))
        val baseBody = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
        val chosen = Prefs.cleanModel(model)
        val models = if (strict && chosen.isNotEmpty()) listOf(chosen)
                     else (listOf(chosen).filter { it.isNotEmpty() } + GEMINI_MODELS).distinct()
        var last: Exception? = null
        val started = System.currentTimeMillis()
        val overload = setOf(429, 500, 503, 504)
        for (m in models) {
            if (System.currentTimeMillis() - started > 40000) break
            var attempt = 0
            while (true) {
                try {
                    val url = "https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent"
                    val headers = mapOf("x-goog-api-key" to key)
                    val raw = if (m.startsWith("gemini-4-hydrogen")) {
                        // Hydrogen по умолчанию думает на уровне HIGH — для голосового ассистента это долго, ставим LOW.
                        // Если API не примет параметр (HTTP 400), повторяем без него.
                        val withThinking = JSONObject(baseBody.toString()).put(
                            "generationConfig",
                            JSONObject().put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
                        )
                        try { post(url, withThinking, headers) }
                        catch (e: HttpErr) { if (e.code == 400) post(url, baseBody, headers) else throw e }
                    } else post(url, baseBody, headers)
                    val r = JSONObject(raw)
                    val cands = r.optJSONArray("candidates")
                    if (cands == null || cands.length() == 0) {
                        // ответ заблокирован фильтром безопасности или пуст
                        val why = r.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
                        lastUsedModel = m
                        return if (why.isNotBlank()) "I can't help with that request ($why)." else ""
                    }
                    val ps = cands.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts")
                        ?: run { lastUsedModel = m; return "" }
                    val sb = StringBuilder()
                    for (i in 0 until ps.length()) {
                        val o = ps.getJSONObject(i)
                        if (o.has("text") && !o.optBoolean("thought", false)) sb.append(o.getString("text"))
                    }
                    lastUsedModel = m
                    return sb.toString().trim()
                } catch (e: Exception) {
                    last = e
                    val code = (e as? HttpErr)?.code
                    // 503/429/5xx — перегрузка на стороне Google: один раз повторяем ту же модель через пару секунд
                    if (code in overload && attempt < 1 && System.currentTimeMillis() - started < 30000) {
                        attempt++
                        Thread.sleep(2000)
                        continue
                    }
                    // 404 — модель закрыта или id неверный; перегрузка после повтора — идём к следующей модели
                    if (code == 404 || code in overload) { Thread.sleep(300); break }
                    throw e
                }
            }
        }
        throw last ?: Exception("No model")
    }

    /** Groq: OpenAI-совместимый API. Модель берём из настроек, по умолчанию llama-3.3-70b-versatile. */
    private fun groq(key: String, model: String, prompt: String, system: String, img: String?): String {
        val m = model.ifBlank { GROQ_DEFAULT_MODEL }
        // Картинки понимают только мультимодальные модели (Llama 4 Scout/Maverick); у остальных запрос с картинкой даёт ошибку 400
        val vision = m.contains("scout", true) || m.contains("maverick", true) || m.contains("vision", true)
        return chat("https://api.groq.com/openai/v1/chat/completions", key, m, prompt, system, if (vision) img else null, emptyMap())
    }

    const val GROQ_DEFAULT_MODEL = "llama-3.3-70b-versatile"

    /** Общий формат chat/completions: подходит для OpenAI и OpenRouter. */
    private fun chat(url: String, key: String, model: String, prompt: String, system: String, img: String?, extra: Map<String, String>): String {
        val content = JSONArray().put(JSONObject().put("type", "text").put("text", prompt))
        if (img != null) content.put(
            JSONObject().put("type", "image_url")
                .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$img"))
        )
        val body = JSONObject().put("model", model).put(
            "messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", content))
        )
        val r = JSONObject(post(url, body, mapOf("Authorization" to "Bearer $key") + extra))
        val msg = r.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        return if (msg.isNull("content")) "" else msg.optString("content", "").trim()
    }
}
