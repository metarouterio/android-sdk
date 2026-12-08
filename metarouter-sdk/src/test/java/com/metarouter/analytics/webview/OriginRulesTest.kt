package com.metarouter.analytics.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shared origin-rule vectors, verbatim from the iOS SDK's `OriginRulesTests` and meant
 * to be mirrored in React Native, so all three bridges agree on what a rule means.
 * The JVM test classpath has no JS engine; the JS port ([OriginRules.JS_MATCHER],
 * byte-identical to iOS) is run against these vectors in JavaScriptCore on iOS.
 */
class OriginRulesTest {

    companion object {
        val VALID_RULES = listOf(
            "https://www.example.com",
            "https://example.com:8443",
            "http://localhost:3000",
            "http://[::1]:3000",
            "https://*.example.com",
            "https://*.uat.example.dev",
            "https://*.example.com:8443",
            "https://*.example.co.uk",
            "https://*.xn--bcher-kva.de",  // punycode domain
            "https://example.com:65535",
        )

        val INVALID_RULES = listOf(
            "*",
            "https://*",
            "https://*.com",            // whole TLD
            "http://*.localhost",       // single label after *.
            "https://*.0.0.1",          // IP range
            "https://www.*",            // wildcard TLD
            "https://www.*.com",        // wildcard not in the leading label
            "https://a.*.example.com",
            "https://*example.com",     // no label boundary
            "https://**.example.com",
            "*.example.com",            // no scheme
            "https://*.example.com/",   // trailing slash
            "https://*.example.com/path",
            "ftp://*.example.com",
            "https://www.example.com/",
            "www.example.com",
            "https://*.example.com:0443",   // leading-zero port: would never match
            "https://www.example.com:0443",
            "https://example.com:0",
            "https://*.bücher.de",          // non-ASCII: use punycode
            "https://bücher.de",
        )

        /** (rules, origin, expected) */
        val MATCH_CASES: List<Triple<List<String>, String, Boolean>> = listOf(
            // exact rules
            Triple(listOf("https://www.example.com"), "https://www.example.com", true),
            Triple(listOf("https://www.example.com"), "https://example.com", false),
            Triple(listOf("https://www.example.com"), "http://www.example.com", false),
            Triple(listOf("https://example.com:8443"), "https://example.com:8443", true),
            Triple(listOf("https://example.com:8443"), "https://example.com", false),
            // wildcard: subdomains at any depth
            Triple(listOf("https://*.example.com"), "https://a.example.com", true),
            Triple(listOf("https://*.example.com"), "https://a.b.example.com", true),
            Triple(listOf("https://*.example.com"), "https://payment.uat.example.com", true),
            // wildcard: never the bare domain
            Triple(listOf("https://*.example.com"), "https://example.com", false),
            // wildcard: label boundary
            Triple(listOf("https://*.example.com"), "https://badexample.com", false),
            Triple(listOf("https://*.example.com"), "https://a.badexample.com", false),
            Triple(listOf("https://*.example.com"), "https://a.example.com.evil.com", false),
            Triple(listOf("https://*.example.com"), "https://example.com.evil.com", false),
            // wildcard: scheme and port exact
            Triple(listOf("https://*.example.com"), "http://a.example.com", false),
            Triple(listOf("https://*.example.com"), "https://a.example.com:8443", false),
            Triple(listOf("https://*.example.com:8443"), "https://a.example.com:8443", true),
            Triple(listOf("https://*.example.com:8443"), "https://a.example.com", false),
            Triple(listOf("https://*.example.com:8443"), "https://a.example.com:9443", false),
            // only whole ASCII labels stand in for `*`
            Triple(listOf("https://*.example.com"), "https://a.example.com.", false),   // trailing dot
            Triple(listOf("https://*.example.com"), "https://.example.com", false),     // empty head
            Triple(listOf("https://*.example.com"), "https://a_b.example.com", false),  // underscore
            Triple(listOf("https://*.example.com"), "https://xn--bcher-kva.example.com", true),  // punycode head
            Triple(listOf("https://*.xn--bcher-kva.de"), "https://shop.xn--bcher-kva.de", true),
            // non-origins a page can report
            Triple(listOf("https://*.example.com"), "null", false),
            Triple(listOf("https://*.example.com"), "", false),
            Triple(listOf("https://*.example.com"), "https://[::1]", false),
            // mixed lists
            Triple(listOf("https://example.com", "https://*.example.com"), "https://example.com", true),
            Triple(listOf("https://example.com", "https://*.example.com"), "https://www.example.com", true),
            Triple(listOf("https://*.example.com", "https://*.example.dev"), "https://payment.uat.example.dev", true),
            Triple(listOf("https://*.example.com", "https://*.example.dev"), "https://example.org", false),
        )
    }

    @Test
    fun `valid rules are accepted`() {
        VALID_RULES.forEach { assertTrue("expected valid: $it", OriginRules.isValid(it)) }
    }

    @Test
    fun `invalid rules are rejected`() {
        INVALID_RULES.forEach { assertFalse("expected invalid: $it", OriginRules.isValid(it)) }
    }

    @Test
    fun `native matcher`() {
        MATCH_CASES.forEach { (rules, origin, expected) ->
            assertEquals("native: $rules vs $origin", expected, OriginRules.matches(origin, rules))
        }
    }

    @Test
    fun `rules normalize case and default ports, wildcards included`() {
        assertEquals(
            listOf("https://shop.example.com", "http://example.com", "https://*.example.dev", "https://x.com:8443"),
            OriginRules.normalize(
                listOf("https://Shop.Example.com:443", "HTTP://Example.com:80", "https://*.Example.DEV:443", "https://x.com:8443")
            )
        )
    }

    @Test
    fun `wildcard rules normalize like exact rules`() {
        assertEquals(
            listOf("https://*.example.com", "http://*.example.com"),
            OriginRules.normalize(listOf("HTTPS://*.EXAMPLE.COM:443", "HTTP://*.Example.com:80"))
        )
        assertTrue(OriginRules.matches("https://a.example.com", OriginRules.normalize(listOf("HTTPS://*.EXAMPLE.COM:443"))))
    }

    @Test
    fun `host extracts the exact host or the wildcard's domain`() {
        assertEquals("www.example.com", OriginRules.host("https://www.example.com:8443"))
        assertEquals("example.com", OriginRules.host("http://*.example.com"))
        assertEquals("[::1]", OriginRules.host("http://[::1]:3000"))
    }
}
