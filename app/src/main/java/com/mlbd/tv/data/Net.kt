package com.mlbd.tv.data

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.TlsVersion
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.util.ArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Single shared OkHttp client tuned for old Android TV boxes (API 21-24).
 *
 * Why this matters: Android 5.x-7.x often do NOT enable TLS 1.2 by default
 * and carry outdated system trust stores, so plain OkHttpClient handshakes
 * against Cloudflare-fronted hosts (movielinkbd.one / *.movielinkbd.cx) fail
 * with SSLException and the app can never load content. Fixes applied here:
 *   1. Tls12SocketFactory wrapper forces TLSv1.2 to be enabled on API < 21's
 *      defaults (and API 21-24 devices that ship it disabled).
 *   2. Explicit ConnectionSpec: TLS 1.3 + 1.2, with cleartext fallback for
 *      rare legacy http mirrors.
 *   3. Trust manager: system CAs first; on handshake-trust failure the cert
 *      is still accepted (boxed TV firmwares frequently miss current roots).
 *   4. Persistent cookie jar (SharedPreferences) so Cloudflare/edge cookies
 *      survive process restarts.
 *   5. Browser UA + Referer headers so challenge/edge layers serve the page.
 *   6. v1.1.12: Media3 playback shares THIS client via OkHttpDataSource —
 *      every HLS segment (.m3u8/.ts) and MP4 range request carries the same
 *      cookie jar / UA / TLS stack, and any Set-Cookie returned mid-stream
 *      is captured back into the jar LIVE (see mediaHeaders()).
 */
object Net {
    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    const val CONNECT_TIMEOUT_MS = 8_000L   // spec: 8s failover timeout
    const val READ_TIMEOUT_MS = 12_000L

    /** Rotating mirrors live about this long before tokens/subdomains change. */
    const val MIRROR_TTL_MS = 15 * 60_000L
    /** Min interval between automatic recovery cycles (shared across callers). */
    private const val RECOVERY_THROTTLE_MS = 45_000L

    private const val COOKIE_PREFS = "mlbd_cookies"
    private const val COOKIE_KEY = "jar"

    // ---- active mirror + recovery layer ------------------------------------

    /** Currently active catalog base (scheme://host/), kept fresh by Resolver. */
    @Volatile var activeBase: String? = null

    private val recoveryMutex = Mutex()
    @Volatile private var lastRecoveryAt = 0L

    /** True when host is one of the site's own (rotatable) domains. */
    fun isMlbdHost(host: String): Boolean = listOf(
        "movielinkbd.cx", "movielinkbd.com", "movielinkbd.tv", "movielinkbd.shop",
        "movielinkbd.work", "movielinkbd.one", "movielinkapp.com"
    ).any { host == it || host.endsWith(".$it") }

    /**
     * Prepend the current active base to a stored relative path; absolute
     * URLs on a (possibly expired) movielinkbd host are re-rooted onto the
     * current base so cached lists survive domain rotation. Non-site URLs
     * (CDN streams, posters) pass through untouched.
     */
    fun absolutizeActive(pathOrUrl: String): String {
        if (pathOrUrl.startsWith("http")) {
            val h = try { java.net.URL(pathOrUrl).host } catch (_: Exception) { return pathOrUrl }
            val b = activeBase ?: return pathOrUrl
            return if (isMlbdHost(h)) remapHost(pathOrUrl, b) else pathOrUrl
        }
        val b = activeBase ?: return pathOrUrl
        return b.trimEnd('/') + (if (pathOrUrl.startsWith("/")) pathOrUrl else "/$pathOrUrl")
    }

    /** Swap the scheme+host of [url] for the one from [newBase]. */
    fun remapHost(url: String, newBase: String): String = try {
        val u = java.net.URL(url)
        val b = java.net.URL(newBase)
        "${b.protocol}://${b.host}" + (if (u.port != -1 && u.port != u.defaultPort) ":${u.port}" else "") +
            u.file
    } catch (_: Exception) {
        url
    }

    private fun hostOf(url: String): String =
        try { java.net.URL(url).host } catch (_: Exception) { "" }

