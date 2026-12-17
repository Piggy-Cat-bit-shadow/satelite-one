package com.interstellar.proxy.data.config

import com.interstellar.proxy.data.model.DnsServerSpec
import com.interstellar.proxy.data.model.DnsTransport
import com.interstellar.proxy.data.model.ProxyNode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Core-specific shapes of subscription-declared proxy-server resolvers
 * (see [com.interstellar.proxy.data.model.ServerDns]).
 *
 * The three generators are otherwise independent; this is the one place they
 * share, because all three need the same translation of one resolver URL into
 * their core's DNS server shape.
 */
internal object ServerDnsWire {
    /**
     * Tag prefix of the sing-box DNS servers generated for node-server
     * resolvers. Distinct from every other DNS tag (`dns-local` / `dns-cn` /
     * `dns-remote` / `dns-hosts`).
     */
    private const val SINGBOX_TAG_PREFIX = "dns-node-"

    /**
     * Tag of the DNS server a hostname-addressed resolver bootstraps through.
     * An IP-literal domestic server: it needs no bootstrap of its own and
     * dials straight out — the config has no `route.default_domain_resolver`
     * to point at.
     */
    const val BOOTSTRAP_TAG = "dns-cn"

    /** Stable sing-box DNS server tag for one resolver — nodes sharing a resolver share the server definition. */
    fun singboxResolverTag(spec: DnsServerSpec): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(spec.key().toByteArray(Charsets.UTF_8))
        return SINGBOX_TAG_PREFIX + digest.take(6).joinToString("") { "%02x".format(it) }
    }

    /** Canonical form of a node server hostname for DNS keys — trimmed, without the root dot, lowercased. */
    fun serverHostname(server: String): String = server.trim().trimEnd('.').lowercase()

    /**
     * sing-box DNS server object for one resolver.
     *
     * No `detour` is emitted: an absent detour is already a direct dial, and
     * sing-box refuses an explicit one at start ("detour to an empty direct
     * outbound makes no sense"). A hostname server needs a bootstrap as its
     * own `domain_resolver`: since 1.14 a domain-addressed DNS server is
     * rejected at start unless exactly one DNS server exists ("missing domain
     * resolver for domain server address").
     */
    fun singboxServer(spec: DnsServerSpec, tag: String): JsonObject = buildJsonObject {
        put("type", spec.transport.wire)
        put("tag", tag)
        put("server", spec.host)
        // defaults are left to the core rather than spelled out
        spec.port?.let { put("server_port", it) }
        spec.path?.let { put("path", it) }
        if (!spec.hostIsIp) put("domain_resolver", BOOTSTRAP_TAG)
    }

    /** What the sing-box generator needs: one DNS server per referenced resolver, and the pinned servers. */
    class Singbox(
        /** Outbound tag → the DNS server its outbound resolves its server address through. */
        val resolverByTag: Map<String, String>,
        /** DNS server objects for every referenced resolver, first-reference order. */
        val servers: List<JsonObject>,
        /** Server hostname → pinned address; the first node to name a server decides it. */
        val pinned: Map<String, String>,
    )

    /**
     * sing-box has no equivalent of mihomo's proxy-server-nameserver, so a
     * hinted outbound carries `domain_resolver` → a dedicated DNS server
     * (the single [com.interstellar.proxy.data.model.ServerDns.preferredSpec];
     * a pinned address joins the hosts layer instead and needs no resolver).
     */
    fun singbox(nodes: List<ProxyNode>, tags: List<String>): Singbox {
        val resolverByTag = linkedMapOf<String, String>()
        val specsByTag = linkedMapOf<String, DnsServerSpec>()
        val pinned = linkedMapOf<String, String>()
        for ((node, tag) in nodes.zip(tags)) {
            val hint = node.serverDnsHint() ?: continue
            val server = serverHostname(node.server)
            val address = hint.host
            if (address != null) {
                pinned.putIfAbsent(server, address)
                continue
            }
            val spec = hint.preferredSpec() ?: continue
            val resolverTag = singboxResolverTag(spec)
            resolverByTag[tag] = resolverTag
            specsByTag.putIfAbsent(resolverTag, spec)
        }
        val servers = specsByTag.map { (tag, spec) -> singboxServer(spec, tag) }
        return Singbox(resolverByTag, servers, pinned)
    }
}
