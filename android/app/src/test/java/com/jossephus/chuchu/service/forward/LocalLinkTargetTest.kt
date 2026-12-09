package com.jossephus.chuchu.service.forward

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LocalLinkTargetTest {
    private fun parse(url: String): LocalLinkTarget {
        val target = LocalLinkTarget.parse(url)
        assertNotNull(url, target)
        return target!!
    }

    @Test
    fun localhostKeepsUrlWhenSamePortIsFree() {
        val target = parse("http://localhost:3000/app?x=1#top")
        assertEquals("localhost", target.dialHost)
        assertEquals(3000, target.port)
        assertEquals("http://localhost:3000/app?x=1#top", target.urlForLocalPort(3000))
        assertEquals("localhost:3000", target.label)
    }

    @Test
    fun rewritesPortWhenForwardListensElsewhere() {
        val target = parse("http://user@localhost:3000/a%20b?q=%2F")
        assertEquals("http://user@localhost:41234/a%20b?q=%2F", target.urlForLocalPort(41234))
    }

    @Test
    fun schemeDefaultPortIsUsedAndMadeExplicit() {
        val http = parse("http://localhost/")
        assertEquals(80, http.port)
        assertEquals("http://localhost:40000/", http.urlForLocalPort(40000))
        assertEquals(443, parse("https://127.0.0.1").port)
    }

    @Test
    fun ipv4LoopbackIsDialedAsWritten() {
        val target = parse("http://127.0.0.1:8080/")
        assertEquals("127.0.0.1", target.dialHost)
        assertEquals("http://127.0.0.1:8080/", target.urlForLocalPort(8080))
        assertEquals("127.1.2.3", parse("http://127.1.2.3:9000").dialHost)
    }

    @Test
    fun wildcardAddressOpensAsLocalhost() {
        val target = parse("http://0.0.0.0:5173/")
        assertEquals("127.0.0.1", target.dialHost)
        assertEquals("http://localhost:5173/", target.urlForLocalPort(5173))
    }

    @Test
    fun ipv6LoopbackAndLocalhostSubdomains() {
        val v6 = parse("http://[::1]:8000/")
        assertEquals("::1", v6.dialHost)
        assertEquals("http://[::1]:8000/", v6.urlForLocalPort(8000))
        val sub = parse("http://app.localhost:3000/")
        assertEquals("localhost", sub.dialHost)
        assertEquals("http://app.localhost:3000/", sub.urlForLocalPort(3000))
    }

    @Test
    fun remoteAndMalformedLinksAreNotForwarded() {
        assertNull(LocalLinkTarget.parse("https://example.com/"))
        assertNull(LocalLinkTarget.parse("http://localhost.example.com:3000/"))
        assertNull(LocalLinkTarget.parse("http://127.0.0.300/"))
        assertNull(LocalLinkTarget.parse("http://10.0.0.1:3000/"))
        assertNull(LocalLinkTarget.parse("ftp://localhost/"))
        assertNull(LocalLinkTarget.parse("http://localhost:3000/a b"))
    }
}
