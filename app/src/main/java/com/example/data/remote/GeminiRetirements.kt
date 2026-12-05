package com.example.data.remote

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Announced shutdowns and superseded routing IDs from Google's Gemini lifecycle table. */
internal object GeminiRetirements {
    // Offline snapshot of the official schedule, 2026-11-29.
    private val shipped = setOf(
        "gemini-2.0-flash",
        "gemini-2.0-flash-001",
        "gemini-2.0-flash-lite",
        "gemini-2.0-flash-lite-001",
        "gemini-2.0-flash-lite-preview",
        "gemini-2.0-flash-lite-preview-02-05",
        "gemini-2.0-flash-live-001",
        "gemini-2.0-flash-preview-image-generation",
        "gemini-2.5-computer-use-preview-10-2025",
        "gemini-2.5-flash",
        "gemini-2.5-flash-image",
        "gemini-2.5-flash-image-preview",
        "gemini-2.5-flash-lite-preview-09-2025",
        "gemini-2.5-flash-native-audio-preview-12-2025",
        "gemini-2.5-flash-preview-05-20",
        "gemini-2.5-flash-preview-09-2025",
        "gemini-2.5-flash-preview-tts",
        "gemini-2.5-pro",
        "gemini-2.5-pro-preview-03-25",
        "gemini-2.5-pro-preview-05-06",
        "gemini-2.5-pro-preview-06-05",
        "gemini-2.5-pro-preview-tts",
        "gemini-3-pro-image-preview",
        "gemini-3-pro-preview",
        "gemini-3.1-flash-image-preview",
        "gemini-3.1-flash-lite",
        "gemini-3.1-flash-lite-preview",
        "gemini-3.1-flash-tts-preview",
        "gemini-3.5-flash",
        "gemini-3.7-flash",
        "gemini-embedding-001",
        "gemini-embedding-2-preview",
        "gemini-embedding-exp",
        "gemini-embedding-exp-03-07",
        "gemini-live-2.5-flash-preview",
        "gemini-omni-1.1-flash",
        "gemini-omni-flash-preview",
        "gemini-robotics-er-1.5-preview",
        "gemini-robotics-er-1.6-preview",
    )
    @Volatile private var announced: Set<String> = shipped
    private val client by lazy { OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build() }
    private const val SOURCE = "https://aistudio.google.com/docs/deprecations"
    private const val DAY = 86_400_000L

    private val versionSuffix = Regex("-(?:[0-9]{3}|latest)$")
    fun excludes(id: String): Boolean = id in announced || id.replace(versionSuffix, "") in announced

    private val initialFree = setOf("gemini-4-hydrogen", "gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-transcribe-live", "gemini-3.5-transcribe", "gemini-3.5-flash-lite", "gemini-3.5-live-translate-preview", "gemini-3.1-flash-lite", "gemini-3.8-flash-tts", "gemini-3.8-flash-lite-tts", "gemini-3.1-flash-tts-preview", "gemini-3-flash-preview", "gemini-2.5-pro", "gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-2.5-flash-preview-tts", "gemini-robotics-er-2", "gemini-robotics-er-2-streaming")
    @Volatile private var freeIds = initialFree
    fun hasFreeTier(id: String) = id in freeIds

    private fun updatePricing(context: Context) {
        val prefs = context.getSharedPreferences("gemini_lifecycle", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("pricingChecked", 0) in 0 until DAY) return
        val request = Request.Builder().url("https://aistudio.google.com/docs/pricing")
            .header("Accept", "text/markdown").build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return
                val sections = response.body?.string().orEmpty().split(Regex("(?m)^## ")).drop(1)
                if (sections.none { "Free Tier" in it && "Paid Tier" in it }) return
                val eligible = sections.mapNotNull { section ->
                    val standard = section.substringAfter("tab title=\"Standard\"", "").substringBefore("{% /tab")
                    val free = listOf("Input", "Output").all { label ->
                        Regex("""\* $label price[^\n]*\n\s*\* Free of charge""").containsMatchIn(standard)
                    }
                    if (free) Regex("""id="(gemini-[^"]+)"""").find(section.lineSequence().first())?.groupValues?.get(1) else null
                }.toSet()
                freeIds = eligible
                prefs.edit().putStringSet("freeIds", eligible).putLong("pricingChecked", now).apply()
            }
        } catch (_: IOException) { /* Keep the last pricing snapshot. */ }
    }

    fun restore(context: Context) {
        val prefs = context.getSharedPreferences("gemini_lifecycle", Context.MODE_PRIVATE)
        freeIds = prefs.getStringSet("freeIds", null) ?: initialFree
        announced = prefs.getStringSet("announced", null) ?: shipped
    }

    @Synchronized fun refresh(context: Context) {
        updatePricing(context)
        val prefs = context.getSharedPreferences("gemini_lifecycle", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("checked", 0) in 0 until DAY) return
        val request = Request.Builder().url(SOURCE).header("Accept", "text/markdown").build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return
                val ids = parse(response.body?.string().orEmpty()) ?: return
                announced = ids
                prefs.edit().putStringSet("announced", ids).putLong("checked", now).apply()
            }
        } catch (_: IOException) { /* Keep the last verified schedule on a network failure. */ }
    }

    internal fun parse(markdown: String): Set<String>? {
        if ("Shutdown date" !in markdown || "No shutdown date announced" !in markdown) return null
        val row = Regex("""---\s*\n\s*\* `(gemini-[^`]+)`[^\n]*\n\s*\* [^\n]+\n\s*\* ([^\n]+)""")
        val matches = row.findAll(markdown).toList()
        if (matches.none { it.groupValues[2].trim() == "No shutdown date announced" } ||
            matches.none { it.groupValues[2].trim() != "No shutdown date announced" }) return null
        return matches.filter { it.groupValues[2].trim() != "No shutdown date announced" }
            .map { it.groupValues[1] }.toSet()
    }
}
