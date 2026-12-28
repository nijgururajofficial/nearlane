package app.nearlane.core

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer

class ProtocolException(message: String) : IOException(message)

sealed interface Frame {
    data class Message(val envelope: Envelope) : Frame
    /** Part of a file. See [FileChunk]. */
    class Chunk(val body: ByteArray) : Frame
}

/** Frame: UInt32 big-endian length of (kind + body), UInt8 kind, body. */
object Framing {
    const val JSON = 1
    const val BINARY = 2
    /** Only from the phone to the Mac. See [VideoRelay]. */
    const val VIDEO = 3

    fun write(out: OutputStream, envelope: Envelope) {
        val body = Protocol.json.encodeToString(Envelope.serializer(), envelope).encodeToByteArray()
        val frame = ByteBuffer.allocate(body.size + 5).putInt(body.size + 1).put(JSON.toByte()).put(body)
        out.write(frame.array())
        out.flush()
    }

    fun writeChunk(out: OutputStream, body: ByteArray, length: Int, kind: Int = BINARY) {
        out.write(ByteBuffer.allocate(5).putInt(length + 1).put(kind.toByte()).array())
        out.write(body, 0, length)
        out.flush()
    }

    fun read(input: DataInputStream): Frame {
        val length = input.readInt()
        if (length !in 1..Protocol.MAX_FRAME) throw ProtocolException("Bad frame length $length")
        val kind = input.readUnsignedByte()
        if (kind != JSON && kind != BINARY) throw ProtocolException("Unsupported frame kind $kind")
        val body = ByteArray(length - 1).also(input::readFully)
        if (kind == BINARY) return Frame.Chunk(body)
        return try {
            Frame.Message(Protocol.json.decodeFromString(Envelope.serializer(), body.decodeToString()))
        } catch (_: IllegalArgumentException) {
            // The parser's own message quotes the input, which may be somebody's notification.
            throw ProtocolException("Malformed message")
        }
    }
}
