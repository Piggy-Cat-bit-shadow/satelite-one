package com.interstellar.proxy.data.config

import com.interstellar.proxy.data.model.CLASH_MODE_DIRECT
import com.interstellar.proxy.data.model.CLASH_MODE_GLOBAL
import com.interstellar.proxy.data.model.NodeType
import com.interstellar.proxy.data.model.ProxyNode
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Minimal sing-box config generator for plain node subscriptions.
 *
 * Deliberately thin: it emits only what sing-box needs to run the
 * subscription's nodes behind a selector. Routing policy, geo rule sets, ad
 * blocking, DNS policy, latency ranking and region grouping are NOT the app's
 * business — they belong to sing-box itself, or to a raw sing-box config the
 * user supplies (which is passed through untouched, see
 * `SubscriptionRepository.regenerateActiveConfig`).
 *
 * Emits:
 *  - one `selector` (手动选择) holding `auto` + every node
 *  - one `urltest` (`auto`) over every node — the app's sole latency source
 *  - the node outbounds (protocol conversion only, see [nodeToOutbound])
 *  - a `direct` outbound (referenced by the LAN rule)
 *  - a TUN inbound, plus an optional loopback mixed port for subscription refresh
 *  - a minimal DNS block and a minimal route block
 */
object MinimalConfigBuilder {

    const val GROUP_TAG = "手动选择"
    const val AUTO_TAG = "auto"
    const val DIRECT_TAG = "direct"

    /** DNS server a subscription-pinned server address folds into (`hosts` semantics). */
    private const val DNS_HOSTS_TAG = "dns-hosts"

    /** Tags a node name must never collide with. */
    private val RESERVED_TAGS = setOf(GROUP_TAG, AUTO_TAG, DIRECT_TAG, "tun-in", "mixed-in")

    /**
     * Private ranges kept out of the tunnel. Android UX rather than routing
     * policy: without it the VPN swallows the LAN and local devices become
     * unreachable. Fixed, not a setting.
     */
    private val LAN_ROUTES = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")

    // urltest tuning pinned in one place instead of exposed as app settings.
    // These are sing-box's own knobs; no app-side algorithm sits on top.
    private const val URLTEST_URL = "https://www.gstatic.com/generate_204"
    private const val URLTEST_INTERVAL = "5m"
    private const val URLTEST_TOLERANCE = 50
    private const val URLTEST_IDLE_TIMEOUT = "30m"

    data class BuildOptions(
        /** Node/group tag to pre-select in the selector; falls back to `auto`. */
        val selectedNodeTag: String? = null,
        /** Loopback mixed port used by the app's own subscription refresh. */
        val mixedPortEnabled: Boolean = true,
        val mixedPort: Int = 2080,
        /** When false, skip TUN so url-test can run without claiming the VPN. */
        val includeTun: Boolean = true,
        /**
         * Per-node [ProbeLane] for unified-delay measurement. Null = not emitted
         * (a raw config, or a caller that only needs the config shape).
         */
        val probe: ProbeLane? = null,
    )

    fun build(nodes: List<ProxyNode>, options: BuildOptions): String {
        val tags = dedupeTags(nodes)
        // Subscription-declared resolvers of node servers, resolved before the
        // outbounds: every hinted outbound points at one of these DNS servers.
        val serverDns = ServerDnsWire.singbox(nodes, tags)
        val json = buildJsonObject {
            putJsonObject("log") {
                put("level", "info")
                put("timestamp", true)
            }
            putJsonObject("dns") { buildDns(serverDns) }
            putJsonArray("inbounds") { buildInbounds(options, tags) }
            putJsonArray("outbounds") { buildOutbounds(nodes, tags, options, serverDns) }
            putJsonObject("route") { buildRoute(if (options.probe != null) tags else emptyList()) }
            putJsonObject("experimental") {
                putJsonObject("cache_file") {
                    put("enabled", true)
                }
                // NO clash_api here, not even an empty one — and that is deliberate.
                //
                // The kernel creates its shared trafficcontrol.Manager when
                // `needClashAPI || needAPIService || options.PlatformLogWriter != nil`,
                // and libbox always takes the last branch: daemon/instance.go sets
                // `PlatformLogWriter: s` in StartedService.newInstance, unconditionally
                // and independently of the config. So statistics exist for a libbox
                // client either way, and configuring clash_api purely to "enable" them
                // would add an inert section (and, with an external_controller, a real
                // listening control port) for no benefit.
            }
        }
        return json.toString()
    }

