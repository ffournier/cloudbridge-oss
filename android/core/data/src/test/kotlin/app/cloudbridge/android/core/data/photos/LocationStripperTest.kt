// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Share's "Remove location": synthetic files only (made-up coordinates and names). */
class LocationStripperTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // A recognisable coordinate payload: 45/1, 30/1, 1234/100 as rationals.
    private val latValues = intArrayOf(45, 1, 30, 1, 1234, 100)

    internal fun latBytes(little: Boolean): ByteArray =
        ByteBuffer.allocate(24).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).apply { latValues.forEach { putInt(it) } }.array()

    @Test
    fun jpeg_gpsIfdEmptied_xmpBlanked_iptcZeroed_inPlace_forEveryAppendedImage_bothByteOrders() {
        for (little in listOf(true, false)) {
            val primary = jpeg(exif(little, withGps = true), xmp = true, iptc = true, scan = byteArrayOf(0x11, 0x22, 0xFF.toByte(), 0x00, 0x33))
            val appended = jpeg(exif(little, withGps = true), xmp = false, iptc = false, scan = byteArrayOf(0x44))
            val bytes = primary + appended
            val f = tmp.newFile("p-$little.jpg").apply { writeBytes(bytes) }
            assertEquals(MediaContainer.JPEG, LocationStripper.detect(f))
            assertTrue("synthetic file has location", JpegLocation.process(f, clear = false) > 0)
            val coords = latBytes(little)
            assertTrue("coordinates present before", indexOf(bytes, coords) >= 0)

            val out = LocationStripper(null).strip(f)

            assertEquals(f, out.file)
            assertFalse(out.convertedToJpeg)
            val after = f.readBytes()
            assertEquals("length unchanged (MPF offsets stay valid)", bytes.size, after.size)
            assertEquals(0, JpegLocation.process(f, clear = false))
            assertEquals("coordinates are gone, not just unreferenced", -1, indexOf(after, coords))
            assertEquals(-1, indexOf(after, "exif:GPSLatitude".toByteArray()))
            assertEquals(-1, indexOf(after, "Synthetic City".toByteArray()))
            assertTrue("orientation (IFD0) kept", indexOf(after, orientationEntry(little)) >= 0)
            assertTrue("camera make kept", indexOf(after, "SynthCam\u0000".toByteArray()) >= 0)
            assertTrue("scan data untouched", indexOf(after, byteArrayOf(0x11, 0x22, 0xFF.toByte(), 0x00, 0x33)) >= 0)
        }
    }

    @Test
    fun jpeg_withoutLocation_isUnchanged() {
        val bytes = jpeg(exif(little = true, withGps = false), xmp = false, iptc = false, scan = byteArrayOf(1, 2, 3))
        val f = tmp.newFile("clean.jpg").apply { writeBytes(bytes) }
        LocationStripper(null).strip(f)
        assertArrayEquals(bytes, f.readBytes())
    }

    @Test
    fun corruptJpeg_isRefused_neverPassedThrough() {
        val good = jpeg(exif(little = true, withGps = true), xmp = false, iptc = false, scan = byteArrayOf(1))
        // Point the GPS IFD past the end of the EXIF block.
        val bad = good.copyOf()
        val at = indexOf(bad, byteArrayOf(0x25, 0x88.toByte(), 4, 0, 1, 0, 0, 0))
        assertTrue(at > 0)
        bad[at + 8] = 0xF0.toByte(); bad[at + 9] = 0x7F
        val f = tmp.newFile("bad.jpg").apply { writeBytes(bad) }
        try {
            LocationStripper(null).strip(f)
            fail("must refuse")
        } catch (_: LocationStripException) {
        }
        val truncated = tmp.newFile("trunc.jpg").apply { writeBytes(good.copyOf(12)) }
        try {
            LocationStripper(null).strip(truncated)
            fail("must refuse")
        } catch (_: LocationStripException) {
        }
    }

    @Test
    fun png_exifAndXmpChunksDropped_imageChunksKept() {
        val png = ByteArrayOutputStream().apply {
            write(PngLocation.SIGNATURE)
            write(pngChunk("IHDR", ByteArray(13) { 1 }))
            write(pngChunk("eXIf", exif(little = true, withGps = true).copyOfRange(6, exif(true, true).size)))
            write(pngChunk("iTXt", "XML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000<x:xmpmeta exif:GPSLatitude=\"45,30N\"/>".toByteArray()))
            write(pngChunk("tEXt", "Comment\u0000hello".toByteArray()))
            write(pngChunk("IDAT", byteArrayOf(9, 8, 7)))
            write(pngChunk("IEND", ByteArray(0)))
        }.toByteArray()
        val f = tmp.newFile("a.png").apply { writeBytes(png) }
        assertEquals(MediaContainer.PNG, LocationStripper.detect(f))
        LocationStripper(null).strip(f)
        val after = f.readBytes()
        assertEquals(-1, indexOf(after, "eXIf".toByteArray()))
        assertEquals(-1, indexOf(after, "GPSLatitude".toByteArray()))
        assertTrue(indexOf(after, "Comment".toByteArray()) > 0)
        assertTrue(indexOf(after, byteArrayOf(9, 8, 7)) > 0)
    }

    @Test
    fun quickTime_locationKeysAndUserDataZeroed_inPlace_otherMetadataKept() {
        val iso = "+45.5000+009.2000+120.000/".toByteArray()
        val mov = mov(iso)
        val f = tmp.newFile("v.mov").apply { writeBytes(mov) }
        assertEquals(MediaContainer.QUICKTIME_MP4, LocationStripper.detect(f))
        assertEquals(3, Mp4Location.find(f).size) // ©xyz in udta, the ISO6709 key, the location name key

        LocationStripper(null).strip(f)

        val after = f.readBytes()
        assertEquals(mov.size, after.size)
        assertEquals(-1, indexOf(after, iso))
        assertEquals(-1, indexOf(after, "Synthetic Park".toByteArray()))
        assertTrue("non-location metadata kept", indexOf(after, "SynthCam".toByteArray()) > 0)
        assertTrue("key names kept, values gone", indexOf(after, "com.apple.quicktime.location.ISO6709".toByteArray()) > 0)
        assertTrue("media data untouched", indexOf(after, "MEDIA-BYTES".toByteArray()) > 0)
        assertTrue(Mp4Location.find(f).isEmpty())
    }

    @Test
    fun heif_isReencoded_orRefusedWithoutAnEncoder() {
        val heic = ByteBuffer.allocate(24).put(box("ftyp", "heic".toByteArray() + ByteArray(8))).array()
        val f = tmp.newFile("IMG_0001.HEIC").apply { writeBytes(heic) }
        assertEquals(MediaContainer.HEIF, LocationStripper.detect(f))
        try {
            LocationStripper(null).strip(f)
            fail("no encoder: refused")
        } catch (_: LocationStripException) {
        }
        val clean = jpeg(exif(little = true, withGps = false), xmp = false, iptc = false, scan = byteArrayOf(5))
        val result = LocationStripper { _, target -> target.writeBytes(clean) }.strip(f)
        assertTrue(result.convertedToJpeg)
        assertEquals("IMG_0001.jpg", result.file.name)
        assertFalse("the HEIC copy is gone", f.exists())
        // An encoder that keeps GPS is caught by the re-scan.
        val g = tmp.newFile("IMG_0002.HEIC").apply { writeBytes(heic) }
        val leaky = jpeg(exif(little = true, withGps = true), xmp = false, iptc = false, scan = byteArrayOf(5))
        try {
            LocationStripper { _, target -> target.writeBytes(leaky) }.strip(g)
            fail("leaky conversion refused")
        } catch (_: LocationStripException) {
        }
    }

    // --- synthetic builders ---

    private fun orientationEntry(little: Boolean): ByteArray =
        ByteBuffer.allocate(12).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
            .putShort(0x0112).putShort(3).putInt(1).putShort(6).putShort(0).array()

    /** APP1 payload: "Exif\0\0" + TIFF with IFD0 (Make, Orientation, GPS pointer) and a GPS IFD with rationals. */
    internal fun exif(little: Boolean, withGps: Boolean): ByteArray {
        val order = if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        val tiff = ByteBuffer.allocate(200).order(order)
        tiff.put(if (little) "II".toByteArray() else "MM".toByteArray()).putShort(42).putInt(8)
        val ifd0Entries = if (withGps) 3 else 2
        val ifd0End = 8 + 2 + 12 * ifd0Entries + 4
        val makeAt = ifd0End
        val gpsAt = makeAt + 9
        tiff.putShort(ifd0Entries.toShort())
        tiff.putShort(0x010F).putShort(2).putInt(9).putInt(makeAt)              // Make → "SynthCam\0"
        tiff.putShort(0x0112).putShort(3).putInt(1).putShort(6).putShort(0)     // Orientation = 6
        if (withGps) tiff.putShort(0x8825.toShort()).putShort(4).putInt(1).putInt(gpsAt)
        tiff.putInt(0)
        tiff.put("SynthCam\u0000".toByteArray())
        if (withGps) {
            val latAt = gpsAt + 2 + 12 * 2 + 4
            tiff.putShort(2)
            tiff.putShort(1).putShort(2).putInt(2).put("N".toByteArray()).put(0).putShort(0) // GPSLatitudeRef "N\0"
            tiff.putShort(2).putShort(5).putInt(3).putInt(latAt)                                   // GPSLatitude
            tiff.putInt(0)
            latValues.forEach { tiff.putInt(it) }
        }
        val body = tiff.array().copyOf(tiff.position())
        return "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + body
    }

    private fun segment(marker: Int, payload: ByteArray): ByteArray =
        byteArrayOf(0xFF.toByte(), marker.toByte(), ((payload.size + 2) shr 8).toByte(), ((payload.size + 2) and 0xFF).toByte()) + payload

    internal fun jpeg(exif: ByteArray, xmp: Boolean, iptc: Boolean, scan: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        out.write(segment(0xE1, exif))
        if (xmp) out.write(segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta exif:GPSLatitude=\"45,30.2N\"/>".toByteArray(Charsets.ISO_8859_1)))
        if (iptc) out.write(segment(0xED, "Photoshop 3.0\u00008BIM\u0004\u0004Synthetic City".toByteArray(Charsets.ISO_8859_1)))
        out.write(segment(0xDB, ByteArray(65) { 1 }))
        out.write(segment(0xDA, byteArrayOf(1, 1, 0, 0, 0x3F, 0)))
        out.write(scan)
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private fun pngChunk(type: String, body: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        DataOutputStream(this).apply { writeInt(body.size); write(type.toByteArray()); write(body); writeInt(0x12345678) }
    }.toByteArray()

    private fun box(type: String, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + payload.size).putInt(8 + payload.size).put(type.toByteArray(Charsets.ISO_8859_1)).put(payload).array()

    private fun dataBox(value: ByteArray): ByteArray = box("data", ByteBuffer.allocate(8).putInt(1).putInt(0).array() + value)

    private fun keyEntry(name: String): ByteArray {
        val n = name.toByteArray()
        return ByteBuffer.allocate(8 + n.size).putInt(8 + n.size).put("mdta".toByteArray()).put(n).array()
    }

    private fun item(index: Int, value: ByteArray): ByteArray {
        val d = dataBox(value)
        return ByteBuffer.allocate(8 + d.size).putInt(8 + d.size).putInt(index).put(d).array()
    }

    /** ftyp qt + moov(udta(©xyz), meta(hdlr, keys, ilst)) + mdat. */
    private fun mov(iso: ByteArray): ByteArray {
        val xyz = box("©xyz", ByteBuffer.allocate(4).putShort(iso.size.toShort()).putShort(0x15C7).array() + iso)
        val udta = box("udta", xyz)
        val hdlr = box("hdlr", ByteArray(4) + "mdta".toByteArray().let { ByteArray(4) + it } + ByteArray(12))
        val keys = box(
            "keys",
            ByteBuffer.allocate(8).putInt(0).putInt(3).array() +
                keyEntry("com.apple.quicktime.make") + keyEntry("com.apple.quicktime.location.ISO6709") + keyEntry("com.apple.quicktime.location.name"),
        )
        val ilst = box("ilst", item(1, "SynthCam".toByteArray()) + item(2, iso) + item(3, "Synthetic Park".toByteArray()))
        val meta = box("meta", hdlr + keys + ilst)
        val moov = box("moov", box("mvhd", ByteArray(100)) + udta + meta)
        return box("ftyp", "qt  ".toByteArray() + ByteArray(4) + "qt  ".toByteArray()) + moov + box("mdat", "MEDIA-BYTES".toByteArray())
    }

    internal fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    @Suppress("unused")
    private fun File.text() = readBytes().toString(Charsets.ISO_8859_1)
}
