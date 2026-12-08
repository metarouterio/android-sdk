package com.metarouter.analytics.webview

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.metarouter.analytics.utils.Logger
import com.metarouter.analytics.utils.LoopbackHost
import java.util.Collections
import java.util.WeakHashMap

/**
 * Registers the bridge on a host-owned WebView: the native message channel (receive
 * side) and the document-start wrapper script (producer side).
 *
 * `WebMessageListener` over `addJavascriptInterface`, deliberately: it scopes the
 * channel to allowlisted origins (an injectable JS object would let any script in any
 * page feed the native queue) and provides the reply channel the ack/error contract
 * needs. Both registrations only affect page loads that start after attach, which is
 * why hosts must attach before loadUrl.
 */
internal object WebViewBridge {

    // The platform has no API to remove a WebMessageListener, so a second attach on
    // the same WebView would throw on the duplicate JS object name. Weak keys: a
    // destroyed WebView must not be pinned by this bookkeeping.
    private val attached = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<WebView, Boolean>())
    )

    /**
     * Validates synchronously; registers on the main thread (WebView methods are
     * main-thread-only, and callers like proxy replay may arrive from IO).
     *
     * @return true if the attach was accepted — registration itself may still be
     *   pending a main-thread hop.
     */
    fun attach(
        webView: WebView,
        allowedOrigins: List<String>,
        processor: BridgeMessageProcessor
    ): Boolean {
        if (allowedOrigins.isEmpty()) {
            Logger.warn("attachWebView called with no allowed origins — ignoring.")
            return false
        }
        // Normalize BEFORE validating: the patterns are case-sensitive, and the
        // wrapper's page-side check compares canonical strings — everything
        // downstream (platform, wrapper, logs) reasons about one list.
        val origins = OriginRules.normalize(allowedOrigins)
        // A rule outside both patterns (paths, trailing slashes, a bare or non-leading
        // wildcard) either throws IllegalArgumentException inside the platform API or
        // silently never matches in the wrapper's page-side check.
        val invalid = origins.filterNot { OriginRules.isValid(it) }
        if (invalid.isNotEmpty()) {
            // Origin scoping is the bridge's security boundary; a bare wildcard would
            // let any page loaded in this WebView (ads, redirects, hijacked
            // navigation) inject events into the native queue. One bad rule rejects
            // the whole attach rather than silently bridging a narrower allowlist
            // than intended.
            Logger.warn(
                "attachWebView rejects invalid origin rules $invalid — " +
                    "use scheme://host[:port] or scheme://*.domain[:port] origins."
            )
            return false
        }
        val insecure = origins.filter { origin ->
            // Origins here already passed the rule patterns, so the host is always
            // extractable; a wildcard rule is checked by its domain.
            origin.startsWith("http://") && !LoopbackHost.isLoopback(OriginRules.host(origin)!!)
        }
        if (insecure.isNotEmpty()) {
            // A cleartext origin is spoofable in transit, and the platform's origin
            // scoping then trusts it — legitimate for local development, worth a
            // warning (not a rejection) anywhere else.
            Logger.warn(
                "attachWebView origins $insecure are cleartext http — use https " +
                    "outside local development."
            )
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) {
            Logger.warn(
                "WebView bridge unavailable: this device's WebView provider lacks " +
                    "WEB_MESSAGE_LISTENER/DOCUMENT_START_SCRIPT. Webview events will not be captured."
            )
            return false
        }
        if (!attached.add(webView)) {
            Logger.warn("attachWebView ignored: this WebView is already attached.")
            return false
        }

        runOnMainThread {
            try {
                register(webView, origins, processor)
                Logger.log("WebView bridge attached (origins=$origins)")
            } catch (e: Exception) {
                // A platform rejection must not crash the host app (or abort a proxy
                // bind replay) — the failure mode is no webview capture, logged.
                attached.remove(webView)
                Logger.error("WebView bridge attach failed: ${e.message}")
            }
        }
        return true
    }

    private fun register(
        webView: WebView,
        allowedOrigins: List<String>,
        processor: BridgeMessageProcessor
    ) {
        val originSet = allowedOrigins.toSet()

        WebViewCompat.addWebMessageListener(
            webView,
            BridgeWrapperScript.NATIVE_CHANNEL_NAME,
            originSet
        ) { _, message, sourceOrigin, _, replyProxy ->
            // The platform's rule matching is a glob (Chromium's MatchPattern), looser
            // than ours: `*.example.com` admits a head like `my_app` that the shared
            // matcher rejects. The wrapper never defines the bridge on such a page, but
            // the platform still injects the channel object, so a page could post to it
            // directly. Re-check with the shared matcher so native accepts exactly what
            // iOS and React Native do. Silence, not an error reply: no oracle.
            val origin = originString(sourceOrigin)
            if (!OriginRules.matches(origin, allowedOrigins)) {
                Logger.log("WebView bridge dropped message from non-allowlisted origin $origin")
                return@addWebMessageListener
            }
            // Runs on the UI thread. The pipeline is cheap by design — bounded parse,
            // map lookup, non-blocking channel send — so no dispatch hop is needed
            // before acking.
            val raw = message.data
            if (raw != null) {
                val reply = processor.process(raw)
                replyProxy.postMessage(reply.toJson())
            }
        }

        WebViewCompat.addDocumentStartJavaScript(
            webView,
            BridgeWrapperScript.build(allowedOrigins),
            originSet
        )
    }

    /**
     * Canonical origin of a message's source frame, in the form the rules are
     * normalized to: lowercase, default port omitted, IPv6 literal bracketed.
     */
    internal fun originString(source: Uri): String {
        // Split the authority by hand: Uri.getHost() is unreliable for bracketed IPv6
        // literals across implementations (Robolectric returns "[").
        val scheme = source.scheme?.lowercase() ?: return "null"
        val authority = source.encodedAuthority?.lowercase()?.substringAfterLast('@') ?: return "null"
        val hostEnd = if (authority.startsWith("[")) authority.indexOf(']') + 1 else authority.indexOf(':')
        val host = if (hostEnd <= 0) authority else authority.substring(0, hostEnd)
        val port = authority.substring(host.length).removePrefix(":")
        val defaultPort = (scheme == "https" && port == "443") || (scheme == "http" && port == "80")
        return if (port.isEmpty() || defaultPort) "$scheme://$host" else "$scheme://$host:$port"
    }

    private fun runOnMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            Handler(Looper.getMainLooper()).post(block)
        }
    }
}
