package app.koma.reader.sources

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.model.MangaSource as ParserSource
import org.koitharu.kotatsu.parsers.util.await
import java.io.IOException
import java.net.IDN
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class VerificationRequired(val url: String, message: String = "Источник требует проверки в браузере") :
    IOException(message)

internal const val KOMA_AGENT = "Koma/1.0 (app.koma.reader)"

// WebView is the single owner of cookie expiry, host, path, Secure and HttpOnly attributes.
// Cookies received through the HTTP client go straight back to the same app-private store.
class PersistentCookieJar(private val manager: CookieManager) : CookieJar {
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        cookies.filter { url.host == it.domain || (!it.hostOnly && url.host.endsWith(".${it.domain}")) }.forEach {
            manager.setCookie(url.toString(), it.toString())
        }
        manager.flush()
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> =
        manager.getCookie(url.toString()).orEmpty().split(';').mapNotNull { pair ->
            Cookie.parse(url, pair.trim())
        }
}

fun createHttpClient(
    context: Context,
    userAgent: String = KOMA_AGENT,
    headers: Map<String, String> = emptyMap()
): OkHttpClient = onlineClient(userAgent, headers, WebSettings.getDefaultUserAgent(context))
    .cookieJar(PersistentCookieJar(CookieManager.getInstance()))
    .build()

internal fun onlineClient(
    userAgent: String, headers: Map<String, String> = emptyMap(), browserUserAgent: String = userAgent
): OkHttpClient.Builder {
    val registry = ParserHeaders(userAgent, headers, browserUserAgent)
    return OkHttpClient.Builder()
        .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = 3 })
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .addInterceptor(registry)
        .addInterceptor { chain ->
            val parser = registry.parser(chain.request())
            if (parser == null) return@addInterceptor chain.proceed(chain.request())
            try {
                parser.intercept(chain)
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("Не удалось выполнить запрос к ${parser.source.title}", e)
            }
        }
        .addInterceptor { chain ->
            val request = chain.request()
            val parser = registry.parser(request)
            if (parser == null && request.tag(SiteRequest::class.java) == null) {
                return@addInterceptor chain.proceed(request)
            }
            // Kotatsu's wrapper adds API headers in parser.intercept. Never send a
            // publisher's credentials to a separate image host.
            val safe = if (parser == null || request.url.belongsTo(parser.domain)) request else {
                request.newBuilder().removeHeader("Authorization").removeHeader("Cookie").build()
            }
            val response = chain.withReadTimeout(25, TimeUnit.SECONDS).proceed(safe)
            if (response.code == 403 || response.code == 503) {
                response.close()
                throw VerificationRequired(response.request.url.toString())
            }
            if (response.code == 401 && parser != null) {
                response.close()
                throw VerificationRequired(parser.authorizationProvider?.authUrl ?: "https://${parser.domain}/")
            }
            if (parser?.source?.name == "REMANGA" && response.isSuccessful) registry.remanga.read(response)
            response
        }
}

internal object SiteRequest

private fun HttpUrl.belongsTo(domain: String): Boolean {
    val ascii = IDN.toASCII(domain)
    return host == ascii || host.endsWith(".$ascii")
}

internal class ParserHeaders(
    private val nativeAgent: String, private val headers: Map<String, String>, val browserUserAgent: String
) : Interceptor {
    val parsers = ConcurrentHashMap<String, MangaParser>()
    val remanga = ReMangaMetadata()
    fun parser(request: Request): MangaParser? =
        request.tag(ParserSource::class.java)?.let { parsers[it.name] }

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val request = original.newBuilder()
        val parser = parser(original)
        if (parser != null) {
            // Some sources store absolute links or build a fixed API subdomain.
            val default = parser.configKeyDomain.defaultValue
            val url = original.url
            if (parser.domain != default && url.belongsTo(default) && !url.belongsTo(parser.domain)) {
                val prefix = url.host.removeSuffix(IDN.toASCII(default))
                request.url(url.newBuilder().host(prefix + parser.domain).build())
                request.removeHeader("Authorization").removeHeader("Cookie")
            }
        } else if (original.header("User-Agent") == null) {
            // Native API calls and Coil are not WebView navigation.
            request.header("User-Agent", nativeAgent)
        }
        headers.forEach { (key, value) ->
            if (key.lowercase() in setOf("accept", "accept-language", "cache-control") && original.header(key) == null) {
                request.header(key, value)
            }
        }
        return chain.proceed(request.build())
    }
}

internal suspend fun <T> OkHttpClient.fetch(request: Request, consume: (Response) -> T): T =
    withContext(Dispatchers.IO) {
        val tagged = request.newBuilder().tag(SiteRequest::class.java, SiteRequest).build()
        newCall(tagged).await().use {
            if (!it.isSuccessful) throw IOException("${it.request.url.host} · HTTP ${it.code}")
            consume(it)
        }
    }


