// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile

/** The file couldn't be proven free of location data. The share is refused: it never falls back to the original. */
class LocationStripException(message: String) : IOException(message)

/** What the stripper recognised a staged file as (by its bytes, never by its name). */
enum class MediaContainer { JPEG, PNG, QUICKTIME_MP4, HEIF, OTHER }

/**
 * Re-encodes an image (HEIC/HEIF and other formats the stripper can't edit in place) as a metadata-free JPEG with the
 * orientation applied. Android implementation: `AndroidJpegReencoder`.
 */
fun interface ImageReencoder {
    /** Writes [target] from [source]; throws if the image can't be decoded. */
    fun reencodeToJpeg(source: File, target: File)
}

/** Result of [LocationStripper.strip]: the file to share, and whether it was converted to JPEG. */
data class StrippedFile(val file: File, val convertedToJpeg: Boolean)

/**
 * "Remove location" for Share: removes GPS coordinates and place metadata from the staged copy on the
 * phone, before anything leaves the app. The original in Apple Photos and the hub cache are never touched.
 *
 * - **JPEG**, edited in place (lengths never change, so Multi-Picture offsets stay valid): the GPS IFD of every EXIF
 *   block is emptied (entries and out-of-line values zeroed, so the coordinates are gone, not just unreferenced), XMP
 *   packets (which can repeat GPS) are blanked, and Photoshop/IPTC blocks (city, region, country) are zeroed. This is
 *   done for the primary image and every image appended after it (MPF gain maps, depth maps). Orientation, camera and
 *   date stay.
 * - **PNG:** `eXIf` and XMP text chunks are dropped.
 * - **QuickTime/MP4 video**, edited in place: the values of `©xyz` and `loci` user data and of every QuickTime
 *   metadata key that names a location (`com.apple.quicktime.location.*`) are zeroed. Box sizes don't change.
 * - **HEIC/HEIF and other images:** re-encoded as JPEG without metadata ([ImageReencoder]).
 * - Anything that doesn't parse: [LocationStripException]. The caller refuses to share.
 *
 * Every result is re-scanned: a file in which location data is still found is refused as well.
 */
class LocationStripper(private val reencoder: ImageReencoder?) {

    fun strip(file: File): StrippedFile = try {
        when (detect(file)) {
            MediaContainer.JPEG -> {
                JpegLocation.process(file, clear = true)
                if (JpegLocation.process(file, clear = false) != 0) throw LocationStripException("Location is still present in the photo")
                StrippedFile(file, false)
            }
            MediaContainer.PNG -> {
                rewrite(file) { input, output -> PngLocation.strip(input, output) }
                val left = BufferedInputStream(file.inputStream()).use { PngLocation.locationChunks(it) }
                if (left.isNotEmpty()) throw LocationStripException("Location is still present in the image")
                StrippedFile(file, false)
            }
            MediaContainer.QUICKTIME_MP4 -> {
                Mp4Location.strip(file)
                if (Mp4Location.find(file).isNotEmpty()) throw LocationStripException("Location is still present in the video")
                StrippedFile(file, false)
            }
            MediaContainer.HEIF, MediaContainer.OTHER -> reencode(file)
        }
    } catch (e: LocationStripException) {
        throw e
    } catch (e: IOException) {
        throw LocationStripException("The file couldn't be read")
    } catch (e: RuntimeException) {
        throw LocationStripException("The file couldn't be read")
    }

    private fun reencode(file: File): StrippedFile {
        val r = reencoder ?: throw LocationStripException("Location can't be removed from this file type")
        val target = File(file.parentFile, file.nameWithoutExtension + ".jpg")
        val tmp = File(file.parentFile, target.name + ".part")
        try {
            r.reencodeToJpeg(file, tmp)
        } catch (e: Exception) {
            tmp.delete()
            throw LocationStripException("Location can't be removed from this file type")
        }
        if (!tmp.exists() || detect(tmp) != MediaContainer.JPEG) { tmp.delete(); throw LocationStripException("Conversion failed") }
        if (JpegLocation.process(tmp, clear = false) != 0) { tmp.delete(); throw LocationStripException("Conversion kept location data") }
        file.delete()
        if (!tmp.renameTo(target)) { tmp.delete(); throw LocationStripException("Could not store the converted file") }
        return StrippedFile(target, true)
    }

