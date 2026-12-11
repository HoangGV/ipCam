package com.example

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ExampleUnitTest {

    @Test
    fun testFmp4MuxerSpsPpsAndInitSegment() {
        // Mẫu SPS (Baseline profile 0x42, compat 0xE0, level 0x1F) + PPS dạng Annex-B gộp chung
        val sps = byteArrayOf(0x67, 0x42, 0xE0.toByte(), 0x1F, 0xDA.toByte(), 0x01, 0x40, 0x16)
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val combined = byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 1) + pps

        val avc = Fmp4Muxer.extractAvcConfig(combined, null)
        assertNotNull(avc)
        assertEquals("avc1.42e01f", avc!!.codecString)
        assertArrayEquals(sps, avc.sps)
        assertArrayEquals(pps, avc.pps)
        assertEquals("""video/mp4; codecs="avc1.42e01f,mp4a.40.2"""", Fmp4Muxer.buildMime(avc.codecString, true))
        assertEquals("""video/mp4; codecs="avc1.42e01f"""", Fmp4Muxer.buildMime(avc.codecString, false))

        val initSeg = Fmp4Muxer.buildInitSegment(
            width = 1280,
            height = 720,
            fps = 30,
            avc = avc,
            audioSampleRate = 44100,
            audioConfig = AudioPipeline.DEFAULT_ASC_44100_MONO
        )
        // Kiểm tra box đầu là ftyp và có moov phía sau
        assertEquals("ftyp", String(initSeg, 4, 4, Charsets.US_ASCII))
        val ftypSize = ByteBuffer.wrap(initSeg, 0, 4).int
        assertEquals("moov", String(initSeg, ftypSize + 4, 4, Charsets.US_ASCII))
    }

    @Test
    fun testFmp4VideoFragmentDataOffsetAndAvcc() {
        val idr = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x21, 0x43)
        val annexB = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1F, 0, 0, 0, 1) + idr
        val avcc = Fmp4Muxer.annexBToAvcc(annexB)
        // Phải bỏ SPS và giữ 4 byte length + 5 byte IDR = 9 byte
        assertEquals(9, avcc.size)
        assertEquals(5, ByteBuffer.wrap(avcc, 0, 4).int)

        val frag = Fmp4Muxer.buildVideoFragment(1, 90000L, 3000, avcc, true)
        assertEquals("moof", String(frag, 4, 4, Charsets.US_ASCII))
        val moofSize = ByteBuffer.wrap(frag, 0, 4).int
        assertEquals("mdat", String(frag, moofSize + 4, 4, Charsets.US_ASCII))
        val mdatSize = ByteBuffer.wrap(frag, moofSize, 4).int
        assertEquals(8 + avcc.size, mdatSize)
        assertEquals(moofSize + mdatSize, frag.size)

        // Xác minh data_offset trong trun trỏ đúng tới đầu payload mdat (moofSize + 8)
        // trun nằm ở cuối moof, kích thước 32 byte -> data_offset nằm ở vị trí moofSize - 16
        val dataOffset = ByteBuffer.wrap(frag, moofSize - 16, 4).int
        assertEquals(moofSize + 8, dataOffset)
    }

    @Test
    fun testConstantTimePinAndJsonEscape() {
        assertTrue(NetworkUtils.constantTimeEquals("1234", "1234"))
        assertFalse(NetworkUtils.constantTimeEquals("1234", "1235"))
        assertFalse(NetworkUtils.constantTimeEquals("1234", "12345"))
        assertEquals("a\\\"b\\\\c\\nd", NetworkUtils.jsonEscape("a\"b\\c\nd"))
    }
}
