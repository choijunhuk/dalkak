package app.dalkak.engine.market

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
    fun numericLastLabelMeansStrictDottedDecimalIpv4() {
        assertEquals("1.2.3.4", host("http://1.2.3.4:80/"))
        assertEquals("255.255.255.255", host("http://255.255.255.255/"))
        listOf("http://2130706433/", "http://0x7f.0.0.1/", "http://0x7f000001/", "http://127.1/", "http://0177.0.0.1/", "http://127.0.0.01/",
            "http://256.1.1.1/", "http://1.2.3.4.5/", "http://a.123/", "http://a.0x1/", "http://1.2.3/").forEach { assertNull(host(it), it) }
        assertEquals("a.example.com", host("http://a.example.com/")) // digits elsewhere are fine
        assertEquals("1a.2b.com", host("http://1a.2b.com/"))
    }

    @Test
    fun ipv6IsCanonicalAndMappedAddressesAreRefused() {
        assertEquals("[2001:db8::1]", host("http://[2001:db8:0:0::1]/"))
        assertEquals("[2001:db8::1]", host("http://[2001:0DB8:0000:0000:0000:0000:0000:0001]/"))
        assertEquals("[::1]", host("http://[0:0:0:0:0:0:0:1]/"))
        assertEquals("[::]", host("http://[::]/"))
        assertEquals("[1::]", host("http://[1:0:0:0:0:0:0:0]/"))
        assertEquals("[2001:db8::2:1]", host("http://[2001:db8:0:0:0:0:2:1]/"))
        assertEquals("[2001:db8:0:1:1:1:1:1]", host("http://[2001:db8:0:1:1:1:1:1]/")) // one zero group is not compressed
        assertEquals("[1:0:0:2::3]", host("http://[1:0:0:2:0:0:0:3]/")) // the longest run is compressed
        assertEquals("[1::2:0:0:3]", host("http://[1:0:0:0:2:0:0:3]/")) // equal runs: the first is compressed
        assertNull(host("http://[::ffff:127.0.0.1]/"))
        assertNull(host("http://[::ffff:7f00:1]/"))
        assertNull(host("http://[::127.0.0.1]/"))
        assertNull(host("http://[1:2:3:4:5:6:7:8:9]/"))
        assertNull(host("http://[1::2::3]/"))
        assertNull(host("http://[:::1]/"))
        assertNull(host("http://[12345::1]/"))
    }

    @Test
    fun hostsThatIdnaVersionsReadDifferentlyHaveNoDomain() {
        assertNull(host("http://faß.de/"))
        assertNull(host("http://FAẞ.de/"))
        assertNull(host("http://σς.example/"))
        assertNull(host("http://a‍b.com/"))
        assertNull(host("http://example。com/"))
        assertNull(host("http://example．com/"))
        assertNull(host("http://example｡com/"))
    }

    @Test
    fun privateHostsAreRecognized() {
        listOf("127.0.0.1", "127.255.0.1", "10.0.0.1", "172.16.0.1", "172.31.255.255", "192.168.0.1", "169.254.1.1", "0.0.0.0",
            "localhost", "x.local", "[::1]", "[::]", "[fc00::1]", "[fdff::1]", "[fe80::1]", "[febf::1]").forEach { assertTrue(MarketDomains.isPrivate(it), it) }
        listOf("172.15.0.1", "172.32.0.1", "192.167.0.1", "169.253.0.1", "11.0.0.1", "example.com", "locale", "xlocal", "[2001:db8::1]", "[fec0::1]", "[::2]")
            .forEach { assertFalse(MarketDomains.isPrivate(it), it) }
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
