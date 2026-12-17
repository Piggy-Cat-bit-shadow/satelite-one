package com.interstellar.proxy.data.config

import com.interstellar.proxy.data.model.NodeType
import com.interstellar.proxy.data.model.ProxyNode
import com.interstellar.proxy.data.model.ServerDns
import com.interstellar.proxy.data.model.parseDnsServerUrl
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test

/**
 * Ported from satelite-proxy's config/server_dns.rs tests, scoped to the one
 * core this fork ships: a subscription-declared resolver becomes a sing-box
 * DNS server, and shapes sing-box rejects (an explicit detour, a missing
 * bootstrap resolver) are locked out here.
 */
class ServerDnsWireTest {

    private fun spec(url: String) = parseDnsServerUrl(url) ?: error("must parse: $url")

    private fun tagOf(server: JsonObject) = server["tag"]!!.jsonPrimitive.content

    private fun node(server: String, resolvers: List<String> = listOf("tcp://192.0.2.10:39321"), host: String? = null) =
        ProxyNode(
            id = server, name = server, type = NodeType.TROJAN, server = server, port = 443,
            serverDns = ServerDns.of(resolvers, host)!!,
        )

    private val bare = ProxyNode(id = "bare", name = "bare", type = NodeType.TROJAN, server = "plain.example", port = 443)

    // ---- one resolver, three shapes ----

    @Test
    fun `singbox server shapes`() {
        val tcp = ServerDnsWire.singboxServer(spec("tcp://192.0.2.10:39321"), "t")
        check(
            tcp == buildJsonObject {
                put("type", "tcp")
                put("tag", "t")
                put("server", "192.0.2.10")
                put("server_port", 39321)
            },
        ) { "$tcp" }
        // IP-literal servers need no bootstrap resolver.
        for (url in listOf("tcp://192.0.2.10:39321", "udp://[2001:db8::1]:5353", "223.5.5.5")) {
            check("domain_resolver" !in ServerDnsWire.singboxServer(spec(url), "t")) { url }
        }

        val doh = ServerDnsWire.singboxServer(spec("https://pb-dns.example.com:8443/dns-query/t0ken#DIRECT"), "t")
        check(
            doh == buildJsonObject {
                put("type", "https")
                put("tag", "t")
                put("server", "pb-dns.example.com")
                put("server_port", 8443)
                put("path", "/dns-query/t0ken")
                put("domain_resolver", "dns-cn")
            },
        ) { "$doh" }
        // No detour — sing-box rejects an explicit direct one at start.
        for (url in listOf("tcp://1.2.3.4:53", "https://doh.example/dns-query", "223.5.5.5")) {
            check("detour" !in ServerDnsWire.singboxServer(spec(url), "t")) { url }
        }
        // Defaults are left to the core rather than spelled out.
        val udp = ServerDnsWire.singboxServer(spec("223.5.5.5"), "t")
        check("server_port" !in udp && udp["type"]!!.jsonPrimitive.content == "udp") { "$udp" }
        // Every transport maps onto the sing-box server type of the same name
        // (`h3` is served by the plain https type).
        for ((url, type) in listOf(
            "tls://1.1.1.1:853" to "tls",
            "quic://doq.example" to "quic",
            "h3://dns.example/dns-query" to "https",
            "tcp+tls://dot.example" to "tls",
        )) {
            check(ServerDnsWire.singboxServer(spec(url), "t")["type"]!!.jsonPrimitive.content == type) { url }
        }
    }

    @Test
    fun `tags are stable and shared`() {
        val a = ServerDnsWire.singboxResolverTag(spec("tcp://192.0.2.10:39321"))
        val b = ServerDnsWire.singboxResolverTag(spec("tcp://192.0.2.10:39321#DIRECT"))
        val c = ServerDnsWire.singboxResolverTag(spec("tcp://192.0.2.10:39322"))
        check(a == b) { "proxy suffix and spelling must not change the tag" }
        check(a != c)
        check(a.startsWith("dns-node-"))
        check(a.length == "dns-node-".length + 12) { a }
        // distinct from every other DNS tag of the config
        for (taken in listOf("dns-local", "dns-cn", "dns-remote", "dns-hosts", "dns-out")) check(a != taken)
    }

    // ---- folding nodes ----

    @Test
    fun `singbox keeps one server per referenced resolver and pins servers in the hosts layer`() {
        val a = node("edge.node")
        val b = node("other.node") // same resolver → shares the definition
        // a pinned address settles the server; its resolver list is unused
        val pinned = node("pinned.node", host = "192.0.2.11")
        val pinnedOnly = node("v6-pinned.node", resolvers = emptyList(), host = "2001:db8::1")
        // a hint never applies to an IP-literal server
        val byIp = node("192.0.2.11").copy(serverDns = ServerDns.of(listOf("tcp://1.1.1.1:53"), null))
        val nodes = listOf(a, b, pinned, pinnedOnly, bare, byIp)
        val tags = MinimalConfigBuilder.tagsFor(nodes)
        val wire = ServerDnsWire.singbox(nodes, tags)

        val resolver = ServerDnsWire.singboxResolverTag(spec("tcp://192.0.2.10:39321"))
        check(wire.resolverByTag == mapOf(tags[0] to resolver, tags[1] to resolver)) { "${wire.resolverByTag}" }
        check(wire.servers.map(::tagOf) == listOf(resolver))
        check(wire.servers.single()["server"]!!.jsonPrimitive.content == "192.0.2.10")
        check(wire.pinned == mapOf("pinned.node" to "192.0.2.11", "v6-pinned.node" to "2001:db8::1")) { "${wire.pinned}" }
    }

    @Test
    fun `singbox server definitions follow first reference order`() {
        val b = node("b.node", listOf("tcp://2.2.2.2:53"))
        val c = node("c.node", listOf("tcp://1.1.1.1:53"))
        val a = node("a.node", listOf("tcp://1.1.1.1:53"))
        val wire = ServerDnsWire.singbox(listOf(b, c, a), listOf("b", "c", "a"))
        check(wire.servers.map { it["server"]!!.jsonPrimitive.content } == listOf("2.2.2.2", "1.1.1.1"))
    }

    @Test
    fun `singbox uses the ranked resolver alone`() {
        // sing-box resolves a server through exactly one DNS server, so a
        // dead first pick would mean a dead node: the IP-literal encrypted
        // one leads, and the second choice is not emitted at all.
        val wire = ServerDnsWire.singbox(
            listOf(
                node(
                    "edge.node",
                    listOf("https://pb-dns.example.com:8443/dns-query/t0ken", "tcp://192.0.2.10:39321", "tls://192.0.2.10:853"),
                ),
            ),
            listOf("edge"),
        )
        check(wire.servers.map { it["server"]!!.jsonPrimitive.content } to wire.servers.map { it["type"]!!.jsonPrimitive.content } ==
            listOf("192.0.2.10") to listOf("tls")) {
            "${wire.servers}"
        }
    }

}