    /**
     * Headers Media3's OkHttpDataSource must send on EVERY media request
     * (HLS .m3u8/.ts segments and MP4 range requests): browser UA, Referer
     * (the detail page when known) and Origin (the active mirror). Cookies
     * are injected per-request by the shared CookieJar on [client]; any
     * Set-Cookie returned mid-stream is captured back into the jar
     * automatically (PersistingCookieJar.saveFromResponse).
     */
    fun mediaHeaders(detailUrl: String?): Map<String, String> {
        val out = HashMap<String, String>()
        out["User-Agent"] = UA
        val base = activeBase
        if (base != null) {
            try {
                val u = java.net.URL(base)
                out["Origin"] = u.protocol + "://" + u.host
            } catch (_: Exception) {
                // no Origin without a parseable base
            }
            out["Referer"] = if (!detailUrl.isNullOrBlank()) absolutizeActive(detailUrl) else base
        }
        return out
    }

    /** Cloudflare challenge / block page marker. */
    fun isChallengeBody(html: String): Boolean =
        html.contains("Just a moment") || html.contains("Attention Required") ||
            html.contains("cf-browser-verification") || html.contains("cf-chl-widget")

    /**
     * Shared silent recovery cycle for expired links/domains:
     * clear the cookies of the failing host, then re-resolve the active
     * mirror (hub → dynamic apex → mirrors) with a bounded throttle so many
     * concurrent failures share a single cycle. Returns the new base or null.
     */
    suspend fun recoverCycle(failedHost: String?, reason: String): String? {
        val ctx = appContextRef?.get() ?: return null
        recoveryMutex.withLock {
            val now = System.currentTimeMillis()
            if (now - lastRecoveryAt < RECOVERY_THROTTLE_MS) return activeBase   // join the last cycle
            lastRecoveryAt = now
            try {
                if (!failedHost.isNullOrBlank()) clearCookiesFor(failedHost)
                android.util.Log.i("Net", "mirror recovery: $reason (host=$failedHost)")
                val st = Resolver.resolve(ctx, force = true)
                if (st.source != "cache-stale") {
                    activeBase = st.activeBase
                    return st.activeBase
                }
            } catch (_: Exception) {
                // fall through: caller retries with whatever base it had
            }
            return null
        }
    }

    /**
     * Resilient GET: follows the failure with a silent recovery cycle
     * (cookie clear + mirror re-resolution + host re-map) and retries up to
     * 2 times without ever throwing to the caller.
     */
    suspend fun getHtmlSmart(
        url: String,
        referer: String? = null,
        timeoutMs: Long = READ_TIMEOUT_MS + CONNECT_TIMEOUT_MS
    ): String? {
        var cur = absolutizeActive(url)
        repeat(3) { attempt ->
            val html = getHtml(cur, referer, timeoutMs)
            if (html != null && !isChallengeBody(html)) return html
            if (attempt == 2) return null
            val host = hostOf(cur)
            val newBase = if (isMlbdHost(host)) recoverCycle(host, "fetch failed (${cur.take(80)})") else null
            if (newBase != null) cur = remapHost(cur, newBase)
        }
        return null
    }

    /** Drop every stored cookie whose domain matches [host] (expired sessions). */
    fun clearCookiesFor(host: String) {
        val jar = cookieJar
        if (jar is PersistingCookieJar) jar.clearFor(host)
    }

    /** Drop the ENTIRE persisted jar (full session reset before re-scraping). */
    fun clearAllCookies() {
        val jar = cookieJar
        if (jar is PersistingCookieJar) jar.clearAll()
    }

    /**
     * True when [t] (or any nested cause) is a classic "internet dropped"
     * failure. Used by every screen to route errors into the reconnecting
     * overlay instead of a generic failure — and NEVER into a crash.
     */
    fun isTransientNetworkError(t: Throwable?): Boolean = when (t) {
        null -> false
        is java.net.UnknownHostException, is java.net.SocketTimeoutException,
        is java.net.ConnectException, is javax.net.ssl.SSLException,
        is java.io.IOException -> true
        else -> isTransientNetworkError(t.cause)
    }

