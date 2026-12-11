package com.example

import java.io.ByteArrayOutputStream

// Muxer fMP4 tối giản chuẩn ISO BMFF dùng cho MSE (MediaSource Extensions) độ trễ thấp
object Fmp4Muxer {
    const val VIDEO_TIMESCALE = 90_000L
    const val AUDIO_SAMPLE_RATE = 44_100
    const val AAC_FRAME_SAMPLES = 1024L

    data class AvcConfig(
        val sps: ByteArray,
        val pps: ByteArray,
        val codecString: String
    )

    // Tách các NAL unit từ định dạng Annex-B (00 00 01 hoặc 00 00 00 01)
    fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
        val nals = ArrayList<ByteArray>()
        val len = data.size
        var i = 0
        var nalStart = -1

        while (i < len) {
            val scLen = startCodeLen(data, i)
            if (scLen > 0) {
                if (nalStart >= 0 && i > nalStart) {
                    nals.add(data.copyOfRange(nalStart, i))
                }
                i += scLen
                nalStart = i
            } else {
                i++
            }
        }
        if (nalStart >= 0 && len > nalStart) {
            nals.add(data.copyOfRange(nalStart, len))
        } else if (nalStart < 0 && len > 0) {
            // Không có start code -> coi cả mảng là 1 NAL thô
            nals.add(data.copyOf())
        }
        return nals
    }

    private fun startCodeLen(data: ByteArray, pos: Int): Int {
        if (pos + 2 < data.size && data[pos] == 0.toByte() && data[pos + 1] == 0.toByte()) {
            if (data[pos + 2] == 1.toByte()) return 3
            if (pos + 3 < data.size && data[pos + 2] == 0.toByte() && data[pos + 3] == 1.toByte()) return 4
        }
        return 0
    }

    // Trích SPS & PPS từ csd-0 / csd-1 của MediaCodec (hỗ trợ cả trường hợp gộp chung vào csd-0)
    fun extractAvcConfig(csd0: ByteArray?, csd1: ByteArray?): AvcConfig? {
        var sps: ByteArray? = null
        var pps: ByteArray? = null

        fun scan(buf: ByteArray?) {
            if (buf == null || buf.isEmpty()) return
            for (nal in splitAnnexBNals(buf)) {
                if (nal.isEmpty()) continue
                val type = nal[0].toInt() and 0x1F
                if (type == 7 && sps == null) sps = nal
                else if (type == 8 && pps == null) pps = nal
            }
        }
        scan(csd0)
        scan(csd1)

        val s = sps ?: return null
        val p = pps ?: return null
        if (s.size < 4) return null
        val profile = s[1].toInt() and 0xFF
        val compat = s[2].toInt() and 0xFF
        val level = s[3].toInt() and 0xFF
        val codec = String.format("avc1.%02x%02x%02x", profile, compat, level)
        return AvcConfig(s, p, codec)
    }

    // Đổi Annex-B sang AVCC (4 byte độ dài big-endian trước mỗi NAL), bỏ SPS/PPS/AUD thừa trong mdat
    fun annexBToAvcc(data: ByteArray): ByteArray {
        val nals = splitAnnexBNals(data)
        val out = ByteArrayOutputStream(data.size + 16)
        for (nal in nals) {
            if (nal.isEmpty()) continue
            val type = nal[0].toInt() and 0x1F
            if (type == 7 || type == 8 || type == 9) continue
            writeU32(out, nal.size)
            out.write(nal)
        }
        return out.toByteArray()
    }

    fun buildMime(avcCodec: String, hasAudio: Boolean): String =
        if (hasAudio) """video/mp4; codecs="$avcCodec,mp4a.40.2""""
        else """video/mp4; codecs="$avcCodec""""

    // Tạo phân đoạn khởi tạo fMP4: ftyp + moov (mvex/trex, video avcC, audio esds tùy chọn)
    fun buildInitSegment(
        width: Int,
        height: Int,
        fps: Int,
        avc: AvcConfig,
        audioSampleRate: Int,
        audioConfig: ByteArray?
    ): ByteArray {
        val hasAudio = audioConfig != null && audioConfig.isNotEmpty()
        val ftyp = box("ftyp") {
            writeTag(this, "isom")
            writeU32(this, 512)
            writeTag(this, "isom")
            writeTag(this, "iso5")
            writeTag(this, "iso6")
            writeTag(this, "avc1")
            writeTag(this, "mp41")
        }

        val mvhd = fullBox("mvhd", 0, 0) {
            writeU32(this, 0) // creation_time
            writeU32(this, 0) // modification_time
            writeU32(this, 1000) // timescale
            writeU32(this, 0) // duration
            writeU32(this, 0x00010000) // rate 1.0
            writeU16(this, 0x0100) // volume 1.0
            writeZeros(this, 10)
            writeIdentityMatrix(this)
            writeZeros(this, 24)
            writeU32(this, if (hasAudio) 3 else 2) // next_track_id
        }

        val videoTrak = buildVideoTrak(width, height, avc)
        val audioTrak = if (hasAudio) buildAudioTrak(audioSampleRate, audioConfig!!) else null

        val mvex = box("mvex") {
            write(buildTrex(1, (VIDEO_TIMESCALE / fps.coerceAtLeast(1)).toInt(), 0x01010000))
            if (hasAudio) {
                write(buildTrex(2, AAC_FRAME_SAMPLES.toInt(), 0x02000000))
            }
        }

        val moov = box("moov") {
            write(mvhd)
            write(videoTrak)
            if (audioTrak != null) write(audioTrak)
            write(mvex)
        }

        val all = ByteArrayOutputStream(ftyp.size + moov.size)
        all.write(ftyp)
        all.write(moov)
        return all.toByteArray()
    }

    private fun buildVideoTrak(width: Int, height: Int, avc: AvcConfig): ByteArray {
        val tkhd = fullBox("tkhd", 0, 3) {
            writeU32(this, 0) // creation
            writeU32(this, 0) // modification
            writeU32(this, 1) // track_id = 1
            writeU32(this, 0) // reserved
            writeU32(this, 0) // duration
            writeZeros(this, 8)
            writeU16(this, 0) // layer
            writeU16(this, 0) // alternate_group
            writeU16(this, 0) // volume
            writeU16(this, 0) // reserved
            writeIdentityMatrix(this)
            writeU32(this, width shl 16)
            writeU32(this, height shl 16)
        }

        val mdhd = fullBox("mdhd", 0, 0) {
            writeU32(this, 0)
            writeU32(this, 0)
            writeU32(this, VIDEO_TIMESCALE.toInt())
            writeU32(this, 0)
            writeU16(this, 0x55C4) // language 'und'
            writeU16(this, 0)
        }

        val hdlr = fullBox("hdlr", 0, 0) {
            writeU32(this, 0)
            writeTag(this, "vide")
            writeZeros(this, 12)
            write("VideoHandler\u0000".toByteArray(Charsets.US_ASCII))
        }

        val vmhd = fullBox("vmhd", 0, 1) {
            writeU16(this, 0)
            writeZeros(this, 6)
        }

        val avcC = box("avcC") {
            write(1) // configurationVersion
            write(avc.sps[1].toInt() and 0xFF)
            write(avc.sps[2].toInt() and 0xFF)
            write(avc.sps[3].toInt() and 0xFF)
            write(0xFF) // lengthSizeMinusOne = 3 (4 byte)
            write(0xE1) // 1 SPS
            writeU16(this, avc.sps.size)
            write(avc.sps)
            write(1) // 1 PPS
            writeU16(this, avc.pps.size)
            write(avc.pps)
        }

        val avc1 = box("avc1") {
            writeZeros(this, 6)
            writeU16(this, 1) // data_reference_index
            writeZeros(this, 16)
            writeU16(this, width)
            writeU16(this, height)
            writeU32(this, 0x00480000) // horizresolution 72 dpi
            writeU32(this, 0x00480000) // vertresolution 72 dpi
            writeU32(this, 0)
            writeU16(this, 1) // frame_count
            writeZeros(this, 32) // compressorname
            writeU16(this, 0x0018) // depth 24
            writeU16(this, 0xFFFF) // pre_defined -1
            write(avcC)
        }

        val stsd = fullBox("stsd", 0, 0) {
            writeU32(this, 1)
            write(avc1)
        }

        val stbl = box("stbl") {
            write(stsd)
            write(emptyFullBox("stts"))
            write(emptyFullBox("stsc"))
            write(fullBox("stsz", 0, 0) { writeU32(this, 0); writeU32(this, 0) })
            write(emptyFullBox("stco"))
        }

        val minf = box("minf") {
            write(vmhd)
            write(buildDinf())
            write(stbl)
        }

        val mdia = box("mdia") {
            write(mdhd)
            write(hdlr)
            write(minf)
        }

        return box("trak") {
            write(tkhd)
            write(mdia)
        }
    }

    private fun buildAudioTrak(sampleRate: Int, audioConfig: ByteArray): ByteArray {
        val tkhd = fullBox("tkhd", 0, 3) {
            writeU32(this, 0)
            writeU32(this, 0)
            writeU32(this, 2) // track_id = 2
            writeU32(this, 0)
            writeU32(this, 0)
            writeZeros(this, 8)
            writeU16(this, 0)
            writeU16(this, 1) // alternate_group
            writeU16(this, 0x0100) // volume 1.0
            writeU16(this, 0)
            writeIdentityMatrix(this)
            writeU32(this, 0)
            writeU32(this, 0)
        }

        val mdhd = fullBox("mdhd", 0, 0) {
            writeU32(this, 0)
            writeU32(this, 0)
            writeU32(this, sampleRate)
            writeU32(this, 0)
            writeU16(this, 0x55C4)
            writeU16(this, 0)
        }

        val hdlr = fullBox("hdlr", 0, 0) {
            writeU32(this, 0)
            writeTag(this, "soun")
            writeZeros(this, 12)
            write("SoundHandler\u0000".toByteArray(Charsets.US_ASCII))
        }

        val smhd = fullBox("smhd", 0, 0) {
            writeU16(this, 0)
            writeU16(this, 0)
        }

        val esds = buildEsds(audioConfig)
        val mp4a = box("mp4a") {
            writeZeros(this, 6)
            writeU16(this, 1) // data_reference_index
            writeZeros(this, 8)
            writeU16(this, 1) // channelcount = mono
            writeU16(this, 16) // samplesize = 16 bit
            writeU16(this, 0)
            writeU16(this, 0)
            writeU32(this, sampleRate shl 16)
            write(esds)
        }

        val stsd = fullBox("stsd", 0, 0) {
            writeU32(this, 1)
            write(mp4a)
        }

        val stbl = box("stbl") {
            write(stsd)
            write(emptyFullBox("stts"))
            write(emptyFullBox("stsc"))
            write(fullBox("stsz", 0, 0) { writeU32(this, 0); writeU32(this, 0) })
            write(emptyFullBox("stco"))
        }

        val minf = box("minf") {
            write(smhd)
            write(buildDinf())
            write(stbl)
        }

        val mdia = box("mdia") {
            write(mdhd)
            write(hdlr)
            write(minf)
        }

        return box("trak") {
            write(tkhd)
            write(mdia)
        }
    }

    private fun buildEsds(audioConfig: ByteArray): ByteArray {
        val decSpecLen = audioConfig.size
        val decConfigPayloadLen = 13 + 2 + decSpecLen
        val esDescPayloadLen = 3 + 2 + decConfigPayloadLen + 3

        return fullBox("esds", 0, 0) {
            // ES_Descriptor (tag 0x03)
            write(0x03)
            write(esDescPayloadLen)
            writeU16(this, 2) // ES_ID
            write(0x00) // flags
            // DecoderConfigDescriptor (tag 0x04)
            write(0x04)
            write(decConfigPayloadLen)
            write(0x40) // MPEG-4 Audio
            write(0x15) // AudioStream (5 << 2 | 1)
            write(0x00); write(0x18); write(0x00) // bufferSizeDB
            writeU32(this, 64_000) // maxBitrate
            writeU32(this, 48_000) // avgBitrate
            // DecoderSpecificInfo (tag 0x05)
            write(0x05)
            write(decSpecLen)
            write(audioConfig)
            // SLConfigDescriptor (tag 0x06)
            write(0x06)
            write(0x01)
            write(0x02)
        }
    }

    private fun buildDinf(): ByteArray {
        val url = fullBox("url ", 0, 1) {}
        val dref = fullBox("dref", 0, 0) {
            writeU32(this, 1)
            write(url)
        }
        return box("dinf") { write(dref) }
    }

    private fun buildTrex(trackId: Int, defaultDur: Int, defaultFlags: Int): ByteArray =
        fullBox("trex", 0, 0) {
            writeU32(this, trackId)
            writeU32(this, 1) // default_sample_description_index
            writeU32(this, defaultDur)
            writeU32(this, 0)
            writeU32(this, defaultFlags)
        }

    // Tạo một media fragment nhỏ (moof + mdat) cho 1 khung hình video
    fun buildVideoFragment(
        seqNumber: Int,
        baseDecodeTime90k: Long,
        duration90k: Int,
        avccSample: ByteArray,
        isKeyFrame: Boolean
    ): ByteArray {
        val flags = if (isKeyFrame) 0x02000000 else 0x01010000
        return buildSingleSampleFragment(1, seqNumber, baseDecodeTime90k, duration90k, avccSample, flags)
    }

    // Tạo một media fragment nhỏ (moof + mdat) cho 1 gói AAC
    fun buildAudioFragment(
        seqNumber: Int,
        baseDecodeTimeSample: Long,
        durationSamples: Int,
        aacSample: ByteArray
    ): ByteArray =
        buildSingleSampleFragment(2, seqNumber, baseDecodeTimeSample, durationSamples, aacSample, 0x02000000)

    private fun buildSingleSampleFragment(
        trackId: Int,
        seqNumber: Int,
        baseDecodeTime: Long,
        duration: Int,
        sampleData: ByteArray,
        sampleFlags: Int
    ): ByteArray {
        val mfhd = fullBox("mfhd", 0, 0) { writeU32(this, seqNumber) }
        // tfhd: flags = 0x020000 (default-base-is-moof)
        val tfhd = fullBox("tfhd", 0, 0x020000) { writeU32(this, trackId) }
        // tfdt version 1 (64-bit baseMediaDecodeTime)
        val tfdt = fullBox("tfdt", 1, 0) { writeU64(this, baseDecodeTime.coerceAtLeast(0L)) }

        // Kích thước trun cố định cho 1 mẫu: 12 (fullbox) + 4 (count) + 4 (dataOffset) + 12 (dur+size+flags) = 32
        val trunSize = 32
        val trafSize = 8 + tfhd.size + tfdt.size + trunSize
        val moofSize = 8 + mfhd.size + trafSize
        val dataOffset = moofSize + 8 // ngay sau header mdat

        // trun flags: 0x000001 (data-offset) | 0x000100 (duration) | 0x000200 (size) | 0x000400 (flags)
        val trun = fullBox("trun", 0, 0x000701) {
            writeU32(this, 1) // sample_count
            writeU32(this, dataOffset)
            writeU32(this, duration.coerceAtLeast(1))
            writeU32(this, sampleData.size)
            writeU32(this, sampleFlags)
        }

        val traf = box("traf") {
            write(tfhd)
            write(tfdt)
            write(trun)
        }
        val moof = box("moof") {
            write(mfhd)
            write(traf)
        }

        val totalSize = moof.size + 8 + sampleData.size
        val out = ByteArrayOutputStream(totalSize)
        out.write(moof)
        writeU32(out, 8 + sampleData.size)
        writeTag(out, "mdat")
        out.write(sampleData)
        return out.toByteArray()
    }

    private fun box(type: String, fill: ByteArrayOutputStream.() -> Unit): ByteArray {
        val body = ByteArrayOutputStream()
        body.fill()
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream(8 + bodyBytes.size)
        writeU32(out, 8 + bodyBytes.size)
        writeTag(out, type)
        out.write(bodyBytes)
        return out.toByteArray()
    }

    private fun fullBox(type: String, version: Int, flags: Int, fill: ByteArrayOutputStream.() -> Unit): ByteArray =
        box(type) {
            write(version and 0xFF)
            write((flags ushr 16) and 0xFF)
            write((flags ushr 8) and 0xFF)
            write(flags and 0xFF)
            fill()
        }

    private fun emptyFullBox(type: String): ByteArray =
        fullBox(type, 0, 0) { writeU32(this, 0) }

    private fun writeTag(out: ByteArrayOutputStream, tag: String) {
        for (i in 0 until 4) out.write(tag[i].code)
    }

    private fun writeU16(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeU64(out: ByteArrayOutputStream, v: Long) {
        writeU32(out, (v ushr 32).toInt())
        writeU32(out, v.toInt())
    }

    private fun writeZeros(out: ByteArrayOutputStream, count: Int) {
        for (i in 0 until count) out.write(0)
    }

    private fun writeIdentityMatrix(out: ByteArrayOutputStream) {
        writeU32(out, 0x00010000); writeU32(out, 0); writeU32(out, 0)
        writeU32(out, 0); writeU32(out, 0x00010000); writeU32(out, 0)
        writeU32(out, 0); writeU32(out, 0); writeU32(out, 0x40000000)
    }
}
