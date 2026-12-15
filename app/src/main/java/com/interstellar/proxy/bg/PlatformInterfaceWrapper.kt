package com.interstellar.proxy.bg

import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.system.OsConstants
import android.util.Log
import androidx.annotation.RequiresApi
import io.nekohasekai.libbox.AutoRedirectHandlerRef
import io.nekohasekai.libbox.AutoRedirectSession
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceTypeCellular
import io.nekohasekai.libbox.InterfaceTypeEthernet
import io.nekohasekai.libbox.InterfaceTypeOther
import io.nekohasekai.libbox.InterfaceTypeWIFI
import io.nekohasekai.libbox.InterfaceUpdateListenerRef
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListenerRef
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import com.interstellar.proxy.InterstellarApplication
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface as JavaNetworkInterface
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface

interface PlatformInterfaceWrapper : PlatformInterface {
    // libbox 0.1.61 added underAppStore(): the platform interface now asks whether the host runs
    // inside an app-store sandbox. Satelite is distributed as a GitHub APK, never through a store,
    // so every service answers false. Without this the two Service classes no longer satisfy
    // PlatformInterface and the release build stops at :app:compileDebugKotlin.
    override fun underAppStore(): Boolean = false

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
    }

    override fun openTun(options: TunOptions): Int {
        error("invalid argument")
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): ConnectionOwner {
        val uid = InterstellarApplication.connectivity.getConnectionOwnerUid(
            ipProtocol,
            InetSocketAddress(sourceAddress, sourcePort),
            InetSocketAddress(destinationAddress, destinationPort),
        )
        if (uid == Process.INVALID_UID) error("android: connection owner not found")
        val packages = InterstellarApplication.packageManager.getPackagesForUid(uid)
        return ConnectionOwner(
            userId = uid,
            userName = packages?.firstOrNull() ?: "",
            processPath = "",
            processPaths = emptyList(),
            androidPackageNames = packages?.toList() ?: emptyList(),
        )
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListenerRef?) {
        if (listener == null) return
        // Register this core's own listener. A teardown of another core can only remove
        // the object it was handed, so a handover between cores (headless ProxyService
        // <-> VPNService) can no longer leave the live core unsubscribed.
        DefaultNetworkMonitor.addListener(listener)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListenerRef?) {
        if (listener != null) {
            DefaultNetworkMonitor.removeListener(listener)
        }
    }

    override fun getInterfaces(): List<LibboxNetworkInterface> {
        val networks = InterstellarApplication.connectivity.allNetworks
        val networkInterfaces = JavaNetworkInterface.getNetworkInterfaces().toList()
        val interfaces = mutableListOf<LibboxNetworkInterface>()
        for (network in networks) {
            val linkProperties =
                InterstellarApplication.connectivity.getLinkProperties(network) ?: continue
            val networkCapabilities =
                InterstellarApplication.connectivity.getNetworkCapabilities(network) ?: continue
            val name = linkProperties.interfaceName ?: continue
            val networkInterface = networkInterfaces.find { it.name == name } ?: continue
            val dnsServer = linkProperties.dnsServers.mapNotNull { it.hostAddress }
            val gateway =
                linkProperties.routes
                    .filter { it.destination.prefixLength == 0 }
                    .mapNotNull { it.gateway }
                    .filterNot { it.isAnyLocalAddress }
                    .mapNotNull { it.hostAddress }
            val type =
                when {
                    networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> InterfaceTypeWIFI
                    networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> InterfaceTypeCellular
                    networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> InterfaceTypeEthernet
                    else -> InterfaceTypeOther
                }
            var mtu = 0
            runCatching {
                mtu = networkInterface.mtu
            }.onFailure {
                Log.e("PlatformInterface", "failed to get mtu for interface $name", it)
            }
            val addresses = networkInterface.interfaceAddresses.map { it.toPrefix() }
            var dumpFlags = 0
            if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                dumpFlags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            }
            if (networkInterface.isLoopback) {
                dumpFlags = dumpFlags or OsConstants.IFF_LOOPBACK
            }
            if (networkInterface.isPointToPoint) {
                dumpFlags = dumpFlags or OsConstants.IFF_POINTOPOINT
            }
            if (networkInterface.supportsMulticast()) {
                dumpFlags = dumpFlags or OsConstants.IFF_MULTICAST
            }
            val metered =
                !networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            interfaces.add(
                LibboxNetworkInterface(
                    index = networkInterface.index,
                    mtu = mtu,
                    name = name,
                    addresses = addresses,
                    flags = dumpFlags,
                    type = type,
                    dnsServer = dnsServer,
                    dnsSearchDomain = emptyList(),
                    gateway = gateway,
                    metered = metered,
                ),
            )
        }
        return interfaces
    }

    override fun underNetworkExtension(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    override fun clearDNSCache() {
    }

    override fun readWIFIState(): WIFIState {
        @Suppress("DEPRECATION")
        val wifiInfo = InterstellarApplication.wifiManager.connectionInfo ?: return WIFIState("", "")
        var ssid = wifiInfo.ssid ?: ""
        if (ssid == "<unknown ssid>") {
            return WIFIState("", "")
        }
        if (ssid.startsWith("\"") && ssid.endsWith("\"")) {
            ssid = ssid.substring(1, ssid.length - 1)
        }
        return WIFIState(ssid, wifiInfo.bssid ?: "")
    }

    override fun localDNSTransport(): LocalDNSTransport? = LocalResolver

    override fun usePlatformShell(): Boolean = false

    override fun checkPlatformShell() = error("not supported")

    override fun startNeighborMonitor(listener: NeighborUpdateListenerRef?) {
        // not supported on interstellar-android
    }

    override fun closeNeighborMonitor(listener: NeighborUpdateListenerRef?) {
        // not supported on interstellar-android
    }

    override fun createBridge(options: BridgeOptions): BridgeSession = error("not supported")

    override fun openShellSession(
        user: PlatformUser,
        command: String,
        environ: List<String>,
        term: String,
        rows: Int,
        cols: Int,
    ): ShellSession = error("not supported")

    override fun readSystemSSHHostKey(): String = error("not supported")

    override fun lookupSFTPServer(): String = error("not supported")

    override fun tailscaleHostname(): String = android.provider.Settings.Global.getString(
        InterstellarApplication.application.contentResolver,
        android.provider.Settings.Global.DEVICE_NAME,
    )?.takeIf { it.isNotBlank() }
        ?: "${Build.MANUFACTURER} ${Build.MODEL}"

    override fun usePlatformBridge(): Boolean = false

    /**
     * Android has no auto-redirect path: the core's auto-redirect needs
     * nftables/TPROXY privileges that a VpnService app does not have. The
     * fork's own platformInterfaceStub answers exactly this way, so sing-box
     * falls back to its internal implementation and tun auto_route keeps
     * working through the fd we hand it in openTun().
     */
    override fun usePlatformAutoRedirect(): Boolean = false

    override fun createAutoRedirect(
        options: ByteArray,
        handler: AutoRedirectHandlerRef?,
    ): AutoRedirectSession = error("not supported")

    override fun lookupUser(username: String): PlatformUser = error("not supported")

    override fun registerMyInterface(name: String) {
    }

    private fun InterfaceAddress.toPrefix(): String = if (address is Inet6Address) {
        "${Inet6Address.getByAddress(address.address).hostAddress}/$networkPrefixLength"
    } else {
        "${address.hostAddress}/$networkPrefixLength"
    }
}
