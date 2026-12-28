package app.nearlane.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

val ICON = ByteArray(5000) { it.toByte() }
fun ByteArray.sha() = java.security.MessageDigest.getInstance("SHA-256").digest(this).base64Url()

class BytesSource(override val name: String, val bytes: ByteArray, val slow: Boolean = false, override val size: Long = bytes.size.toLong()) : FileSource {
    override val mimeType = "application/octet-stream"
    override fun open(): java.io.InputStream = object : java.io.ByteArrayInputStream(bytes) {
        override fun read(b: ByteArray, off: Int, len: Int): Int { if (slow) Thread.sleep(20); return super.read(b, off, len) }
    }
}

class FileOnDisk(val file: File, override val mimeType: String = "application/octet-stream") : FileSource {
    override val name: String get() = file.name
    override val size get() = file.length()
    override fun open() = file.inputStream()
}

class FolderStore(val folder: File) : FileStore {
    @Volatile var full = false
    @Volatile var delayMs = 0L
    override fun create(name: String, size: Long, mimeType: String, reserved: Long): FileSink {
        if (full) throw NoSpaceException()
        val part = File.createTempFile("part", null, folder)
        val out = part.outputStream()
        return object : FileSink {
            override fun write(bytes: ByteArray, offset: Int, length: Int) { if (delayMs > 0) Thread.sleep(delayMs); out.write(bytes, offset, length) }
            override fun restart() { out.channel.truncate(0) }
            override fun commit(): FileSink.Saved {
                out.close()
                val target = generateSequence(1) { it + 1 }.map { File(folder, if (it == 1) name else "$it-$name") }.first { !it.exists() }
                check(part.renameTo(target))
                return FileSink.Saved(target.name, target.path)
            }
            override fun abort() { out.close(); part.delete() }
        }
    }
}

class TestPhotos : PhotoLibrary {
    /** Makes every original take a while. */
    @Volatile var slow = false
    val originals = mutableMapOf("7" to ByteArray(3_000_000) { (it * 7).toByte() }, "8" to ByteArray(10) { 1 })
    override fun list(offset: Int, limit: Int) = PhotosListResult("all", originals.keys.sortedDescending().drop(offset).take(limit)
        .map { PhotoInfo(it, "IMG_$it.jpg", 1, 10, 10, originals.getValue(it).size.toLong(), "image/jpeg") })
    override fun image(id: String, maxPixels: Int) = originals[id]?.let { ByteArray(maxPixels) }
    override fun original(id: String) = originals[id]?.let { BytesSource("IMG_$id.jpg", it, slow) }
}

/** The real Mac host (built from macos/) and the real Android connection code, without Android. */
abstract class WithMacHost {
    protected val dir: File = Files.createTempDirectory("nearlane").toFile()
    private val scopes = mutableListOf<CoroutineScope>()
    private val hosts = mutableListOf<MacHost>()
    protected val identity by lazy { newIdentity("phone") }

    @Before fun requireHost() = assumeTrue("Run scripts/test-interop.sh", System.getProperty("testHost") != null)

    @After fun cleanUp() {
        scopes.forEach { it.cancel() }
        hosts.forEach { it.kill() }
        dir.deleteRecursively()
    }

    protected inner class MacHost(version: Int = Protocol.VERSION, times: String? = null) {
        private val process = ProcessBuilder(System.getProperty("testHost"), File(dir, "mac").path)
            .apply { environment()["NEARLANE_TEST_VERSION"] = "$version"; times?.let { environment()["NEARLANE_TEST_TIMEOUTS"] = it } }
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val lines = LinkedBlockingQueue<String>()
        init {
            hosts += this
            thread(isDaemon = true) { runCatching { process.inputStream.bufferedReader().forEachLine(lines::put) } }
            await("ready")
        }
        fun tell(command: String) = process.outputStream.run { write("$command\n".toByteArray()); flush() }
        /** Next line starting with [prefix], without it. */
        fun await(prefix: String): String {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (true) {
                val line = lines.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: error("Mac never said '$prefix'")
                if (line.startsWith(prefix)) return line.removePrefix(prefix).trim()
            }
        }
        fun kill() { process.destroyForcibly().waitFor() }
        /** Stops the process without closing its connections, like a Mac that lost power or left the network. */
        fun freeze() = signal("STOP")
        fun thaw() = signal("CONT")
        protected fun signal(name: String) { check(ProcessBuilder("kill", "-$name", "${process.pid()}").start().waitFor() == 0) }
    }

    protected class FakeNetwork : LocalLink {
        @Volatile override var online = true
        @Volatile var near = true
        override fun reaches(host: String) = near
    }

    protected class MemoryStorage(var text: String? = null) : TextStorage {
        override fun read() = text
        override fun write(text: String) { this.text = text }
    }

