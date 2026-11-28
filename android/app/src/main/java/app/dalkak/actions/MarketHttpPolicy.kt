package app.dalkak.actions

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** The macro whose run is going on, for the code a step calls. The pipeline puts it in the run's coroutine context; the delivery queue puts the macro of the request it sends. */
class RunningMacro(val id: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RunningMacro>
}

/** Test seam for the name lookup. Throws [java.net.UnknownHostException] when the name does not resolve. */
fun interface HostResolver {
    fun resolve(host: String): List<InetAddress>

    companion object {
        val SYSTEM = HostResolver { InetAddress.getAllByName(it).toList() }
    }
}

/**
 * The stricter HTTP rules for macros that came from the market (a link file exists for them). The macro's own author
 * is not held to them: only the person who installed it needs the screen's host to be the host that is reached.
 * A market macro never reaches a private or loopback host (a macro that does is refused at publishing); a host that is
 * not shown as private but resolves to one is refused when the request is made.
 *
 * ponytail: the lookup here and the connection that follows are two lookups; a name whose answer changes between them
 * (DNS rebinding) is not stopped. Closing it needs the connection to use the address checked (a custom socket factory
 * that keeps the host name for TLS), which waits for a real need.
 */
class MarketHttpPolicy(
    private val isMarketMacro: (String) -> Boolean,
    private val resolver: HostResolver = HostResolver.SYSTEM,
    /** The market blocked the macro or does not know its install: nothing of it goes out, queued or not. */
    private val isDenied: (String) -> Boolean = { false },
) {
    fun appliesTo(macroId: String?): Boolean = macroId != null && isMarketMacro(macroId)

    fun denies(macroId: String?): Boolean = macroId != null && isDenied(macroId)

    /** True when [host] (as `MarketDomains.normalize` returns it) is not shown as private but resolves to an address on the installer's machine or network. */
    fun resolvesToPrivate(host: String): Boolean =
        resolver.resolve(host.removeSurrounding("[", "]")).any(::isBlocked)

    companion object {
        /** Loopback, link local, site local, any-local, multicast, IPv6 ULA `fc00::/7` and CGNAT `100.64.0.0/10`. */
        fun isBlocked(address: InetAddress): Boolean {
            if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress ||
                address.isAnyLocalAddress || address.isMulticastAddress
            ) return true
            val bytes = address.address
            return when (address) {
                is Inet6Address -> (bytes[0].toInt() and 0xfe) == 0xfc
                is Inet4Address -> (bytes[0].toInt() and 0xff) == 100 && (bytes[1].toInt() and 0xc0) == 0x40
                else -> false
            }
        }
    }
}
