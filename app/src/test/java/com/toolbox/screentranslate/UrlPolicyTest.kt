package com.toolbox.screentranslate

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class UrlPolicyTest {

    @Test
    fun allowsHttpsAnywhere() {
        assertNull(UrlPolicy.check("https://translate.example.com"))
        assertNull(UrlPolicy.check("https://1.2.3.4:8443/"))
    }

    @Test
    fun allowsHttpOnPrivateOnly() {
        assertNull(UrlPolicy.check("http://127.0.0.1:5000"))
        assertNull(UrlPolicy.check("http://localhost:5000"))
        assertNull(UrlPolicy.check("http://192.168.1.10:5000"))
        assertNull(UrlPolicy.check("http://10.0.0.5:5000"))
        assertNull(UrlPolicy.check("http://172.16.3.4:5000"))
        assertNull(UrlPolicy.check("http://172.31.255.1:5000"))
        assertNull(UrlPolicy.check("http://nas.local:5000"))
    }

    @Test
    fun rejectsPublicPlaintext() {
        assertNotNull(UrlPolicy.check("http://translate.example.com"))
        assertNotNull(UrlPolicy.check("http://8.8.8.8:5000"))
        assertNotNull(UrlPolicy.check("http://172.32.0.1:5000"))
        assertNotNull(UrlPolicy.check("http://172.15.0.1:5000"))
    }

    @Test
    fun rejectsJunk() {
        assertNotNull(UrlPolicy.check(""))
        assertNotNull(UrlPolicy.check("translate.example.com"))
        assertNotNull(UrlPolicy.check("ftp://x"))
        assertNotNull(UrlPolicy.check("http://user:pass@192.168.1.2:5000"))
    }
}
