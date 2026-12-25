package com.readershell.ebook

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ResendTest {
    @Test fun triesUntilNothingWaitsAndCanStartAgain() {
        val tries = AtomicInteger()
        val resend = Resend(CoroutineScope(Dispatchers.IO), first = 5, longest = 20) { tries.incrementAndGet() % 3 != 0 }
        resend.start(); Thread.sleep(300)
        assertEquals(3, tries.get())
        resend.start(); Thread.sleep(300)
        assertEquals(6, tries.get())
    }
}