    // ---- inbounds ----

    private fun kotlinx.serialization.json.JsonArrayBuilder.buildInbounds(options: BuildOptions, tags: List<String>) {
        if (options.includeTun) {
            add(
                buildJsonObject {
                    put("type", "tun")
                    put("tag", "tun-in")
                    // No `stack`: the netstack is sing-box's choice, not ours.
                    //
                    // sing-tun's NewStack maps an empty stack to the Go netstack
                    // ("case "", "go""), so omitting the field needs no gVisor at
                    // all — writing "mixed"/"gvisor" here is exactly what used to
                    // force every Android libbox to be compiled with it. sing-box
                    // also marks the option deprecated (OptionTunStack).
                    //
                    // No `mtu` either: sing-box's default applies.
                    putJsonArray("address") {
                        // sing-box needs a tun address (the schema's own example
                        // value) and hands it to the platform via TunOptions; a
                        // v4-only address is kept because the underlying network
                        // often has no IPv6 exit and a v6 address makes apps dial
                        // AAAA targets that can never complete.
                        add("172.19.0.1/30")
                    }
                    // Required by the Android integration: the app's VpnService
                    // reads libbox's TunOptions.autoRoute to decide whether to add
                    // routes and DNS servers — without it the tunnel captures
                    // nothing.
                    put("auto_route", true)
                    putJsonArray("route_exclude_address") {
                        LAN_ROUTES.forEach { add(it) }
                    }
                },
            )
        }
        if (options.mixedPortEnabled) {
            add(
                buildJsonObject {
                    put("type", "mixed")
                    put("tag", "mixed-in")
                    put("listen", "127.0.0.1")
                    put("listen_port", options.mixedPort)
                },
            )
        }
        options.probe?.let { lane ->
            // Loopback-only and password-protected: every account is one node.
            // The app measures unified delay through this lane (UnifiedDelay).
            add(
                buildJsonObject {
                    put("type", "mixed")
                    put("tag", ProbeLane.INBOUND_TAG)
                    put("listen", "127.0.0.1")
                    put("listen_port", lane.port)
                    putJsonArray("users") {
                        tags.forEach { tag ->
                            add(
                                buildJsonObject {
                                    put("username", tag)
                                    put("password", lane.secret)
                                },
                            )
                        }
                    }
                },
            )
        }
    }

    // ---- outbounds ----

    private fun kotlinx.serialization.json.JsonArrayBuilder.buildOutbounds(
        nodes: List<ProxyNode>,
        tags: List<String>,
        options: BuildOptions,
        serverDns: ServerDnsWire.Singbox,
    ) {
        val defaultTag = options.selectedNodeTag?.takeIf { it in tags || it == AUTO_TAG } ?: AUTO_TAG
        // the single selector: auto (urltest over every node) + every node
        add(
            buildJsonObject {
                put("type", "selector")
                put("tag", GROUP_TAG)
                putJsonArray("outbounds") {
                    add(AUTO_TAG)
                    tags.forEach { add(it) }
                }
                put("default", defaultTag)
                put("interrupt_exist_connections", false)
            },
        )
        if (nodes.isNotEmpty()) {
            add(urltestOutbound(AUTO_TAG, tags))
        }
        // node outbounds (shadow-tls detours referenced inline)
        val usedTags = mutableSetOf<String>()
        val extras = mutableListOf<JsonElement>()
        nodes.zip(tags).forEach { (node, tag) ->
            val detourTag: String?
            if (node.shadowTls != null && node.type == NodeType.VMESS) {
                var stTag = "$tag-shadowtls"
                var i = 2
                while (!usedTags.add(stTag)) {
                    stTag = "$tag-shadowtls-${i++}"
                }
                detourTag = stTag
                // the detour dials the same server, so it resolves it the same way
                extras.add(
                    buildShadowTlsOutbound(node, stTag).resolvingServerThrough(serverDns.resolverByTag[tag]),
                )
            } else {
                detourTag = null
            }
            add(nodeToOutbound(node, tag, detourTag).resolvingServerThrough(serverDns.resolverByTag[tag]))
        }
        extras.forEach { add(it) }
        // referenced by the LAN route rule below
        add(buildJsonObject { put("type", "direct"); put("tag", DIRECT_TAG) })
    }