    private fun rewrite(file: File, transform: (InputStream, OutputStream) -> Unit) {
        val tmp = File(file.parentFile, file.name + ".strip")
        try {
            BufferedInputStream(file.inputStream()).use { input ->
                BufferedOutputStream(tmp.outputStream()).use { output -> transform(input, output) }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        if (!file.delete() || !tmp.renameTo(file)) { tmp.delete(); throw LocationStripException("Could not store the file") }
    }

    companion object {
        private val HEIF_BRANDS = setOf("heic", "heix", "heim", "heis", "hevc", "hevx", "mif1", "msf1", "avif", "avis")
        private val QT_TOP_LEVEL = setOf("moov", "wide", "mdat", "free", "skip", "pnot")

        fun detect(file: File): MediaContainer {
            val head = ByteArray(16)
            val n = file.inputStream().use { readUpTo(it, head) }
            if (n >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte()) return MediaContainer.JPEG
            if (n >= 8 && head.copyOfRange(0, 8).contentEquals(PngLocation.SIGNATURE)) return MediaContainer.PNG
            if (n >= 12) {
                val type = String(head, 4, 4, Charsets.ISO_8859_1)
                if (type == "ftyp") {
                    val brand = String(head, 8, 4, Charsets.ISO_8859_1).trim().lowercase()
                    return if (brand in HEIF_BRANDS) MediaContainer.HEIF else MediaContainer.QUICKTIME_MP4
                }
                if (type in QT_TOP_LEVEL) return MediaContainer.QUICKTIME_MP4
            }
            return MediaContainer.OTHER
        }

        private fun readUpTo(input: InputStream, buf: ByteArray): Int {
            var off = 0
            while (off < buf.size) {
                val r = input.read(buf, off, buf.size - off)
                if (r < 0) break
                off += r
            }
            return off
        }
    }
}

/**
 * JPEG, in place. For the primary image and every JPEG appended after it, walks the marker segments up to the scan:
 * EXIF (APP1 `Exif`) → GPS IFD emptied; XMP (APP1) → packet blanked with spaces; Photoshop IRB (APP13, IPTC
 * location) → zeroed. With `clear = false` it only counts what is still there.
 */
internal object JpegLocation {
    private val EXIF = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
    private val XMP = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.ISO_8859_1)
    private val XMP_EXT = "http://ns.adobe.com/xmp/extension/\u0000".toByteArray(Charsets.ISO_8859_1)
    private val PHOTOSHOP = "Photoshop 3.0\u0000".toByteArray(Charsets.ISO_8859_1)
    private const val GPS_IFD_TAG = 0x8825
    private const val MAX_IMAGES = 16

    /** Returns the number of location items found (and cleared, when [clear]). */
    fun process(file: File, clear: Boolean): Int = RandomAccessFile(file, if (clear) "rw" else "r").use { f ->
        val len = f.length()
        var hits = 0
        var pos = 0L
        var images = 0
        while (pos + 3 < len && images < MAX_IMAGES) {
            f.seek(pos)
            if (f.readUnsignedByte() != 0xFF || f.readUnsignedByte() != 0xD8) {
                if (images == 0) throw LocationStripException("Not a JPEG")
                break
            }
            images++
            val (found, end) = image(f, pos + 2, len, clear)
            hits += found
            pos = nextImage(f, end, len) ?: break
        }
        hits
    }

    /** Processes one image's segments; returns (hits, position after its EOI or end of file). */
    private fun image(f: RandomAccessFile, start: Long, len: Long, clear: Boolean): Pair<Int, Long> {
        var hits = 0
        var pos = start
        while (pos + 2 <= len) {
            f.seek(pos)
            if (f.readUnsignedByte() != 0xFF) throw LocationStripException("Corrupt JPEG marker")
            var marker = f.readUnsignedByte()
            while (marker == 0xFF) marker = f.readUnsignedByte()
            pos = f.filePointer
            when {
                marker == 0xD9 -> return hits to pos
                marker in 0xD0..0xD7 || marker == 0x01 -> continue
            }
            val segLen = f.readUnsignedShort()
            if (segLen < 2 || pos + segLen > len) throw LocationStripException("Corrupt JPEG segment")
            val payloadAt = pos + 2
            val payloadLen = segLen - 2
            when (marker) {
                0xE1 -> {
                    val payload = ByteArray(payloadLen).also { f.readFully(it) }
                    when {
                        payload.startsWith(EXIF) -> {
                            val tiff = Tiff(payload, EXIF.size)
                            val n = tiff.gpsEntries()
                            if (n > 0) {
                                hits += n
                                if (clear) { tiff.clearGps(); f.seek(payloadAt); f.write(payload) }
                            }
                        }
                        payload.startsWith(XMP) || payload.startsWith(XMP_EXT) -> {
                            val header = if (payload.startsWith(XMP)) XMP.size else XMP_EXT.size
                            if ((header until payload.size).any { payload[it] != 0x20.toByte() }) {
                                hits++
                                if (clear) { java.util.Arrays.fill(payload, header, payload.size, 0x20); f.seek(payloadAt); f.write(payload) }
                            }
                        }
                    }
                }
                0xED -> {
                    val payload = ByteArray(payloadLen).also { f.readFully(it) }
                    val header = if (payload.startsWith(PHOTOSHOP)) PHOTOSHOP.size else 0
                    if ((header until payload.size).any { payload[it] != 0.toByte() }) {
                        hits++
                        if (clear) { java.util.Arrays.fill(payload, header, payload.size, 0); f.seek(payloadAt); f.write(payload) }
                    }
                }
            }
            pos += segLen
            if (marker == 0xDA) pos = afterScan(f, pos, len) ?: return hits to len
        }
        return hits to len
    }

    /** Skips entropy-coded data: returns the position of the next real marker (0xFF not followed by 0x00 or RSTn). */
    private fun afterScan(f: RandomAccessFile, from: Long, len: Long): Long? {
        f.seek(from)
        val buf = ByteArray(64 * 1024)
        var base = from
        var prevFF = false
        while (base < len) {
            val n = f.read(buf, 0, minOf(buf.size.toLong(), len - base).toInt())
            if (n <= 0) return null
            for (i in 0 until n) {
                val b = buf[i].toInt() and 0xFF
                if (prevFF && b != 0x00 && b !in 0xD0..0xD7 && b != 0xFF) return base + i - 1
                prevFF = b == 0xFF
            }
            base += n
        }
        return null
    }

    /** Next `FF D8 FF` after an image (appended MPF images); null when none. */
    private fun nextImage(f: RandomAccessFile, from: Long, len: Long): Long? {
        f.seek(from)
        val buf = ByteArray(64 * 1024)
        var base = from
        while (base + 2 < len) {
            val n = f.read(buf, 0, minOf(buf.size.toLong(), len - base).toInt())
            if (n <= 0) return null
            for (i in 0 until n - 2) {
                if (buf[i] == 0xFF.toByte() && buf[i + 1] == 0xD8.toByte() && buf[i + 2] == 0xFF.toByte()) return base + i
            }
            if (n < 3) return null
            base += n - 2 // overlap so a signature across the buffer edge is seen
            f.seek(base)
        }
        return null
    }

    private fun ByteArray.startsWith(p: ByteArray): Boolean = size >= p.size && p.indices.all { this[it] == p[it] }

    /** Minimal TIFF reader/writer over the EXIF block, bounds-checked on every access. */
    private class Tiff(private val b: ByteArray, private val base: Int) {
        private val little: Boolean = when {
            b.size >= base + 8 && b[base] == 'I'.code.toByte() && b[base + 1] == 'I'.code.toByte() -> true
            b.size >= base + 8 && b[base] == 'M'.code.toByte() && b[base + 1] == 'M'.code.toByte() -> false
            else -> throw LocationStripException("Corrupt EXIF header")
        }

        private fun u16(off: Int): Int {
            check(off, 2)
            val a = b[base + off].toInt() and 0xFF
            val c = b[base + off + 1].toInt() and 0xFF
            return if (little) a or (c shl 8) else (a shl 8) or c
        }

        private fun u32(off: Int): Long {
            check(off, 4)
            var v = 0L
            for (i in 0 until 4) {
                val byte = b[base + off + i].toLong() and 0xFF
                v = if (little) v or (byte shl (8 * i)) else (v shl 8) or byte
            }
            return v
        }

        private fun check(off: Int, len: Int) {
            if (off < 0 || len < 0 || base.toLong() + off + len > b.size) throw LocationStripException("Corrupt EXIF data")
        }

        private fun zero(off: Int, len: Int) {
            check(off, len)
            java.util.Arrays.fill(b, base + off, base + off + len, 0)
        }

        /** Offsets of every GPS IFD pointed to from IFD0 or IFD1 (thumbnail). */
        private fun gpsIfds(): List<Int> {
            val found = mutableListOf<Int>()
            var ifd = u32(4)
            var guard = 0
            while (ifd != 0L && guard++ < 2) {
                val off = ifd.toIntChecked()
                val n = u16(off)
                for (i in 0 until n) {
                    val e = off + 2 + 12 * i
                    if (u16(e) == GPS_IFD_TAG) found += u32(e + 8).toIntChecked()
                }
                ifd = u32(off + 2 + 12 * n)
            }
            return found
        }

        fun gpsEntries(): Int = gpsIfds().sumOf { u16(it) }

        fun clearGps() {
            for (gps in gpsIfds()) {
                val n = u16(gps)
                for (i in 0 until n) {
                    val e = gps + 2 + 12 * i
                    val size = typeSize(u16(e + 2)) * u32(e + 4)
                    if (size > 4) zero(u32(e + 8).toIntChecked(), size.toIntChecked())
                }
                // Count 0 and entries zeroed; the next-IFD pointer of a 0-entry IFD then reads as 0 (none).
                zero(gps, 2 + 12 * n + 4)
            }
        }

        private fun Long.toIntChecked(): Int = if (this in 0..Int.MAX_VALUE) toInt() else throw LocationStripException("Corrupt EXIF offset")

        private fun typeSize(type: Int): Long = when (type) {
            1, 2, 6, 7 -> 1
            3, 8 -> 2
            4, 9, 11, 13 -> 4
            5, 10, 12 -> 8
            else -> throw LocationStripException("Unknown EXIF type")
        }
    }
}

/** PNG: drops `eXIf` and XMP text chunks (PNG has no offsets, so the file is rewritten). */
internal object PngLocation {
    val SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private const val XMP_KEYWORD = "XML:com.adobe.xmp"

