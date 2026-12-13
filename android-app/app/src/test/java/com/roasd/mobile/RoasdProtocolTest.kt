package com.roasd.mobile

import com.roasd.mobile.core.Envelope
import com.roasd.mobile.core.FrameCodec
import com.roasd.mobile.core.FrameCodecException
import com.roasd.mobile.core.FrameKind
import com.roasd.mobile.core.ModuleId
import com.roasd.mobile.core.Payload
import com.roasd.mobile.core.PayloadTypes
import com.roasd.mobile.core.PingData
import com.roasd.mobile.core.RoasdJson
import com.roasd.mobile.core.RoasdPorts
import com.roasd.mobile.core.TransportKind
import com.roasd.mobile.core.WireFrame
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class RoasdProtocolTest {

    @Test
    fun frameLayoutMatchesRustFiveByteHeader() {
        val payload = "hello-roasd".toByteArray(Charsets.UTF_8)
        val frame = WireFrame(FrameKind.BinaryFileChunk, payload)
        val encoded = FrameCodec.encode(frame)

        // Header: 4 bytes big-endian length (11 = 0x00, 0x00, 0x00, 0x0B) + 1 byte kind (0x02)
        assertEquals(5 + payload.size, encoded.size)
        assertEquals(0x00.toByte(), encoded[0])
        assertEquals(0x00.toByte(), encoded[1])
        assertEquals(0x00.toByte(), encoded[2])
        assertEquals(0x0B.toByte(), encoded[3])
        assertEquals(0x02.toByte(), encoded[4])

        val decoded = FrameCodec.decode(encoded)
        assertEquals(FrameKind.BinaryFileChunk, decoded.kind)
        assertArrayEquals(payload, decoded.body)
    }

    @Test
    fun streamReadWriteEnvelopeMatchesRustSerdeFormat() {
        val envelope = Envelope.create(
            module = ModuleId.M01MultiTransport,
            sourceDevice = "s24fe-test",
            payload = Payload.of(PayloadTypes.PING, PingData(seq = 42, sentUnixMs = 1_700_000_000_000L))
        )

        val frame = FrameCodec.fromEnvelope(envelope)
        val json = frame.body.toString(Charsets.UTF_8)
        assertTrue(json.contains("\"module\":\"m01_multi_transport\""))
        assertTrue(json.contains("\"source_device\":\"s24fe-test\""))
        assertTrue(json.contains("\"type\":\"ping\""))
        assertTrue(json.contains("\"seq\":42"))
        assertTrue(json.contains("\"sent_unix_ms\":1700000000000"))

        val out = ByteArrayOutputStream()
        FrameCodec.writeTo(frame, out)
        val readBack = FrameCodec.readFrom(ByteArrayInputStream(out.toByteArray()))
        val decodedEnv = FrameCodec.toEnvelope(readBack)

        assertEquals(ModuleId.M01MultiTransport, decodedEnv.module)
        assertEquals("s24fe-test", decodedEnv.sourceDevice)
        val ping = decodedEnv.payload.decodeData<PingData>()
        assertEquals(42L, ping.seq)
        assertEquals(1_700_000_000_000L, ping.sentUnixMs)
    }

    @Test(expected = FrameCodecException::class)
    fun rejectsUnknownFrameKind() {
        val bad = byteArrayOf(0, 0, 0, 1, 0x7F, 0x00)
        FrameCodec.decode(bad)
    }

    @Test
    fun portsAndModuleCountMatchArchitectureSpec() {
        assertEquals(20, ModuleId.entries.size)
        assertEquals(47890, RoasdPorts.DISCOVERY_UDP)
        assertEquals(47891, RoasdPorts.CONTROL_TLS_TCP)
        assertEquals(47892, RoasdPorts.DESKTOP_UI_HTTP)
        assertEquals(47893, RoasdPorts.WEBDAV_FS_HTTP)
        assertEquals(47894, RoasdPorts.SCREEN_STREAM_TCP)
        assertEquals(47895, RoasdPorts.WEBCAM_STREAM_UDP)
        assertEquals(47896, RoasdPorts.AUDIO_BRIDGE_UDP)
        assertEquals("\"usb_adb\"", RoasdJson.codec.encodeToString(TransportKind.UsbAdb))
    }
}