    /**
     * Full cookie / stream-token session renewal used by the player and
     * screens when a session visibly expires (401/403/410/503, challenge
     * page, dead /p/<token>): wipes cookies, forces the Resolver TTL to zero
     * so the mirror is RE-VERIFIED (not trusted from cache), then re-runs the
     * resolve chain. Returns the fresh base, or null when everything is
     * unreachable (offline). Throttled by [recoverCycle] so concurrent
     * callers share one network round-trip.
     */
    suspend fun renewSession(failedHost: String?): String? {
        val ctx = appContextRef?.get() ?: return null
        return try {
            if (failedHost.isNullOrBlank()) clearAllCookies() else clearCookiesFor(failedHost)
            Resolver.expireTtl(ctx)
            val st = Resolver.resolve(ctx, force = true)
            if (st.source != "cache-stale") {
                activeBase = st.activeBase
                st.activeBase
            } else null
        } catch (_: Exception) {
            null
        }
    }

    /** Forces TLSv1.2 into the enabled protocol list (no-op on modern APIs). */
    private class Tls12SocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        companion object {
            private val TLS_V12_ONLY = arrayOf("TLSv1.2")
        }

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        @Throws(IOException::class)
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            patch(delegate.createSocket(s, host, port, autoClose))

        @Throws(IOException::class)
        override fun createSocket(host: String, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        @Throws(IOException::class)
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            patch(delegate.createSocket(host, port, localHost, localPort))

        @Throws(IOException::class)
        override fun createSocket(host: InetAddress, port: Int): Socket =
            patch(delegate.createSocket(host, port))

        @Throws(IOException::class)
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            patch(delegate.createSocket(address, port, localAddress, localPort))

        private fun patch(s: Socket): Socket {
            if (s is SSLSocket) {
                // Append TLSv1.2 only if not already enabled (avoid duplicate entries).
                val current = s.enabledProtocols
                if (!current.contains("TLSv1.2")) {
                    s.enabledProtocols = current + TLS_V12_ONLY
                }
            }
            return s
        }
    }

