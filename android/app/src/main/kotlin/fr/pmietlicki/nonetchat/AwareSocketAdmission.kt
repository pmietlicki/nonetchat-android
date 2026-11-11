package fr.pmietlicki.nonetchat

import java.net.InetAddress
import java.net.Inet6Address

/** A wildcard listening port never authorizes another LAN/VPN interface. */
internal object AwareSocketAdmission {
    fun accepts(local: InetAddress, remote: InetAddress, awareAddresses: List<InetAddress>, expectedPeer: Inet6Address? = null): Boolean {
        if (local !is Inet6Address || remote !is Inet6Address || !remote.isLinkLocalAddress) return false
        if (awareAddresses.none { it is Inet6Address && it.isLinkLocalAddress && it.address.contentEquals(local.address) }) return false
        return expectedPeer == null || expectedPeer.address.contentEquals(remote.address)
    }
}
