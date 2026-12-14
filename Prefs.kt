package com.apple.siri.clean

import android.content.Context

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("siri", Context.MODE_PRIVATE)
    fun provider(c: Context): String = sp(c).getString("provider", "gemini") ?: "gemini"

    /** Ключ хранится отдельно для каждого провайдера. Старый общий ключ подхватывается для текущего провайдера. */
    fun keyFor(c: Context, provider: String): String {
        val own = sp(c).getString("key_$provider", null)
        if (own != null) return own
        return if (provider == provider(c)) sp(c).getString("key", "") ?: "" else ""
    }

    fun key(c: Context): String = keyFor(c, provider(c))
    /** Модель хранится отдельно для каждого провайдера (старое значение OpenRouter подхватывается само). */
    fun modelFor(c: Context, provider: String): String =
        sp(c).getString("model_$provider", "")?.trim().orEmpty()

    fun model(c: Context): String = modelFor(c, provider(c))

    /** Ключ без пробелов, переводов строк и кавычек (часто лишнее попадает при вставке). */
    fun cleanKey(key: String): String = key.filter { !it.isWhitespace() }.trim('"', '\'', '`')

    /** Идентификатор модели: без пробелов, кавычек и префикса «models/» (так его отдаёт список моделей Google). */
    fun cleanModel(model: String): String =
        model.filter { !it.isWhitespace() }.trim('"', '\'', '`').removePrefix("models/")

    /** Выбор провайдера применяется сразу (раньше без «Save» оставался прежний). */
    fun setProvider(c: Context, provider: String) {
        sp(c).edit().putString("provider", provider).apply()
    }

    fun save(c: Context, provider: String, key: String) {
        sp(c).edit().putString("provider", provider).putString("key_$provider", cleanKey(key)).apply()
    }

    fun saveModel(c: Context, provider: String, model: String) {
        sp(c).edit().putString("model_$provider", cleanModel(model)).apply()
    }

    /** Свои модели, добавленные пользователем (по провайдеру). */
    fun customModels(c: Context, provider: String): List<String> =
        (sp(c).getString("custom_models_$provider", "") ?: "").split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    /** Встроенные модели + свои, без повторов. */
    fun modelsFor(c: Context, provider: String): List<String> =
        (AiClient.defaults(provider) + customModels(c, provider)).distinct()

    /** Добавляет свою модель в список. Возвращает очищенный id или null, если строка пустая. */
    fun addModel(c: Context, provider: String, model: String): String? {
        val m = cleanModel(model)
        if (m.isEmpty()) return null
        if (m !in modelsFor(c, provider)) {
            val all = customModels(c, provider) + m
            sp(c).edit().putString("custom_models_$provider", all.joinToString("\n")).apply()
        }
        return m
    }

    /** Удаляет только свою модель; встроенные не трогаем. */
    fun removeModel(c: Context, provider: String, model: String) {
        val all = customModels(c, provider).filter { it != model }
        sp(c).edit().putString("custom_models_$provider", all.joinToString("\n")).apply()
        if (modelFor(c, provider) == model) saveModel(c, provider, "")
    }

    fun speak(c: Context): Boolean = sp(c).getBoolean("speak", true)
    fun setSpeak(c: Context, on: Boolean) { sp(c).edit().putBoolean("speak", on).apply() }

    /** «Привет, Сири»: фоновое прослушивание. */
    fun hotword(c: Context): Boolean = sp(c).getBoolean("hotword", false)
    fun setHotword(c: Context, on: Boolean) { sp(c).edit().putBoolean("hotword", on).apply() }
}