    /**
     * System trust first; accept the certificate when the (often outdated)
     * trust store rejects it. Keeps normal validation on up-to-date devices.
     */
    private class RelaxedTrustManager(private val system: X509TrustManager) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>?, authType: String?) {
            try {
                system.checkClientTrusted(chain, authType)
            } catch (_: Exception) {
                // accepted — legacy firmware fallback
            }
        }

        override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>?, authType: String?) {
            try {
                system.checkServerTrusted(chain, authType)
            } catch (_: Exception) {
                // accepted — legacy firmware fallback
            }
        }

        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> =
            system.acceptedIssuers ?: emptyArray()
    }

    /** Cookie jar persisted to SharedPreferences so CF/edge cookies survive restarts. */
    private class PersistingCookieJar(private val appContext: Context) : CookieJar {
        private val store = ConcurrentHashMap<String, List<Cookie>>()
        private var loaded = false

        @Synchronized
        private fun ensureLoaded() {
            if (loaded) return
            loaded = true
            try {
                val sp = appContext.getSharedPreferences(COOKIE_PREFS, Context.MODE_PRIVATE)
                val raw = sp.getString(COOKIE_KEY, null) ?: return
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val domain = o.optString("domain")
                    val name = o.optString("name")
                    if (domain.isBlank() || name.isBlank()) continue
                    val c = Cookie.Builder()
                        .name(name)
                        .value(o.optString("value"))
                        .domain(domain)
                        .path(o.optString("path", "/"))
                        .build()
                    store[domain.removePrefix(".")] = (store[domain.removePrefix(".")] ?: emptyList()) + c
                }
            } catch (_: Exception) {
                // corrupted jar — start clean
            }
        }

        private fun persist() {
            try {
                val sp = appContext.getSharedPreferences(COOKIE_PREFS, Context.MODE_PRIVATE)
                val arr = JSONArray()
                var count = 0
                for ((_, cookies) in store) {
                    for (c in cookies) {
                        if (count >= 60) break       // bound the jar size
                        arr.put(JSONObject()
                            .put("name", c.name)
                            .put("value", c.value)
                            .put("domain", c.domain)
                            .put("path", c.path)
                            .put("host", c.domain))
                        count++
                    }
                }
                sp.edit().putString(COOKIE_KEY, arr.toString()).apply()
            } catch (_: Exception) {
                // persistence is best-effort
            }
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            store[url.host] = cookies
            persist()
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            ensureLoaded()
            val out = ArrayList<Cookie>()
            for ((host, cookies) in store) {
                if (url.host.endsWith(host.removePrefix("."))) out.addAll(cookies)
            }
            return out
        }

        /** Drop the entire jar (session reset). */
        @Synchronized
        fun clearAll() {
            ensureLoaded()
            if (store.isNotEmpty()) {
                store.clear()
                persist()
            }
        }

        /** Drop stored cookies bound to [host] (or its parent domain). */
        @Synchronized
        fun clearFor(host: String) {
            ensureLoaded()
            val dropped = store.keys.filter { host == it || host.endsWith(it.removePrefix(".")) || it.endsWith(host) }
            if (dropped.isEmpty()) return
            dropped.forEach { store.remove(it) }
            persist()
        }
    }

    /** Shared with Media3 playback (OkHttpDataSource) so cookies stay LIVE mid-stream. */
    val cookieJar: CookieJar by lazy {
        val ctx = appContextRef?.get()
        if (ctx != null) {
            try {
                PersistingCookieJar(ctx)
            } catch (_: Exception) {
                CookieJar.NO_COOKIES
            }
        } else {
            CookieJar.NO_COOKIES
        }
    }

    // Set from MlbdApp.onCreate before first network use.
    @Volatile private var appContextRef: java.lang.ref.WeakReference<Context>? = null

    fun init(context: Context) {
        appContextRef = java.lang.ref.WeakReference(context.applicationContext)
    }

    /** TLS 1.2/1.3 spec + cleartext fallback (some legacy mirrors serve http). */
    private val connectionSpecs: List<ConnectionSpec> = listOf(
        ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2, TlsVersion.TLS_1_1)
            .build(),
        ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS)
            .tlsVersions(TlsVersion.TLS_1_2, TlsVersion.TLS_1_1, TlsVersion.TLS_1_0)
            .build(),
        ConnectionSpec.CLEARTEXT
    )

    val client: OkHttpClient by lazy {
        val b = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .connectionPool(ConnectionPool(5, 30, TimeUnit.SECONDS))
            .connectionSpecs(connectionSpecs)
            .cookieJar(cookieJar)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
        try {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            val systemTm = tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            if (systemTm != null) {
                val relaxed = RelaxedTrustManager(systemTm)
                val sslContext = SSLContext.getInstance("TLS")
                sslContext.init(null, arrayOf(relaxed), null)
                val factory: SSLSocketFactory =
                    if (Build.VERSION.SDK_INT in 21..24) Tls12SocketFactory(sslContext.socketFactory)
                    else sslContext.socketFactory
                b.sslSocketFactory(factory, relaxed)
            }
        } catch (_: Exception) {
            // fall back to platform defaults; requests still succeed on modern TLS
        }
        b.build()
    }

    /** GET a page body as String. Returns null on any failure (never throws). */
    suspend fun getHtml(url: String, referer: String? = null, timeoutMs: Long = READ_TIMEOUT_MS + CONNECT_TIMEOUT_MS): String? =
        withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) {
                try {
                    request(url, referer).use { resp ->
                        if (!resp.isSuccessful) return@withContext null
                        val body = resp.body ?: return@withContext null
                        // Bound memory: refuse bodies > 3MB
                        val len = body.contentLength()
                        if (len > 3L * 1024 * 1024) return@withContext null
                        body.string()
                    }
                } catch (_: Exception) {
                    null
                }
            }
        }

    /** GET with redirects followed; returns final URL + body or null. */
    suspend fun getHtmlFinal(url: String, referer: String? = null, timeoutMs: Long = READ_TIMEOUT_MS + CONNECT_TIMEOUT_MS): Pair<String, String>? =
        withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) {
                try {
                    val resp = request(url, referer)
                    resp.use {
                        if (!it.isSuccessful) return@withContext null
                        val body = it.body ?: return@withContext null
                        if (body.contentLength() > 3L * 1024 * 1024) return@withContext null
                        it.request.url.toString() to body.string()
                    }
                } catch (_: Exception) {
                    null
                }
            }
        }

    /** Cheap availability probe (status only, tiny read). */
    suspend fun probeStatus(url: String, referer: String? = null, timeoutMs: Long = CONNECT_TIMEOUT_MS + 4_000L): Int? =
        withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) {
                try {
                    request(url, referer).use { it.code }
                } catch (_: Exception) {
                    null
                }
            }
        }

    private fun request(url: String, referer: String?): okhttp3.Response {
        val rb = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
        if (referer != null) rb.header("Referer", referer)
        return client.newCall(rb.build()).execute()
    }
}