    private fun urltestOutbound(tag: String, members: List<String>): JsonObject = buildJsonObject {
        put("type", "urltest")
        put("tag", tag)
        putJsonArray("outbounds") { members.forEach { add(it) } }
        put("url", URLTEST_URL)
        put("interval", URLTEST_INTERVAL)
        put("tolerance", URLTEST_TOLERANCE)
        put("idle_timeout", URLTEST_IDLE_TIMEOUT)
    }

    /**
     * The subscription declares a private resolver for this node's server
     * ([ProxyNode.serverDns]): the outbound resolves its own server address
     * through that DNS server instead of the app's default. A per-outbound
     * `domain_resolver` is honored ahead of the legacy `outbound: any` DNS
     * rule below.
     */
    private fun JsonObject.resolvingServerThrough(resolverTag: String?): JsonObject =
        if (resolverTag == null) {
            this
        } else {
            JsonObject(toMutableMap().apply { put("domain_resolver", JsonPrimitive(resolverTag)) })
        }

    // ---- dns / route ----

    /**
     * Minimal DNS — exactly enough for Android TUN to resolve reliably.
     *
     * - `dns-local` (system resolver) answers queries raised while dialling an
     *   outbound, i.e. resolving a node's own server domain. Without it a
     *   remote-only resolver would have to resolve the proxy through the proxy.
     * - `dns-remote` (DoH through the selector) answers application queries, so
     *   lookups are not leaked to the underlying network.
     *
     * No CN/overseas split, no geo rule sets, no ad blocking, no user-defined
     * hosts policy. A subscription-pinned node server address is the one extra:
     * it is the address the airport's own document declares, not app policy.
     */
    private fun kotlinx.serialization.json.JsonObjectBuilder.buildDns(serverDns: ServerDnsWire.Singbox) {
        // The hosts layer: node server addresses the subscription pins outright
        // (a pinned server needs no resolver). There are no user DNS overrides
        // in this minimal generator — the app does not own DNS policy.
        val hostsRows = linkedMapOf<String, String>()
        for ((server, address) in serverDns.pinned) hostsRows.putIfAbsent(server, address)
        putJsonArray("servers") {
            add(
                buildJsonObject {
                    put("tag", "dns-local")
                    put("type", "local")
                },
            )
            add(
                buildJsonObject {
                    put("tag", "dns-remote")
                    put("type", "https")
                    put("server", "1.1.1.1")
                    put("detour", GROUP_TAG)
                },
            )
            // Direct mode needs its own DoH transport: a DNS server's `detour` is
            // what actually chooses the dialer, and `dns-remote` detours to the
            // selector. A DNS rule's `outbound` field is a MATCH condition
            // (`route/rule/rule_dns.go` builds an OutboundRule from it, the same
            // item the route rules use), not an action - setting it to `direct`
            // never changed where the query was dialled from. The action is
            // `server`; therefore Direct mode selects a server whose own detour is
            // `direct`.
            add(
                buildJsonObject {
                    put("tag", "dns-remote-direct")
                    put("type", "https")
                    put("server", "1.1.1.1")
                    put("detour", DIRECT_TAG)
                },
            )
            if (hostsRows.isNotEmpty()) {
                add(
                    buildJsonObject {
                        put("tag", DNS_HOSTS_TAG)
                        put("type", "hosts")
                        putJsonObject("predefined") {
                            hostsRows.forEach { (domain, address) -> put(domain, address) }
                        }
                    },
                )
            }
            // one DNS server per resolver the node outbounds point at; a resolver
            // named by a hostname bootstraps through the system-local server.
            serverDns.servers.forEach { add(singboxResolverServer(it)) }
        }
        putJsonArray("rules") {
            // Subscription-pinned server addresses answer ahead of everything
            // else, as the hosts layer is meant to.
            if (hostsRows.isNotEmpty()) {
                add(
                    buildJsonObject {
                        putJsonArray("domain") {
                            hostsRows.keys.forEach { add(it) }
                        }
                        put("server", DNS_HOSTS_TAG)
                    },
                )
            }
            // Bootstrap first: a DoH server whose address is a domain must resolve
            // through the system resolver, not through itself.
            add(
                buildJsonObject {
                    put("outbound", "any")
                    put("server", "dns-local")
                },
            )
            // Direct mode must not resolve through the proxy.
            //
            // `dns-remote` detours to the selector unconditionally, and `dns.final`
            // is `dns-remote`. Without this rule, switching to Direct changed the
            // route of every connection while every lookup still went out over the
            // proxy - and, worse, dialling the DoH server through the selector is
            // itself enough to keep a proxy connection alive, so "直连" traffic
            // could still be observed from the node.
            //
            // The action is `server` (the DNS transport), not `outbound` (a match
            // condition), so Direct mode switches to the transport whose detour is
            // `direct`. Rule and Global keep `dns-remote` / `dns.final`, so their
            // DNS policy is unchanged.
            add(
                buildJsonObject {
                    put("clash_mode", CLASH_MODE_DIRECT)
                    put("server", "dns-remote-direct")
                },
            )
        }
        put("final", "dns-remote")
        put("strategy", "prefer_ipv4")
        put("independent_cache", true)
    }