    protected inner class Phone(val storage: MemoryStorage = MemoryStorage(), id: DeviceIdentity = identity, source: NotificationSource? = null, versions: IntRange = 1..1, times: FileTimeouts = FileTimeouts(), extra: List<SessionFeature> = emptyList()) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        val relay = NotificationRelay(MemoryStorage(), Apps).also { it.source = source; it.reset(emptyList()) }
        val did = LinkedBlockingQueue<String>()
        val permits = Permits(MemoryStorage())
        val tools = ToolRelay(id.fingerprint.value, MemoryStorage(), permits).also {
            it.actions = object : PhoneActions {
                override fun setClipboard(text: String) { did.put("clip $text") }
                override fun showReceived(text: String) { did.put("show $text") }
                override fun ring(on: Boolean): Boolean { did.put("ring $on"); return on }
                override suspend fun setSound(mode: String?, doNotDisturb: Boolean?): SoundState {
                    did.put("sound $mode $doNotDisturb"); return SoundState(mode ?: "sound", doNotDisturb == true, true)
                }
            }
        }
        val wallpaper = WallpaperRelay()
        val camera = FakeCamera()
        val video = VideoRelay().also { it.source = camera }
        val network = FakeNetwork()
        val log = EventLog(null)
        fun awaitWaiting(why: Why) = await("$why") { it.link == Link.Waiting(why) }
        val store = FolderStore(File(dir, "phone-${UUID.randomUUID()}").also { it.mkdirs() })
        val files = FileRelay(store, times)
        val library = TestPhotos()
        val photos = PhotoRelay(files, library)
        fun awaitTransfer(what: String, test: (Transfer) -> Boolean): Transfer = runBlocking {
            try { withTimeout(20_000) { files.transfers.first { it.firstOrNull()?.let(test) == true }.first() } }
            catch (e: Exception) { throw AssertionError("$what: ${files.transfers.value}", e) }
        }
        fun next(): String = did.poll(5, TimeUnit.SECONDS) ?: error("The phone was not asked to do anything")
        val link = LinkManager(scope, id, storage, "Test Phone", "test", features = listOf(relay, tools, wallpaper, files, photos, video) + extra, backoffMs = listOf(100, 200, 300, 300),
            network = network, log = log, versions = versions, permits = permits)
        val job: Job = scope.launch { link.run() }
        fun kill() = scope.cancel()
        fun await(what: String, test: (LinkState) -> Boolean): LinkState = runBlocking {
            try { withTimeout(10_000) { link.state.first(test) } } catch (e: Exception) { throw AssertionError("$what: ${link.state.value}", e) }
        }
        fun awaitConnected() = await("connected") { it.link is Link.Connected }
    }

    protected fun newIdentity(name: String): DeviceIdentity {
        val file = File(dir, "$name.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val made = ProcessBuilder(keytool, "-genkeypair", "-alias", "k", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=Phone",
            "-validity", "3650", "-storetype", "PKCS12", "-storepass", "test-only", "-keystore", file.path).inheritIO().start().waitFor()
        check(made == 0)
        val store = KeyStore.getInstance(file, "test-only".toCharArray())
        return DeviceIdentity(store.getKey("k", "test-only".toCharArray()) as PrivateKey, store.getCertificate("k") as X509Certificate)
    }

    protected fun MacHost.offer(): PairingPayload {
        tell("pair")
        return (PairingPayload.parse(await("qr")) as PairingPayload.Result.Ok).payload
    }

    protected fun pair(mac: MacHost, phone: Phone) {
        phone.link.pair(mac.offer())
        val verifying = phone.await("code") { it.pairing is Pairing.Verifying }.pairing as Pairing.Verifying
        assertEquals("${verifying.code} Test Phone", mac.await("code"))
        phone.link.confirmPairing()
        mac.tell("confirm")
        mac.await("paired")
        phone.awaitConnected()
    }

    protected class FakeSource : NotificationSource {
        val calls = LinkedBlockingQueue<String>()
        override fun dismiss(key: String) { calls.put("dismiss $key") }
        override fun act(key: String, action: String, text: String?): ActionStatus { calls.put("act $key $action $text"); return ActionStatus.DONE }
        fun next(): String = calls.poll(5, TimeUnit.SECONDS) ?: error("The phone was not asked to do anything")
    }

    protected class FakeCamera : VideoSource {
        val calls = LinkedBlockingQueue<String>()
        override fun start(ask: VideoStart): VideoState { calls.put("start ${ask.source} ${ask.facing}"); return VideoState(ask.source, VideoState.WAITING, facing = ask.facing) }
        override fun stop() { calls.put("stop") }
        override fun keyframe() { calls.put("keyframe") }
        override fun setBitrate(share: Double) { calls.put("bitrate") }
        override fun touch(touch: VideoTouch) { calls.put("${touch.phase} ${touch.x} ${touch.y}") }
        override fun type(text: String) { calls.put("type $text") }
        override fun press(key: String) { calls.put("press $key") }
        fun next(): String = calls.poll(5, TimeUnit.SECONDS) ?: error("The camera was not asked to do anything")
    }

    object Apps : AppCatalog {
        override fun list() = listOf(AppInfo("com.chat", "Chat", ICON.sha()), AppInfo("com.noisy", "Noisy"))
        override fun name(packageName: String) = packageName.removePrefix("com.").replaceFirstChar(Char::uppercase)
        override fun icon(hash: String) = if (hash == ICON.sha()) ICON else if (hash == "liar") ICON else null
    }
}
