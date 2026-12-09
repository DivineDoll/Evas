// CursorPack.kt
// Lee un pack .customcursor (zip con pack.json + archivos) y deja cada archivo
// en el puntero de la forma que le corresponde. Va en:
//   ZalithLauncher/src/main/java/com/movtery/zalithlauncher/ui/control/mouse/

package com.movtery.zalithlauncher.ui.control.mouse

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/** Una forma importada: el archivo donde quedo y su punto de clic (porcentaje 0-100), si el pack lo trae. */
class CursorPackEntry(
    val shape: String,
    val file: File,
    val hotspotXPercent: Int?,
    val hotspotYPercent: Int?,
)

class CursorPackResult(
    val name: String,
    val author: String,
    val entries: List<CursorPackEntry>,
)

object CursorPackImporter {
    /** Claves de forma que entiende el pack.json. */
    val SHAPES = listOf(
        "arrow", "link", "ibeam", "crosshair",
        "resize_ns", "resize_ew", "resize_all", "not_allowed",
    )

    private const val MAX_ENTRY_BYTES = 8 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 64 * 1024 * 1024
    private const val MAX_ENTRIES = 64

    /**
     * Importa un pack.
     * @param targets forma -> archivo destino (los *PointerFile de MouseLayout.kt)
     * Todo o nada: si algo del pack no es valido, no se escribe ningun archivo.
     * Lanza una excepcion con el motivo si el pack no sirve. Llamar fuera del hilo principal.
     */
    fun import(input: InputStream, targets: Map<String, File>): CursorPackResult {
        val files = readZip(input)

        val manifestBytes = files["pack.json"] ?: throw IOException("El pack no tiene pack.json")
        val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
        if (manifest.optInt("format", 1) > 1) {
            throw IOException("Este pack es de una version mas nueva que la app")
        }
        val cursors = manifest.optJSONObject("cursors") ?: throw IOException("pack.json no tiene 'cursors'")

        class Pending(val shape: String, val data: ByteArray, val hx: Int?, val hy: Int?)

        val pending = ArrayList<Pending>()
        for (shape in SHAPES) {
            val c = cursors.optJSONObject(shape) ?: continue
            if (targets[shape] == null) continue
            val fileName = c.optString("file").replace('\\', '/')
            val data = files[fileName] ?: throw IOException("Falta el archivo '$fileName' del pack")
            // se prueba a decodificar para no dejar un archivo roto como puntero
            if (CursorLoader.load(data) == null) throw IOException("'$fileName' no es un cursor valido")
            val hot = c.optJSONArray("hotspot")
            val hx = hot?.takeIf { it.length() >= 2 }?.optInt(0)?.coerceIn(0, 100)
            val hy = hot?.takeIf { it.length() >= 2 }?.optInt(1)?.coerceIn(0, 100)
            pending.add(Pending(shape, data, hx, hy))
        }
        if (pending.isEmpty()) throw IOException("El pack no trae ninguna forma que se pueda usar")

        // todo valido: ahora si se escribe
        val entries = pending.map { p ->
            val dest = targets.getValue(p.shape)
            dest.parentFile?.mkdirs()
            dest.writeBytes(p.data)
            CursorPackEntry(p.shape, dest, p.hx, p.hy)
        }
        return CursorPackResult(
            name = manifest.optString("name", "Pack"),
            author = manifest.optString("author", ""),
            entries = entries,
        )
    }

    /** Lee el zip en memoria con limites de tamano y numero de archivos. */
    private fun readZip(input: InputStream): Map<String, ByteArray> {
        val out = HashMap<String, ByteArray>()
        var total = 0
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    if (out.size >= MAX_ENTRIES) throw IOException("El pack tiene demasiados archivos")
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    var size = 0
                    while (true) {
                        val n = zip.read(chunk)
                        if (n < 0) break
                        size += n
                        total += n
                        if (size > MAX_ENTRY_BYTES || total > MAX_TOTAL_BYTES) {
                            throw IOException("El pack es demasiado grande")
                        }
                        buf.write(chunk, 0, n)
                    }
                    out[entry.name.replace('\\', '/')] = buf.toByteArray()
                }
                entry = zip.nextEntry
            }
        }
        return out
    }
}