    /**
     * A subscription resolver as sing-box DNS server JSON, bootstrapped through
     * this generator's `dns-local` instead of the full generator's `dns-cn`:
     * the minimal config has no CN DNS server, and a hostname-addressed resolver
     * still needs a resolver for its own address.
     */
    private fun singboxResolverServer(server: JsonObject): JsonObject {
        val resolver = server["domain_resolver"] as? JsonPrimitive ?: return server
        if (resolver.content != ServerDnsWire.BOOTSTRAP_TAG) return server
        return buildJsonObject {
            server.forEach { (key, value) -> put(key, value) }
            put("domain_resolver", "dns-local")
        }
    }

    /**
     * Minimal route: sniff, hand DNS to the DNS module, keep the LAN out of the
     * tunnel, let the routing mode override, send everything else to the
     * selector.
     *
     * No geo rule sets, no CN bypass, no overseas rule, no ad blocking and no
     * user-defined domain rules.
     *
     * ## Why the mode rules are here, and why in this position
     *
     * The kernel's mode is bare state: it only changes traffic because a rule
     * matches on it. A rule carrying nothing but `clash_mode` is *disabled* while
     * another mode is active (`rule.ClashModeItem.Match` returns false), so these
     * two rules are inert in Rule mode and the paths below them are exactly the
     * ones this generator produced before.
     *
     * Position is forced by the router's own action semantics
     * (`route/route.go`): a rule whose action is `sniff` or `resolve` runs its
     * action and the loop CONTINUES, while `route`, `reject` and `hijack-dns`
     * stop the search. The two mode rules use `outbound`, i.e. `route`, so they
     * must sit after `sniff` (or nothing is ever sniffed in Global/Direct) and
     * after `hijack-dns` (so DNS is still answered by the DNS module in every
     * mode). Because a `route` action ends the search, they must also sit before
     * the LAN rule - otherwise that rule's unconditional `ip_is_private` match
     * would consume the traffic first and Direct could never reach the public
     * internet through this generator.
     *
     * ## Global and the LAN
     *
     * The LAN `route_exclude_address` ranges on the TUN stay in force in every
     * mode. Those packets never enter sing-box at all, so the Global rule cannot
     * and does not capture them: "LAN stays reachable" is a property of the
     * tunnel, deliberately independent of the routing mode.
     *
     * The mode rules are deliberately written against [GROUP_TAG] and
     * [DIRECT_TAG] - the same two outbounds the LAN rule and `final` already use -
     * so the mode machinery adds no outbound dependency that a config could
     * reference and not have.
     */
    private fun kotlinx.serialization.json.JsonObjectBuilder.buildRoute(laneAccounts: List<String>) {
        putJsonArray("rules") {
            add(buildJsonObject { put("action", "sniff") })
            // One rule per node: the lane's account for a node leaves through
            // that node, whatever the routing mode, LAN rule or route.final say.
            // Only emitted when the config carries a probe lane.
            for (tag in laneAccounts) {
                add(
                    buildJsonObject {
                        putJsonArray("inbound") { add(ProbeLane.INBOUND_TAG) }
                        putJsonArray("auth_user") { add(tag) }
                        put("outbound", tag)
                    },
                )
            }
            add(
                buildJsonObject {
                    put("protocol", "dns")
                    put("action", "hijack-dns")
                },
            )
            add(
                buildJsonObject {
                    put("clash_mode", CLASH_MODE_DIRECT)
                    put("outbound", DIRECT_TAG)
                },
            )
            add(
                buildJsonObject {
                    put("clash_mode", CLASH_MODE_GLOBAL)
                    put("outbound", GROUP_TAG)
                },
            )
            add(
                buildJsonObject {
                    put("ip_is_private", true)
                    put("outbound", DIRECT_TAG)
                },
            )
        }
        put("final", GROUP_TAG)
        put("auto_detect_interface", true)
    }

