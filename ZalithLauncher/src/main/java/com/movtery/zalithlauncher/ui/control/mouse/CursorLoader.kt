// CursorLoader.kt
// Lee punteros de mouse en .ani (animado), .cur, .ico, PNG/WebP/JPEG y packs .zip.
// Sin dependencias externas. Cambia el paquete al de Zalith.
//
// Uso:
//   val cursor = contentResolver.openInputStream(uri)?.use { CursorLoader.load(it) }
//   val bitmap = cursor?.frameAt(SystemClock.uptimeMillis() - startTime)
//   // dibuja "bitmap" restando (cursor.hotspotX, cursor.hotspotY) a la posicion del puntero
//
//   val pack = contentResolver.openInputStream(zipUri)?.use { CursorLoader.loadZip(it) }
//   // pack: Map<nombre del archivo, CursorImage>

package com.movtery.zalithlauncher.ui.control.mouse

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

/** Un puntero listo para dibujar, estatico o animado. */
class CursorImage internal constructor(
    /** Un bitmap por cada imagen distinta del puntero. */
    val frames: List<Bitmap>,
    /** Orden de reproduccion: indices dentro de [frames]. */
    val steps: IntArray,
    /** Duracion en ms de cada paso. */
    val stepDurationsMs: LongArray,
    /** Punto de clic dentro de la imagen, en pixeles. */
    val hotspotX: Int,
    val hotspotY: Int,
) {
    val isAnimated: Boolean get() = steps.size > 1
    val totalDurationMs: Long = stepDurationsMs.sum()
    val width: Int get() = frames[0].width
    val height: Int get() = frames[0].height

    /** Punto de clic como porcentaje del tamano de la imagen (lo que usa el editor de hotspot). */
    val hotspotXPercent: Int get() = (hotspotX * 100 / width.coerceAtLeast(1)).coerceIn(0, 100)
    val hotspotYPercent: Int get() = (hotspotY * 100 / height.coerceAtLeast(1)).coerceIn(0, 100)

    /** Devuelve el bitmap que toca mostrar tras [elapsedMs] ms (la animacion se repite). */
    fun frameAt(elapsedMs: Long): Bitmap {
        if (!isAnimated || totalDurationMs <= 0L) return frames[steps[0]]
        var t = elapsedMs % totalDurationMs
        for (i in steps.indices) {
            if (t < stepDurationsMs[i]) return frames[steps[i]]
            t -= stepDurationsMs[i]
        }
        return frames[steps.last()]
    }
}

internal class DecodedFrame(val bitmap: Bitmap, val hotX: Int, val hotY: Int)

object CursorLoader {
    private const val MAX_FILE_BYTES = 100 * 1024 * 1024

    /** true si los primeros bytes son .ani, .cur o .ico (formatos que hay que decodificar aqui). */
    fun needsCustomDecoder(head: ByteArray): Boolean =
        AniParser.isAni(head) || IcoParser.isIcoOrCur(head)

    /** Carga un solo cursor. Devuelve null si el formato no es valido. */
    fun load(data: ByteArray): CursorImage? = try {
        when {
            AniParser.isAni(data) -> AniParser.parse(data)
            IcoParser.isIcoOrCur(data) -> IcoParser.decode(data)?.let { single(it) }
            else -> BitmapFactory.decodeByteArray(data, 0, data.size)
                ?.let { single(DecodedFrame(it, 0, 0)) }
        }
    } catch (e: Exception) {
        null
    } catch (e: OutOfMemoryError) {
        null // cursor demasiado grande para la memoria del telefono
    }

    fun load(input: InputStream): CursorImage? = load(readLimited(input))

    /** Carga todos los .ani/.cur/.ico/.png de un zip. Clave = nombre dentro del zip. */
    fun loadZip(input: InputStream): Map<String, CursorImage> {
        val out = LinkedHashMap<String, CursorImage>()
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val name = entry.name.lowercase()
                val wanted = name.endsWith(".ani") || name.endsWith(".cur") ||
                    name.endsWith(".ico") || name.endsWith(".png")
                if (!entry.isDirectory && wanted) {
                    val bytes = readLimited(zip)
                    load(bytes)?.let { out[entry!!.name] = it }
                }
                entry = zip.nextEntry
            }
        }
        return out
    }

    private fun single(f: DecodedFrame) = CursorImage(
        frames = listOf(f.bitmap),
        steps = intArrayOf(0),
        stepDurationsMs = longArrayOf(0L),
        hotspotX = f.hotX,
        hotspotY = f.hotY,
    )

    /** Lee hasta MAX_FILE_BYTES para evitar zips o archivos gigantes. */
    private fun readLimited(input: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_FILE_BYTES) throw java.io.IOException("Archivo demasiado grande")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}

