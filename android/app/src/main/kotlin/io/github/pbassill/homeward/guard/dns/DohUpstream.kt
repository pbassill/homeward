package io.github.pbassill.homeward.guard.dns

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.core.net.DnsMessage
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** @property addresses used only if the network cannot look up the resolver's own name. TLS still proves who answers. */
class Resolver(val url: HttpUrl, val addresses: List<String>) {
    companion object {
        /** Both leave out adult sites. The first also turns on safe search. */
        val family = listOf(
            Resolver(
                "https://doh.cleanbrowsing.org/doh/family-filter/".toHttpUrl(),
                listOf("185.228.168.168", "185.228.169.168", "2a0d:2a00:1::", "2a0d:2a00:2::"),
            ),
            Resolver(
                "https://family.cloudflare-dns.com/dns-query".toHttpUrl(),
                listOf("1.1.1.3", "1.0.0.3", "2606:4700:4700::1113", "2606:4700:4700::1003"),
            ),
        )
    }
}

/**
 * DNS over HTTPS (RFC 8484) to a family resolver. If the first is slow or fails, asks the next as well and
 * takes the first real answer. A resolver that has just failed is asked last for a while.
 *
 * This uses sockets of our own app, which never go into our own tunnel.
 *
 * @property onHealth told, for each question, whether any resolver answered.
 */
internal class DohUpstream(
    private val resolvers: List<Resolver>,
    private val elapsed: () -> Long,
    private val client: OkHttpClient = client(resolvers),
    private val headStartMillis: Long = 1_500,
    private val onHealth: (Boolean) -> Unit,
) : DnsUpstream {
    private val failedAt = LongArray(resolvers.size) { Long.MIN_VALUE }

    override suspend fun resolve(query: ByteArray): ByteArray? {
        val parsed = DnsMessage.parseQuery(query) ?: return null
        var refusal: ByteArray? = null
        val answer = withTimeoutOrNull(TOTAL_MILLIS) {
            coroutineScope {
                val answers = Channel<ByteArray?>(resolvers.size)
                val waiting = inOrder().toMutableList()
                var asked = 0
                var answered = 0
                var asking = 0
                var usable: ByteArray? = null
                val tasks = ArrayList<Job>()
                while (usable == null && (waiting.isNotEmpty() || answered < asked)) {
                    if (waiting.isNotEmpty()) {
                        val next = waiting.removeAt(0)
                        asking = next
                        asked++
                        tasks += launch { answers.send(askOne(next, query)) }
                    }
                    while (usable == null && answered < asked) {
                        val patience = if (waiting.isEmpty()) TOTAL_MILLIS else headStartMillis
                        val reply = withTimeoutOrNull(patience) { Reply(answers.receive()) }
                        if (reply == null) {
                            rest(asking)
                            break
                        }
                        answered++
                        val bytes = reply.bytes?.takeIf { DnsMessage.isAnswerTo(parsed, it) } ?: continue
                        if (isFinal(bytes)) usable = bytes else refusal = bytes
                    }
                }
                tasks.forEach { it.cancel() }
                usable
            }
        }
        onHealth(answer != null || refusal != null)
        return answer ?: refusal
    }

    private class Reply(val bytes: ByteArray?)

    /** "No such name" is an answer. "I could not find out" is not, if another resolver might. */
    private fun isFinal(answer: ByteArray): Boolean =
        DnsMessage.parseResponse(answer)?.rcode.let { it == DnsMessage.RCODE_OK || it == DnsMessage.RCODE_NXDOMAIN }

    private fun inOrder(): List<Int> = synchronized(failedAt) {
        val now = elapsed()
        resolvers.indices.sortedBy { if (failedAt[it] != Long.MIN_VALUE && now - failedAt[it] < REST_MILLIS) 1 else 0 }
    }

    private fun rest(index: Int) = synchronized(failedAt) { failedAt[index] = elapsed() }

    private suspend fun askOne(index: Int, query: ByteArray): ByteArray? {
        val request = Request.Builder()
            .url(resolvers[index].url)
            .header("Accept", DNS_MESSAGE.toString())
            .post(query.toRequestBody(DNS_MESSAGE))
            .build()
        val answer = client.newCall(request).fetch()
        if (answer == null) rest(index) else synchronized(failedAt) { failedAt[index] = Long.MIN_VALUE }
        return answer
    }

    private suspend fun Call.fetch(): ByteArray? = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!call.isCanceled()) Logs.warn("a DNS resolver did not answer", e)
                continuation.resume(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val body = try {
                    response.use(::read)
                } catch (e: IOException) {
                    Logs.warn("a DNS resolver stopped halfway", e)
                    null
                }
                continuation.resume(body)
            }
        })
    }

    /** A sign-in page on public Wi-Fi answers with a web page, which must not be taken for DNS. */
    private fun read(response: Response): ByteArray? {
        val type: MediaType? = response.body.contentType()
        if (response.code != 200 || type?.type != DNS_MESSAGE.type || type.subtype != DNS_MESSAGE.subtype) return null
        val source = response.body.source()
        if (source.request(MAX_ANSWER_BYTES + 1)) return null
        return source.readByteArray()
    }

    companion object {
        private val DNS_MESSAGE = "application/dns-message".toMediaType()
        private const val MAX_ANSWER_BYTES = 65_535L
        private const val TOTAL_MILLIS = 8_000L
        private const val REST_MILLIS = 60_000L

        fun client(resolvers: List<Resolver>): OkHttpClient = OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = maxRequests })
            .dns(WithSpareAddresses(resolvers.associate { it.url.host to it.addresses }))
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(4, TimeUnit.SECONDS)
            .callTimeout(TOTAL_MILLIS, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}

internal class WithSpareAddresses(private val spare: Map<String, List<String>>, private val system: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> = try {
        system.lookup(hostname)
    } catch (e: UnknownHostException) {
        // These are numbers, so this does not ask any resolver.
        spare[hostname]?.map(InetAddress::getByName) ?: throw e
    }
}
