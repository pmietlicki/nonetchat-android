package fr.pmietlicki.nonetchat

import java.net.Inet4Address
import java.net.InetAddress

/** Numeric private endpoints only: never resolve a peer-supplied hostname. */
internal object HotspotEndpointPolicy {
    fun address(value: String): Inet4Address? {
        if (!Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$").matches(value)) return null
        val parts = value.split('.').map { it.toInt() }
        if (parts.any { it > 255 } || parts.joinToString(".") != value) return null
        val private = parts[0] == 10 ||
            (parts[0] == 172 && parts[1] in 16..31) ||
            (parts[0] == 192 && parts[1] == 168) ||
            (parts[0] == 169 && parts[1] == 254)
        if (!private) return null
        return InetAddress.getByAddress(parts.map { it.toByte() }.toByteArray()) as Inet4Address
    }

    fun sameSubnet(target: Inet4Address, local: Inet4Address, prefix: Int): Boolean {
        if (prefix !in 1..32) return false
        var remaining = prefix
        for (index in 0..3) {
            val bits = minOf(remaining, 8)
            val mask = (0xff shl (8 - bits)) and 0xff
            if ((target.address[index].toInt() and mask) !=
                (local.address[index].toInt() and mask)) return false
            remaining -= bits
        }
        return true
    }

    fun credentials(ssid: String, password: String): Boolean =
        ssid.isNotEmpty() && ssid.toByteArray(Charsets.UTF_8).size <= 32 &&
            ssid.none { it.code < 32 || it.code == 127 } &&
            password.length in 8..63 && password.all { it.code in 32..126 }
}