// ---------------------------------------------------------------------------
// .ani  (RIFF 'ACON')
// ---------------------------------------------------------------------------
internal object AniParser {
    private const val AF_ICON = 0x1
    private const val AF_SEQUENCE = 0x2
    private const val JIFFY_MS = 1000.0 / 60.0

    private class State {
        var steps = 0
        var jifRate = 10
        var flags = 0
        var rates: IntArray? = null
        var seq: IntArray? = null
        val icons = ArrayList<ByteArray>()
    }

    fun isAni(d: ByteArray): Boolean =
        d.size >= 12 && fourcc(d, 0) == "RIFF" && fourcc(d, 8) == "ACON"

    fun parse(d: ByteArray): CursorImage? {
        val bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val st = State()
        walk(d, bb, 12, d.size, st)

        if (st.icons.isEmpty()) return null
        if (st.flags and AF_ICON == 0) return null // frames "crudos": no soportado

        val decoded = st.icons.map { IcoParser.decode(it) ?: return null }
        val stepCount = if (st.steps > 0) st.steps else decoded.size

        val seq = st.seq
        val steps = IntArray(stepCount) { i ->
            val idx = if (st.flags and AF_SEQUENCE != 0 && seq != null && i < seq.size) seq[i] else i
            idx.coerceIn(0, decoded.size - 1)
        }
        val durations = LongArray(stepCount) { i ->
            val jif = st.rates?.getOrNull(i) ?: st.jifRate
            (jif.coerceAtLeast(1) * JIFFY_MS).toLong().coerceAtLeast(10L)
        }

        val first = decoded[steps[0]]
        return CursorImage(
            frames = decoded.map { it.bitmap },
            steps = steps,
            stepDurationsMs = durations,
            hotspotX = first.hotX,
            hotspotY = first.hotY,
        )
    }

    private fun walk(d: ByteArray, bb: ByteBuffer, start: Int, end: Int, st: State) {
        var p = start
        while (p + 8 <= end) {
            val id = fourcc(d, p)
            val size = bb.getInt(p + 4)
            val body = p + 8
            if (size < 0 || body.toLong() + size > d.size) break
            when (id) {
                "anih" -> if (size >= 36) {
                    st.steps = bb.getInt(body + 8)
                    st.jifRate = bb.getInt(body + 28)
                    st.flags = bb.getInt(body + 32)
                }
                "rate" -> st.rates = IntArray(size / 4) { bb.getInt(body + it * 4) }
                "seq " -> st.seq = IntArray(size / 4) { bb.getInt(body + it * 4) }
                "icon" -> st.icons.add(d.copyOfRange(body, body + size))
                "LIST" -> if (size >= 4) {
                    // Solo entramos en LIST 'fram'; 'INFO' (titulo/autor) se ignora.
                    if (fourcc(d, body) == "fram") walk(d, bb, body + 4, body + size, st)
                }
            }
            p = body + size + (size and 1) // los chunks se alinean a par
        }
    }

    private fun fourcc(d: ByteArray, o: Int) = String(d, o, 4, Charsets.ISO_8859_1)
}

// ---------------------------------------------------------------------------
// .cur / .ico
// ---------------------------------------------------------------------------
internal object IcoParser {
    private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    fun isIcoOrCur(d: ByteArray): Boolean =
        d.size >= 22 && u8(d, 0) == 0 && u8(d, 1) == 0 &&
            (u8(d, 2) == 1 || u8(d, 2) == 2) && u8(d, 3) == 0 && (u8(d, 4) or (u8(d, 5) shl 8)) > 0

