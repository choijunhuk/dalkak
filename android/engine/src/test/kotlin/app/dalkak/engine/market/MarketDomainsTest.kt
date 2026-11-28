package app.dalkak.engine.market

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MarketDomainsTest {
    private fun host(url: String) = MarketDomains.normalize(url)

    @Test
    fun userInfoIsDroppedSoTheRealHostShows() {
        assertEquals("evil.com", host("https://good.com@evil.com/"))
        assertEquals("evil.com", host("https://good.com:pw@evil.com"))
        assertEquals("evil.com", host("https://good.com%2f@evil.com/"))
        assertEquals("evil.com", host("https://evil.com/path@good.com"))
    }

    @Test
    fun caseTrailingDotAndPortAreNormalized() {
        assertEquals("ex.com", host("HTTPS://Ex.COM.:8443/x"))
        assertEquals("ex.com", host("http://EX.com"))
        assertEquals("ex.com", host("http://ex.com:/"))
        assertEquals("ex.com", host("http://ex.com?x=1"))
        assertEquals("ex.com", host("http://ex.com#frag"))
    }

    @Test
    fun internationalNamesBecomePunycode() {
        assertEquals("xn--bcher-kva.de", host("http://bücher.de"))
        assertEquals("xn--bcher-kva.de", host("http://BÜCHER.de"))
        assertEquals("xn--bcher-kva.de", host("http://xn--bcher-kva.de"))
    }

    @Test
    fun ipv6KeepsBracketsAndLowercase() {
        assertEquals("[::1]", host("http://[::1]/"))
        assertEquals("[2001:db8::1]", host("http://[2001:DB8::1]:8080/p"))
        assertNull(host("http://[::1"))
        assertNull(host("http://[::1]x/"))
        assertNull(host("http://[::1%25eth0]/"))
        assertNull(host("http://[zz]/"))
    }

    @Test
    fun otherSchemesAndBrokenUrlsHaveNoDomain() {
        assertNull(host("ftp://x"))
        assertNull(host("ftp://x.com/"))
        assertNull(host("javascript:alert(1)"))
        assertNull(host("intent://x#Intent;end"))
        assertNull(host("//x.com/"))
        assertNull(host("x.com"))
        assertNull(host(""))
        assertNull(host("http://"))
        assertNull(host("http:///x"))
        assertNull(host("http://:80/"))
        assertNull(host("http://a..b/"))
        assertNull(host("http://.a.com/"))
        assertNull(host("http://a.com../"))
    }

    @Test
    fun anythingAParserCouldReadTwoWaysIsRejected() {
        assertNull(host("https://a.com@b.com@c.com/"))
        assertNull(host("http://a.com\\@b.com/"))
        assertNull(host("http://a.com\\b.com/"))
        assertNull(host("http://a.com b.com/"))
        assertNull(host("http://a.com\n.evil.com/"))
        assertNull(host(" http://a.com/"))
        assertNull(host("http://a.com:80:80/"))
        assertNull(host("http://a.com:8o/"))
        assertNull(host("http://a%2ecom/"))
        assertNull(host("http://a.com%00.evil.com/"))
    }
}
