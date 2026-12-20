package io.github.pbassill.homeward.parent.place

import android.net.Uri
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.core.encoding.HomewardJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

sealed interface WordsResult {
    /** [words] without the leading slashes. */
    data class Words(val words: String) : WordsResult

    /** The key is wrong, has been withdrawn, or is for a plan without this. Do not ask again with it. */
    data object KeyRefused : WordsResult

    /** Too many requests, no connection, or an answer that makes no sense. */
    data object Unavailable : WordsResult
}

/**
 * Asks what3words for the words at a position, with the parent's own key. This tells what3words the
 * position, so it is only used when a parent has entered a key and opened the what3words tab.
 */
class What3Words(private val server: HttpUrl = "https://api.what3words.com/".toHttpUrl()) {
    @Serializable
    private data class Answer(val words: String? = null)

    private val http by lazy {
        OkHttpClient.Builder().callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS).followRedirects(false).build()
    }

    suspend fun wordsAt(point: Point, key: String): WordsResult {
        if (!isKey(key)) return WordsResult.KeyRefused
        val url = server.newBuilder().addPathSegments("v3/convert-to-3wa")
            .addQueryParameter("coordinates", plain(point)).addQueryParameter("language", "en").build()
        val request = Request.Builder().url(url).header("X-Api-Key", key).build()
        return try {
            runInterruptible(Dispatchers.IO) { http.newCall(request).execute().use { read(it.code, it.body.string()) } }
        } catch (e: IOException) {
            Logs.warn("what3words could not be reached", e)
            WordsResult.Unavailable
        }
    }

    private fun read(status: Int, body: String): WordsResult = when (status) {
        200 -> try {
            HomewardJson.decodeFromString(Answer.serializer(), body).words?.takeIf(address::matches)
                ?.let(WordsResult::Words) ?: WordsResult.Unavailable
        } catch (e: SerializationException) {
            Logs.warn("what3words sent something unreadable", e)
            WordsResult.Unavailable
        }
        401, 402, 403 -> WordsResult.KeyRefused
        else -> WordsResult.Unavailable
    }

    companion object {
        private const val TIMEOUT_SECONDS = 8L
        private val address = Regex("\\p{L}+\\.\\p{L}+\\.\\p{L}+")
        private val key = Regex("[A-Za-z0-9_-]{4,100}")

        fun isKey(text: String): Boolean = key.matches(text)

        /** The public page for a position, for a parent without a key. Opening it shares the position. */
        fun website(point: Point): Uri = Uri.parse("https://what3words.com/${plain(point)}")

        private fun plain(point: Point) = String.format(Locale.ROOT, "%.6f,%.6f", point.lat, point.lon)
    }
}
