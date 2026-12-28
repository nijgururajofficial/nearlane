package app.nearlane.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Slow, because it waits past the ordinary time limit. In a class of its own so it runs beside the others. */
class IdleInteropTest : WithMacHost() {
    @Test fun writesLessOftenWhileThePhoneIsIdle() {
        val mac = MacHost()
        val phone = Phone()
        pair(mac, phone)
        phone.link.idle = true
        phone.tools.setStatus(DeviceStatus(50, false, false, "Pixel", "17", "wifi", idle = true))
        mac.await("status 50")
        // Longer than the ordinary limit.
        Thread.sleep(45_000)
        assertTrue(phone.link.state.value.link is Link.Connected)
        phone.link.idle = false
        phone.tools.setStatus(DeviceStatus(50, false, false, "Pixel", "17", "wifi", idle = false))
        mac.await("status 50")
        assertNotNull(runBlocking { phone.link.echo() })
        assertEquals(1, Regex(" connected").findAll(phone.log.export(emptyList())).count())
    }
}
