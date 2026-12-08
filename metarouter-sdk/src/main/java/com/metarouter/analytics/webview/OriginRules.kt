package com.metarouter.analytics.webview

/**
 * The bridge's origin allowlist rules: what a rule may look like, and whether a page
 * origin matches one. A rule is either an exact `scheme://host[:port]` origin or a
 * subdomain wildcard (the scheme, then `*.domain[:port]`), with the semantics the
 * platform's `addWebMessageListener` applies natively (Chromium's origin matcher).
 * KDoc can't spell a wildcard rule in full: Kotlin block comments nest, so the slash
 * before the star would open one.
 *
 * - `*.` stands for one or more whole leading labels: `*.example.com` matches
 *   `https://a.example.com` and `https://a.b.example.com`, never `https://example.com`
 *   itself (list that separately) and never `https://badexample.com`.
 * - Scheme and port match exactly, as for exact rules.
 * - `*` anywhere else (bare `*`, `www.*`, `a.*.com`) is invalid, as is a wildcard over a
 *   single label (`*.com`) or a numeric last label (`*.0.0.1`). The platform itself
 *   would accept `*.com`; this validation runs first and is stricter on purpose.
 * - There is no public-suffix check, as on the platform: `*.co.uk` or `*.github.io` would
 *   be accepted and cover domains the host does not own. A wildcard must name a domain
 *   the host controls; that is documented, not enforced.
 *
 * The platform scopes the native channel itself, so here the matcher backs attach-time
 * validation and the wrapper's page-side self-check ([JS_MATCHER], the line-for-line JS
 * port of [matches]). Semantics, patterns and JS text are identical to the iOS SDK's
 * `OriginRules`, which runs the JS against the same vectors in JavaScriptCore.
 */
internal object OriginRules {

    // The host alternation carries bracketed IPv6 literals so http://[::1]:3000 reaches
    // the loopback check instead of being rejected as a malformed rule. The wildcard
    // form needs at least two labels after `*.` and a last label starting with a
    // letter, so it cannot cover a single-label TLD or an IP address range. Ports
    // have no leading zero: both checks compare origin strings, so `:0443` would pass
    // validation and then never match the `:443`-less origin a page reports. Hosts
    // are ASCII; internationalized domains go in punycode (`xn--…`).
    private val EXACT_RULE = Regex("^https?://([A-Za-z0-9.-]+|\\[[0-9A-Fa-f:]+\\])(:[1-9]\\d{0,4})?$")
    private val WILDCARD_RULE =
        Regex("^https?://\\*\\.[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)*\\.[A-Za-z][A-Za-z0-9-]*(:[1-9]\\d{0,4})?$")

    // What may stand in for `*`: whole host labels only. Origins never carry userinfo,
    // paths or ports before the host suffix, so anything else is not a subdomain of the
    // rule's domain.
    private const val WILDCARD_HOST_CHARACTERS = "abcdefghijklmnopqrstuvwxyz0123456789.-"

    fun isValid(rule: String): Boolean = EXACT_RULE.matches(rule) || WILDCARD_RULE.matches(rule)

    fun isWildcard(rule: String): Boolean = rule.contains("://*.")

    /** Host of a valid exact rule, or the domain after `*.` of a valid wildcard rule. */
    fun host(rule: String): String? =
        EXACT_RULE.matchEntire(rule.replaceFirst("://*.", "://"))?.groupValues?.get(1)

    /**
     * Scheme and host are case-insensitive and default ports are implied, but the
     * wrapper's `location.origin` check compares exact canonical strings — a rule like
     * "https://Shop.Example.com:443" would pass validation (and the platform, which
     * canonicalizes) yet never match in the page, leaving the bridge silently inert.
     */
    fun normalize(rules: List<String>): List<String> = rules.map { rule ->
        val origin = rule.lowercase()
        when {
            origin.startsWith("https://") && origin.endsWith(":443") -> origin.dropLast(4)
            origin.startsWith("http://") && origin.endsWith(":80") -> origin.dropLast(3)
            else -> origin
        }
    }

    /**
     * Whether [origin] (canonical: lowercase, default port omitted) matches any of
     * [rules] (validated and normalized the same way).
     */
    fun matches(origin: String, rules: List<String>): Boolean = rules.any { rule ->
        if (!isWildcard(rule)) return@any rule == origin
        // "https://*.example.com:8443" → prefix "https://", suffix ".example.com:8443".
        val schemeEnd = rule.indexOf("://") + 3
        val prefix = rule.substring(0, schemeEnd)
        val suffix = rule.substring(schemeEnd + 1)
        if (origin.length <= prefix.length + suffix.length) return@any false
        if (!origin.startsWith(prefix) || !origin.endsWith(suffix)) return@any false
        val head = origin.substring(prefix.length, origin.length - suffix.length)
        head.all { it in WILDCARD_HOST_CHARACTERS }
    }

    /**
     * JS port of [matches], as a function expression taking `(rules, origin)`. ES5 on
     * purpose: it runs at document start in whatever engine the page has. Byte-identical
     * to the iOS SDK's `OriginRules.jsMatcher`.
     */
    val JS_MATCHER = """
        function(rules, origin) {
          for (var i = 0; i < rules.length; i++) {
            var rule = rules[i];
            if (rule.indexOf('://*.') === -1) {
              if (rule === origin) { return true; }
              continue;
            }
            var schemeEnd = rule.indexOf('://') + 3;
            var prefix = rule.slice(0, schemeEnd);
            var suffix = rule.slice(schemeEnd + 1);
            if (origin.length <= prefix.length + suffix.length) { continue; }
            if (origin.slice(0, prefix.length) !== prefix) { continue; }
            if (origin.slice(origin.length - suffix.length) !== suffix) { continue; }
            var head = origin.slice(prefix.length, origin.length - suffix.length);
            if (/^[a-z0-9.-]+${'$'}/.test(head)) { return true; }
          }
          return false;
        }
    """.trimIndent()
}