    fun strip(input: InputStream, output: OutputStream) {
        val data = DataInputStream(input)
        val sig = ByteArray(8).also { data.readFully(it) }
        if (!sig.contentEquals(SIGNATURE)) throw LocationStripException("Not a PNG")
        output.write(sig)
        while (true) {
            val chunk = readChunk(data) ?: throw LocationStripException("Truncated PNG")
            if (!isLocation(chunk)) chunk.writeTo(output)
            if (chunk.type == "IEND") return
        }
    }

    fun locationChunks(input: InputStream): List<String> {
        val data = DataInputStream(input)
        val sig = ByteArray(8).also { data.readFully(it) }
        if (!sig.contentEquals(SIGNATURE)) return listOf("signature")
        val left = mutableListOf<String>()
        while (true) {
            val chunk = readChunk(data) ?: return left
            if (isLocation(chunk)) left += chunk.type
            if (chunk.type == "IEND") return left
        }
    }

    private class Chunk(val type: String, val body: ByteArray, val crc: Int) {
        fun writeTo(out: OutputStream) {
            val d = java.io.DataOutputStream(out)
            d.writeInt(body.size)
            d.write(type.toByteArray(Charsets.ISO_8859_1))
            d.write(body)
            d.writeInt(crc)
            d.flush()
        }
    }