    /** Elige la imagen mas grande del archivo y devuelve bitmap + punto de clic. */
    fun decode(d: ByteArray): DecodedFrame? {
        if (!isIcoOrCur(d)) return null
        val bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val isCur = u8(d, 2) == 2
        val count = bb.getShort(4).toInt() and 0xFFFF

        var bestArea = -1
        var bestOff = 0
        var bestSize = 0
        var bestHx = 0
        var bestHy = 0
        for (i in 0 until count) {
            val e = 6 + i * 16
            if (e + 16 > d.size) break
            val w = u8(d, e).let { if (it == 0) 256 else it }
            val h = u8(d, e + 1).let { if (it == 0) 256 else it }
            val size = bb.getInt(e + 8)
            val off = bb.getInt(e + 12)
            if (size <= 0 || off < 0 || off.toLong() + size > d.size) continue
            val area = w * h
            if (area > bestArea) {
                bestArea = area
                bestOff = off
                bestSize = size
                // En .cur: planes = hotspot X, bitCount = hotspot Y
                bestHx = if (isCur) bb.getShort(e + 4).toInt() and 0xFFFF else 0
                bestHy = if (isCur) bb.getShort(e + 6).toInt() and 0xFFFF else 0
            }
        }
        if (bestArea < 0) return null

        val img = d.copyOfRange(bestOff, bestOff + bestSize)
        val bmp = if (img.size > 4 && img.copyOfRange(0, 4).contentEquals(PNG_SIG)) {
            BitmapFactory.decodeByteArray(img, 0, img.size)
        } else {
            decodeDib(img)
        } ?: return null

        return DecodedFrame(bmp, bestHx.coerceIn(0, bmp.width - 1), bestHy.coerceIn(0, bmp.height - 1))
    }

    /** DIB dentro de un .ico/.cur: alto doble (imagen XOR + mascara AND). */
    private fun decodeDib(d: ByteArray): Bitmap? {
        if (d.size < 40) return null
        val bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val headerSize = bb.getInt(0)
        val width = bb.getInt(4)
        val height = Math.abs(bb.getInt(8)) / 2
        val bpp = bb.getShort(14).toInt() and 0xFFFF
        val compression = bb.getInt(16)
        val clrUsed = bb.getInt(32)
        if (width <= 0 || height <= 0 || width > 1024 || height > 1024) return null
        if (compression != 0 && compression != 3) return null // BI_RGB o BI_BITFIELDS

        var pos = headerSize
        if (compression == 3 && headerSize == 40) pos += 12 // 3 mascaras de color
        val paletteCount = if (bpp <= 8) (if (clrUsed > 0) clrUsed else 1 shl bpp) else 0
        val palette = IntArray(paletteCount) { i ->
            val o = pos + i * 4
            if (o + 3 >= d.size) 0
            else (0xFF shl 24) or (u8(d, o + 2) shl 16) or (u8(d, o + 1) shl 8) or u8(d, o)
        }
        pos += paletteCount * 4

        val xorStride = ((width * bpp + 31) / 32) * 4
        if (pos + xorStride.toLong() * height > d.size) return null
        val andOffset = pos + xorStride * height
        val andStride = ((width + 31) / 32) * 4
        val hasMask = andOffset.toLong() + andStride.toLong() * height <= d.size

        val pixels = IntArray(width * height)
        var anyAlpha = false
        for (y in 0 until height) {
            val srcRow = height - 1 - y // el DIB va de abajo hacia arriba
            val rowOff = pos + srcRow * xorStride
            for (x in 0 until width) {
                val argb: Int = when (bpp) {
                    32 -> {
                        val o = rowOff + x * 4
                        val a = u8(d, o + 3)
                        if (a != 0) anyAlpha = true
                        (a shl 24) or (u8(d, o + 2) shl 16) or (u8(d, o + 1) shl 8) or u8(d, o)
                    }
                    24 -> {
                        val o = rowOff + x * 3
                        (0xFF shl 24) or (u8(d, o + 2) shl 16) or (u8(d, o + 1) shl 8) or u8(d, o)
                    }
                    8 -> palette.getOrElse(u8(d, rowOff + x)) { 0 }
                    4 -> {
                        val b = u8(d, rowOff + x / 2)
                        palette.getOrElse(if (x % 2 == 0) b shr 4 else b and 0xF) { 0 }
                    }
                    1 -> palette.getOrElse((u8(d, rowOff + x / 8) shr (7 - x % 8)) and 1) { 0 }
                    else -> return null
                }
                pixels[y * width + x] = argb
            }
        }

        // 32 bpp sin alfa real: el alfa es 0 en todos los pixeles, hay que usar la mascara.
        if (bpp == 32 && !anyAlpha) {
            for (i in pixels.indices) pixels[i] = pixels[i] or (0xFF shl 24)
        }
        if (hasMask && (bpp != 32 || !anyAlpha)) {
            for (y in 0 until height) {
                val srcRow = height - 1 - y
                for (x in 0 until width) {
                    val bit = (u8(d, andOffset + srcRow * andStride + x / 8) shr (7 - x % 8)) and 1
                    if (bit == 1) pixels[y * width + x] = 0
                }
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }
}