    // ---- node → outbound (protocol conversion only) ----

    private fun buildShadowTlsOutbound(node: ProxyNode, tag: String): JsonObject = buildJsonObject {
        put("type", "shadowtls")
        put("tag", tag)
        put("server", node.server)
        put("server_port", node.port)
        put("version", node.shadowTls?.version ?: 3)
        node.shadowTls?.password?.let { put("password", it) }
        putJsonObject("tls") {
            put("enabled", true)
            put("server_name", node.shadowTls?.sni ?: node.sni ?: node.server)
        }
    }

    fun nodeToOutbound(node: ProxyNode, tag: String, shadowTlsDetour: String? = null): JsonObject = buildJsonObject {
        put("tag", tag)
        if (shadowTlsDetour != null) put("detour", shadowTlsDetour)
        when (node.type) {
            NodeType.SHADOWSOCKS -> {
                put("type", "shadowsocks")
                put("server", node.server)
                put("server_port", node.port)
                put("method", node.method ?: "aes-256-gcm")
                node.password?.let { put("password", it) }
                if (node.plugin != null) {
                    put("plugin", node.plugin)
                    node.pluginOpts?.let { opts ->
                        putJsonObject("plugin_opts") {
                            opts.forEach { (k, v) -> put(k, v) }
                        }
                    }
                }
            }

            NodeType.VMESS -> {
                put("type", "vmess")
                put("server", node.server)
                put("server_port", node.port)
                put("uuid", node.uuid ?: "")
                put("security", node.security ?: "auto")
                put("alter_id", node.alterId ?: 0)
                buildTls(this, node)
                buildTransport(this, node)
            }

            NodeType.VLESS -> {
                put("type", "vless")
                put("server", node.server)
                put("server_port", node.port)
                put("uuid", node.uuid ?: "")
                node.flow?.let { put("flow", it) }
                buildTls(this, node)
                buildTransport(this, node)
            }

            NodeType.TROJAN -> {
                put("type", "trojan")
                put("server", node.server)
                put("server_port", node.port)
                put("password", node.password ?: "")
                buildTls(this, node)
                buildTransport(this, node)
            }

            NodeType.HYSTERIA2 -> {
                put("type", "hysteria2")
                put("server", node.server)
                put("server_port", node.port)
                node.password?.let { put("password", it) }
                node.hy2ObfsPassword?.let {
                    putJsonObject("obfs") {
                        put("type", "salamander")
                        put("password", it)
                    }
                }
                node.upMbps?.let { put("up_mbps", it) }
                node.downMbps?.let { put("down_mbps", it) }
                putJsonObject("tls") {
                    put("enabled", true)
                    node.sni?.let { put("server_name", it) } ?: put("server_name", node.server)
                    put("insecure", node.insecure ?: false)
                    node.alpn?.let { alpn -> putJsonArray("alpn") { alpn.forEach { add(it) } } }
                }
            }

            NodeType.TUIC -> {
                put("type", "tuic")
                put("server", node.server)
                put("server_port", node.port)
                node.uuid?.let { put("uuid", it) }
                node.password?.let { put("password", it) }
                node.congestionControl?.let { put("congestion_control", it) }
                node.udpRelayMode?.let { put("udp_relay_mode", it) }
                node.reduceRtt?.let { put("reduce_rtt", it) }
                putJsonObject("tls") {
                    put("enabled", true)
                    node.sni?.let { put("server_name", it) } ?: put("server_name", node.server)
                    put("insecure", node.insecure ?: false)
                    node.alpn?.let { alpn -> putJsonArray("alpn") { alpn.forEach { add(it) } } }
                }
            }

            NodeType.SOCKS -> {
                put("type", "socks")
                put("server", node.server)
                put("server_port", node.port)
                put("version", "5")
                node.username?.let { put("username", it) }
                node.password?.let { put("password", it) }
                if (node.tls) buildTls(this, node)
            }

            NodeType.HTTP -> {
                put("type", "http")
                put("server", node.server)
                put("server_port", node.port)
                node.username?.let { put("username", it) }
                node.password?.let { put("password", it) }
                if (node.tls) buildTls(this, node)
            }

            NodeType.WIREGUARD -> {
                put("type", "wireguard")
                put("server", node.server)
                put("server_port", node.port)
                putJsonArray("local_address") {
                    (node.wireguard?.localAddress ?: listOf("172.16.0.2/32")).forEach { add(it) }
                }
                put("private_key", node.wireguard?.privateKey ?: "")
                node.wireguard?.peerPublicKey?.let { put("peer_public_key", it) }
                node.wireguard?.preSharedKey?.let { put("pre_shared_key", it) }
                node.wireguard?.reserved?.let { reserved ->
                    putJsonArray("reserved") { reserved.forEach { add(it) } }
                }
                node.wireguard?.mtu?.let { put("mtu", it) }
            }

            NodeType.ANYTLS -> {
                put("type", "anytls")
                put("server", node.server)
                put("server_port", node.port)
                node.password?.let { put("password", it) }
                putJsonObject("tls") {
                    put("enabled", true)
                    node.sni?.let { put("server_name", it) } ?: put("server_name", node.server)
                    put("insecure", node.insecure ?: false)
                }
            }

            NodeType.SSH -> {
                put("type", "ssh")
                put("server", node.server)
                put("server_port", node.port)
                node.sshUser?.let { put("user", it) }
                node.sshKey?.let { put("private_key", it) }
                node.password?.let { put("password", it) }
            }

            NodeType.UNKNOWN -> put("type", "direct")
        }
    }

