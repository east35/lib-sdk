package com.readershell.ebook

import org.junit.Assert.assertEquals
import org.junit.Test

class SetupAddressTest {
    @Test fun `an address is understood however the keyboard typed it`() {
        for (typed in listOf(
            "https://honlib.example.com", "https\uFF1A//honlib.example.com", "https\uFF1A\uFF0F\uFF0Fhonlib\uFF0Eexample\u3002com",
            " honlib.example.com/ ", "https: //honlib.example.com",
        )) assertEquals(typed, "https://honlib.example.com", SetupActivity.addressOf(typed))
        assertEquals("http://127.0.0.1:8798", SetupActivity.addressOf("http\uFF1A//127.0.0.1\uFF1A8798"))
    }
}
