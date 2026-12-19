package com.webdroid.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

object NetworkDiscovery {
    private const val TAG = "NetworkDiscovery"
    const val DISCOVERY_PORT = 54325

    @Volatile private var cachedIp: String? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun getCachedIp(): String? = cachedIp

    private fun acquireMulticastLock(context: Context) {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (multicastLock == null && wm != null) {
                multicastLock = wm.createMulticastLock("webdroid_discovery_lock").apply {
                    setReferenceCounted(true)
                    acquire()
                }
                Log.i(TAG, "MulticastLock acquired")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire MulticastLock: ${e.message}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
                Log.i(TAG, "MulticastLock released")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not release MulticastLock: ${e.message}")
        } finally {
            multicastLock = null
        }
    }

    fun getLocalWifiIpAddress(context: Context): String? {
        // 1. Try ConnectivityManager specifically looking for TRANSPORT_WIFI
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                for (network in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(network)
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        val lp = cm.getLinkProperties(network)
                        for (la in lp?.linkAddresses ?: emptyList()) {
                            val addr = la.address
                            if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                                val ip = addr.hostAddress
                                cachedIp = ip
                                return ip
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        // 2. Try network interfaces preferring 'wlan'
        try {
            val interfaces = java.util.Collections.list(NetworkInterface.getNetworkInterfaces())
            // First pass: wlan interfaces
            for (intf in interfaces) {
                if (intf.isUp && !intf.isLoopback && intf.name.startsWith("wlan", ignoreCase = true)) {
                    for (addr in java.util.Collections.list(intf.inetAddresses)) {
                        if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                            val ip = addr.hostAddress
                            cachedIp = ip
                            return ip
                        }
                    }
                }
            }
            // Second pass: any other active non-loopback IPv4 (excluding carrier interfaces like rmnet)
            for (intf in interfaces) {
                if (intf.isUp && !intf.isLoopback && !intf.name.startsWith("rmnet", ignoreCase = true)) {
                    for (addr in java.util.Collections.list(intf.inetAddresses)) {
                        if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                            val ip = addr.hostAddress
                            cachedIp = ip
                            return ip
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return cachedIp
    }

    suspend fun startDiscoveryResponder(
        context: Context,
        isConnected: () -> Boolean = { false }
    ) = withContext(Dispatchers.IO) {
        var socket: DatagramSocket? = null
        try {
            acquireMulticastLock(context)
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(DISCOVERY_PORT))
            }
            val buffer = ByteArray(1024)
            Log.i(TAG, "UDP Discovery responder started on port $DISCOVERY_PORT")

            // Periodic beacon so desktop discovers phone proactively while idle
            val beaconJob = launch {
                while (isActive) {
                    if (!isConnected()) {
                        try {
                            val ip = getLocalWifiIpAddress(context)
                            if (ip != null) {
                                val model = Build.MODEL.replace(":", "_").replace(" ", "_")
                                val beaconMsg = "WEBDROID_BEACON:$ip:$model:54321:54322\n".toByteArray()
                                val broadcastAddr = InetAddress.getByName("255.255.255.255")
                                val beaconPacket = DatagramPacket(beaconMsg, beaconMsg.size, broadcastAddr, DISCOVERY_PORT)
                                socket?.send(beaconPacket)
                            }
                        } catch (_: Exception) {}
                    }
                    delay(2500)
                }
            }

            while (isActive) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val msg = String(packet.data, 0, packet.length).trim()
                    if (msg == "WEBDROID_WAKEUP" || msg.startsWith("WEBDROID_WAKEUP")) {
                        try {
                            val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                            val wl = pm?.newWakeLock(
                                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                                "WebDroid:RemoteWakeup"
                            )
                            wl?.acquire(3000)

                            val intent = android.content.Intent(context, MainActivity::class.java).apply {
                                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                            }
                            context.startActivity(intent)
                            Log.i(TAG, "WEBDROID_WAKEUP: Launched MainActivity from remote signal")
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not launch MainActivity on wakeup: ${e.message}")
                        }
                    } else if (msg == "WEBDROID_DISCOVER" || msg.startsWith("WEBDROID_DISCOVER")) {
                        val ip = getLocalWifiIpAddress(context) ?: packet.address?.hostAddress ?: "127.0.0.1"
                        val model = Build.MODEL.replace(":", "_").replace(" ", "_")
                        val responseText = "WEBDROID_DEVICE:$ip:$model:54321:54322\n"
                        val responseBytes = responseText.toByteArray()
                        val responsePacket = DatagramPacket(
                            responseBytes,
                            responseBytes.size,
                            packet.address,
                            packet.port
                        )
                        socket.send(responsePacket)
                        Log.i(TAG, "Sent discovery reply to ${packet.address}:${packet.port} ($ip)")
                    }
                } catch (e: Exception) {
                    if (!isActive) break
                }
            }
            beaconJob.cancel()
        } catch (e: Exception) {
            Log.w(TAG, "UDP Discovery responder stopped: ${e.message}")
        } finally {
            try { socket?.close() } catch (_: Exception) {}
            releaseMulticastLock()
        }
    }
}