    private fun buildTls(obj: kotlinx.serialization.json.JsonObjectBuilder, node: ProxyNode) {
        if (!node.tls && node.reality == null) return
        obj.putJsonObject("tls") {
            put("enabled", true)
            val sni = node.sni ?: node.server
            put("server_name", sni)
            put("insecure", node.insecure ?: false)
            node.alpn?.let { alpn -> putJsonArray("alpn") { alpn.forEach { add(it) } } }
            if (node.fingerprint != null) {
                putJsonObject("utls") {
                    put("enabled", true)
                    put("fingerprint", node.fingerprint)
                }
            }
            node.reality?.let { reality ->
                if (reality.publicKey.isNotBlank()) {
                    putJsonObject("reality") {
                        put("enabled", true)
                        put("public_key", reality.publicKey)
                        reality.shortId?.let { put("short_id", it) }
                    }
                }
            }
        }
    }

    private fun buildTransport(obj: kotlinx.serialization.json.JsonObjectBuilder, node: ProxyNode) {
        when (node.network) {
            "ws" -> obj.putJsonObject("transport") {
                put("type", "ws")
                put("path", node.wsPath ?: "/")
                node.headers?.let { headers ->
                    putJsonObject("headers") {
                        headers.forEach { (k, v) -> put(k, v) }
                    }
                }
            }

            "grpc" -> obj.putJsonObject("transport") {
                put("type", "grpc")
                node.grpcServiceName?.let { put("service_name", it) }
            }

            "h2", "http" -> obj.putJsonObject("transport") {
                put("type", "http")
                node.httpPath?.let { put("path", it) }
                node.httpHost?.let { hosts ->
                    putJsonArray("host") { hosts.forEach { add(it) } }
                }
            }
        }
    }

    // ---- helpers ----

    private fun dedupeTags(nodes: List<ProxyNode>): List<String> {
        val used = mutableSetOf<String>()
        return nodes.map { node ->
            var base = node.name.trim().ifBlank { "${node.server}:${node.port}" }
            base = base.replace(Regex("[\\r\\n\"\\\\]"), " ").trim()
            var tag = base
            var index = 2
            while (tag in used || tag in RESERVED_TAGS) {
                tag = "$base ($index)"
                index++
            }
            used.add(tag)
            tag
        }
    }

    fun tagsFor(nodes: List<ProxyNode>): List<String> = dedupeTags(nodes)

    fun tagFor(nodes: List<ProxyNode>, nodeId: String): String? {
        val tags = dedupeTags(nodes)
        val index = nodes.indexOfFirst { it.id == nodeId }
        return if (index >= 0) tags[index] else null
    }
}
