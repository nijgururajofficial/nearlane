package app.nearlane.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pictures from the real phone code to the real Mac host. */
class VideoInteropTest : WithMacHost() {
    private fun ByteArray.sum() = fold(0) { sum, byte -> (sum + (byte.toInt() and 0xff)) % 65_521 }

    @Test fun cameraReachesTheMac() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        // Without being asked, nothing leaves the phone.
        phone.video.frame(ByteArray(100), true, 0)

        assertTrue(phone.video.offer(VideoStart.CAMERA))
        assertEquals("camera", mac.await("offered"))
        mac.tell("camera")
        assertEquals("start camera back", phone.camera.next())
        assertEquals("camera waiting - back", mac.await("watching"))
        phone.video.setState(VideoState("camera", VideoState.LIVE, facing = "back"))
        assertEquals("camera live - back", mac.await("video"))

        val large = ByteArray(700_000) { (it * 31).toByte() }
        phone.video.frame(large, true, 3)
        assertEquals("1 key=true turns=3 bytes=700000 sum=${large.sum()}", mac.await("frame"))
        // More than may be unanswered at once, so this also needs the acks to come back.
        for (n in 2..200) {
            val small = ByteArray(1000 + n) { n.toByte() }
            phone.video.frame(small, false, 0)
            assertEquals("$n key=false turns=0 bytes=${small.size} sum=${small.sum()}", mac.await("frame"))
        }
        mac.tell("keyframe"); assertEquals("keyframe", phone.camera.next())
        mac.tell("front"); assertEquals("start camera front", phone.camera.next())
        // Other messages still get through.
        mac.tell("echo"); assertEquals("ok", mac.await("echo"))
        mac.tell("unwatch"); assertEquals("stop", phone.camera.next())
        phone.awaitConnected()
    }

    @Test fun decliningAndDisconnectingEndIt() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        mac.tell("mirror")
        assertEquals("start screen null", phone.camera.next())
        assertEquals("screen waiting - -", mac.await("watching"))
        phone.video.setState(VideoState("screen", VideoState.ENDED, VideoState.DECLINED))
        assertEquals("screen ended declined -", mac.await("video"))

        mac.tell("mirror"); phone.camera.next()
        phone.video.setState(VideoState("screen", VideoState.LIVE))
        mac.await("video")
        mac.kill()
        assertEquals("stop", phone.camera.next())
    }

    @Test fun theMacOperatesTheScreen() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        mac.tell("press home")
        mac.tell("mirror")
        // The key above was not sent, because nothing was being shown yet.
        assertEquals("start screen null", phone.camera.next())
        mac.await("watching")
        phone.video.setState(VideoState("screen", VideoState.LIVE, control = false))
        assertEquals("screen live - - look", mac.await("video"))
        phone.video.update(VideoState("screen", VideoState.LIVE, control = true))
        assertEquals("screen live - - control", mac.await("video"))
        mac.tell("touch down 0.5 0.25"); mac.tell("touch move 0.75 0.5"); mac.tell("touch up 0.75 0.5")
        mac.tell("type Grüße 👋 there"); mac.tell("press forward_delete")
        assertEquals(listOf("down 0.5 0.25", "move 0.75 0.5", "up 0.75 0.5", "type Grüße 👋 there", "press forward_delete"), List(5) { phone.camera.next() })
        mac.tell("unwatch"); assertEquals("stop", phone.camera.next())
        mac.tell("press home"); mac.tell("camera")
        assertEquals("start camera back", phone.camera.next())
    }

    @Test fun aPhoneWithoutVideoSaysSo() {
        val mac = MacHost(); val phone = Phone()
        phone.video.source = null
        pair(mac, phone)
        mac.tell("camera")
        assertEquals("camera ended failed -", mac.await("watching"))
    }
}