    private fun readChunk(d: DataInputStream): Chunk? {
        val length = try { d.readInt() } catch (_: EOFException) { return null }
        if (length < 0 || length > 256 * 1024 * 1024) throw LocationStripException("Corrupt PNG chunk")
        val type = ByteArray(4).also { d.readFully(it) }.toString(Charsets.ISO_8859_1)
        val body = ByteArray(length).also { d.readFully(it) }
        return Chunk(type, body, d.readInt())
    }

    private fun isLocation(c: Chunk): Boolean = when (c.type) {
        "eXIf" -> true
        "iTXt", "tEXt", "zTXt" -> c.body.size >= XMP_KEYWORD.length &&
            String(c.body, 0, XMP_KEYWORD.length, Charsets.ISO_8859_1) == XMP_KEYWORD
        else -> false
    }
}

/**
 * QuickTime/MP4, in place: zeroes location values. Walks the box tree (`moov`, `trak`, `udta`, `meta`, `ilst`, …)
 * with a [RandomAccessFile], so a multi-gigabyte video is never loaded into memory.
 */
internal object Mp4Location {
    private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "udta", "edts", "dinf", "stbl", "tref", "mvex", "moof", "traf")
    private const val XYZ = "©xyz"

    /** Zeroes every location value; returns how many were cleared. */
    fun strip(file: File): Int = RandomAccessFile(file, "rw").use { f -> walk(f, 0, f.length(), clear = true, depth = 0).size }

    /** Locations still present (box paths), for verification. */
    fun find(file: File): List<String> = RandomAccessFile(file, "r").use { f -> walk(f, 0, f.length(), clear = false, depth = 0) }

    private class Box(val type: String, val start: Long, val payload: Long, val end: Long)

    private fun boxes(f: RandomAccessFile, from: Long, to: Long): List<Box> {
        val out = mutableListOf<Box>()
        var pos = from
        while (pos + 8 <= to) {
            f.seek(pos)
            var size = f.readInt().toLong() and 0xFFFFFFFFL
            val type = ByteArray(4).also { f.readFully(it) }.toString(Charsets.ISO_8859_1)
            var header = 8L
            if (size == 1L) { size = f.readLong(); header = 16 }
            if (size == 0L) size = to - pos
            if (size < header || pos + size > to) throw LocationStripException("Corrupt video structure")
            out += Box(type, pos, pos + header, pos + size)
            pos += size
        }
        return out
    }

    private fun walk(f: RandomAccessFile, from: Long, to: Long, clear: Boolean, depth: Int): List<String> {
        if (depth > 12) throw LocationStripException("Video structure too deep")
        val hits = mutableListOf<String>()
        for (box in boxes(f, from, to)) {
            when (box.type) {
                in CONTAINERS -> hits += walk(f, box.payload, box.end, clear, depth + 1)
                "meta" -> hits += meta(f, box, clear, depth)
                XYZ -> if (nonZero(f, box.payload, box.end)) { hits += "xyz"; if (clear) zero(f, box.payload, box.end) }
                "loci" -> if (nonZero(f, box.payload + 4, box.end)) { hits += "loci"; if (clear) zero(f, box.payload + 4, box.end) }
            }
        }
        return hits
    }

    private fun meta(f: RandomAccessFile, box: Box, clear: Boolean, depth: Int): List<String> {
        // QuickTime `meta` is a plain container; ISO `meta` is a FullBox (4 bytes of version/flags first).
        val childrenAt = when {
            typeAt(f, box.payload + 4, box.end) == "hdlr" -> box.payload
            typeAt(f, box.payload + 8, box.end) == "hdlr" -> box.payload + 4
            else -> box.payload
        }
        val children = boxes(f, childrenAt, box.end)
        val locationKeys = children.firstOrNull { it.type == "keys" }?.let { locationKeyIndices(f, it) } ?: emptySet()
        val hits = mutableListOf<String>()
        for (child in children) {
            if (child.type != "ilst") continue
            for (item in boxes(f, child.payload, child.end)) {
                f.seek(item.start + 4)
                val index = f.readInt()
                if (index !in locationKeys && item.type != XYZ) continue
                for (data in boxes(f, item.payload, item.end).filter { it.type == "data" }) {
                    // `data`: 4 bytes type indicator + 4 bytes locale, then the value.
                    if (nonZero(f, data.payload + 8, data.end)) {
                        hits += "meta/ilst/$index"
                        if (clear) zero(f, data.payload + 8, data.end)
                    }
                }
            }
        }
        children.filter { it.type in CONTAINERS }.forEach { hits += walk(f, it.payload, it.end, clear, depth + 1) }
        return hits
    }

    /** 1-based indices of `keys` entries whose name mentions a location (e.g. `com.apple.quicktime.location.ISO6709`). */
    private fun locationKeyIndices(f: RandomAccessFile, keys: Box): Set<Int> {
        f.seek(keys.payload + 4)
        val count = f.readInt()
        if (count < 0 || count > 10_000) throw LocationStripException("Corrupt metadata keys")
        val out = mutableSetOf<Int>()
        var pos = keys.payload + 8
        for (i in 1..count) {
            if (pos + 8 > keys.end) throw LocationStripException("Corrupt metadata keys")
            f.seek(pos)
            val size = f.readInt().toLong() and 0xFFFFFFFFL
            if (size < 8 || pos + size > keys.end) throw LocationStripException("Corrupt metadata keys")
            f.skipBytes(4) // namespace
            val name = ByteArray((size - 8).toInt()).also { f.readFully(it) }.toString(Charsets.UTF_8).lowercase()
            if ("location" in name || "gps" in name) out += i
            pos += size
        }
        return out
    }

    private fun typeAt(f: RandomAccessFile, pos: Long, end: Long): String? {
        if (pos + 4 > end) return null
        f.seek(pos)
        return ByteArray(4).also { f.readFully(it) }.toString(Charsets.ISO_8859_1)
    }

    private fun nonZero(f: RandomAccessFile, from: Long, to: Long): Boolean {
        if (to <= from) return false
        f.seek(from)
        val buf = ByteArray(minOf(8192L, to - from).toInt())
        var left = to - from
        while (left > 0) {
            val n = minOf(buf.size.toLong(), left).toInt()
            f.readFully(buf, 0, n)
            for (i in 0 until n) if (buf[i] != 0.toByte()) return true
            left -= n
        }
        return false
    }

    private fun zero(f: RandomAccessFile, from: Long, to: Long) {
        if (to <= from) return
        f.seek(from)
        val zeros = ByteArray(minOf(8192L, to - from).toInt())
        var left = to - from
        while (left > 0) {
            val n = minOf(zeros.size.toLong(), left).toInt()
            f.write(zeros, 0, n)
            left -= n
        }
    }
}
