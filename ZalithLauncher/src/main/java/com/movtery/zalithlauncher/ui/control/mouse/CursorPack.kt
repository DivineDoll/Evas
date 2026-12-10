// CursorPack.kt
// Importa cursores desde un .customcursor, un .zip cualquiera o un solo archivo.
// Va en: ZalithLauncher/src/main/java/com/movtery/zalithlauncher/ui/control/mouse/

package com.movtery.zalithlauncher.ui.control.mouse

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/** Una forma importada: el archivo donde quedo y su punto de clic (porcentaje 0-100). */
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

    /** Palabras del nombre de archivo que indican cada forma, en orden de prueba. */
    private val KEYWORDS: List<Pair<String, Set<String>>> = listOf(
        "not_allowed" to setOf("unavailable", "notallowed", "forbidden", "nodrop", "denied", "prohibited", "no"),
        "link" to setOf("link", "hand", "pointing", "finger", "pointer"),
        "ibeam" to setOf("text", "ibeam", "beam"),
        "crosshair" to setOf("precision", "cross", "crosshair"),
        "resize_ns" to setOf("vertical", "ns"),
        "resize_ew" to setOf("horizontal", "ew"),
        "resize_all" to setOf("move", "all", "sizeall"),
        "arrow" to setOf("normal", "arrow", "default", "cursor"),
    )

    private val CURSOR_EXTS = setOf("ani", "cur", "ico", "png", "gif")

    /** Si hay varios archivos para una misma forma gana el de mejor formato (animado primero). */
    private val EXT_RANK = mapOf("ani" to 0, "cur" to 1, "ico" to 2, "gif" to 3, "png" to 4)

    private const val MAX_ENTRY_BYTES = 8 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 64 * 1024 * 1024
    private const val MAX_ENTRIES = 64

    private class Pending(val shape: String, val data: ByteArray, val hx: Int?, val hy: Int?)

    /**
     * Importa lo que haya en [input]:
     *  - un .zip / .customcursor (con o sin pack.json): cada archivo va a su forma
     *  - un solo cursor (.ani .cur .ico .png .gif): se usa para la flecha y la mano
     * @param targets forma -> archivo destino (los *PointerFile de MouseLayout.kt)
     * Todo o nada: si algo no es valido no se escribe nada. Lanza IOException con el motivo.
     * Llamar fuera del hilo principal.
     */
    fun importAny(input: InputStream, targets: Map<String, File>): CursorPackResult {
        val data = readLimited(input, MAX_TOTAL_BYTES)
        return if (isZip(data)) importZip(data, targets) else importSingle(data, targets)
    }

    /**
     * Importa varios archivos elegidos a la vez (cursores sueltos, zips o una mezcla).
     * Un solo archivo suelto se usa para la flecha y la mano; varios se reparten por nombre.
     * @param files pares (nombre del archivo, contenido)
     */
    fun importFiles(files: List<Pair<String, ByteArray>>, targets: Map<String, File>): CursorPackResult {
        if (files.isEmpty()) throw IOException("No elegiste ningun archivo")
        if (files.size == 1) {
            val data = files[0].second
            return if (isZip(data)) importZip(data, targets) else importSingle(data, targets)
        }
        val all = LinkedHashMap<String, ByteArray>()
        for ((name, data) in files) {
            if (isZip(data)) readZip(ByteArrayInputStream(data)).forEach { (n, b) -> all[n] = b }
            else all[name] = data
        }
        val manifest = all["pack.json"]
        return if (manifest != null) fromManifest(all, manifest, targets) else fromNames(all, targets)
    }

    /** Adivina la forma por el nombre del archivo ("Normal Select.ani" -> arrow). */
    fun guessShape(fileName: String): String? {
        val stem = fileName.substringAfterLast('/').substringBeforeLast('.')
        val low = stem.lowercase().trim()
        if (low in SHAPES) return low
        val spaced = stem.replace(Regex("([a-z])([A-Z])"), "\$1 \$2").lowercase()
        val tokens = Regex("[a-z0-9]+").findAll(spaced).map { it.value }.toSet()
        if ("not" in tokens && "allowed" in tokens) return "not_allowed"
        for ((shape, words) in KEYWORDS) {
            if (tokens.any { it in words }) return shape
        }
        return null
    }

    // ------------------------------------------------------------------ un solo archivo
    private fun importSingle(data: ByteArray, targets: Map<String, File>): CursorPackResult {
        val cursor = CursorLoader.load(data) ?: throw IOException("El archivo no es un cursor valido")
        val pending = listOf("arrow", "link")
            .filter { targets[it] != null }
            .map { Pending(it, data, cursor.hotspotXPercent, cursor.hotspotYPercent) }
        return commit(pending, targets, "Cursor", "")
    }

    // ------------------------------------------------------------------ zip
    private fun importZip(data: ByteArray, targets: Map<String, File>): CursorPackResult {
        val files = readZip(ByteArrayInputStream(data))
        val manifestBytes = files["pack.json"]
        return if (manifestBytes != null) fromManifest(files, manifestBytes, targets)
        else fromNames(files, targets)
    }

    /** Pack con pack.json: forma, archivo y punto de clic vienen declarados. */
    private fun fromManifest(
        files: Map<String, ByteArray>,
        manifestBytes: ByteArray,
        targets: Map<String, File>,
    ): CursorPackResult {
        val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
        if (manifest.optInt("format", 1) > 1) {
            throw IOException("Este pack es de una version mas nueva que la app")
        }
        val cursors = manifest.optJSONObject("cursors") ?: throw IOException("pack.json no tiene 'cursors'")

        val pending = ArrayList<Pending>()
        for (shape in SHAPES) {
            val c = cursors.optJSONObject(shape) ?: continue
            if (targets[shape] == null) continue
            val fileName = c.optString("file").replace('\\', '/')
            val data = files[fileName] ?: throw IOException("Falta el archivo '$fileName' del pack")
            val cursor = CursorLoader.load(data) ?: throw IOException("'$fileName' no es un cursor valido")
            val hot = c.optJSONArray("hotspot")?.takeIf { it.length() >= 2 }
            val hx = hot?.optInt(0)?.coerceIn(0, 100) ?: cursor.hotspotXPercent
            val hy = hot?.optInt(1)?.coerceIn(0, 100) ?: cursor.hotspotYPercent
            pending.add(Pending(shape, data, hx, hy))
        }
        return commit(
            pending, targets,
            manifest.optString("name", "Pack"),
            manifest.optString("author", ""),
        )
    }

    /** Archivos sin pack.json: se adivina la forma de cada uno por su nombre. */
    private fun fromNames(files: Map<String, ByteArray>, targets: Map<String, File>): CursorPackResult {
        class Candidate(val rank: Int, val name: String, val bytes: ByteArray)

        val best = LinkedHashMap<String, Candidate>()
        val unmatched = ArrayList<String>()
        for ((name, bytes) in files) {
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext !in CURSOR_EXTS) continue
            val shape = guessShape(name)
            if (shape == null) {
                unmatched.add(name.substringAfterLast('/'))
                continue
            }
            val cand = Candidate(EXT_RANK[ext] ?: 9, name, bytes)
            val cur = best[shape]
            if (cur == null || cand.rank < cur.rank || (cand.rank == cur.rank && cand.name < cur.name)) {
                best[shape] = cand
            }
        }
        val pending = ArrayList<Pending>()
        for ((shape, c) in best) {
            if (targets[shape] == null) continue
            val cursor = CursorLoader.load(c.bytes) ?: throw IOException("'${c.name}' no es un cursor valido")
            pending.add(Pending(shape, c.bytes, cursor.hotspotXPercent, cursor.hotspotYPercent))
        }
        if (pending.isEmpty() && unmatched.isNotEmpty()) {
            throw IOException(
                "No supe a que forma pertenece: " + unmatched.take(6).joinToString(", ") +
                    ". Nombra los archivos arrow, link, ibeam, crosshair, resize_ns, resize_ew, resize_all o not_allowed."
            )
        }
        return commit(pending, targets, "Pack", "")
    }

    // ------------------------------------------------------------------ comunes
    /** Todo validado: ahora si se escribe. */
    private fun commit(
        pending: List<Pending>,
        targets: Map<String, File>,
        name: String,
        author: String,
    ): CursorPackResult {
        if (pending.isEmpty()) throw IOException("No encontre ningun cursor que se pueda usar")
        val entries = pending.map { p ->
            val dest = targets.getValue(p.shape)
            dest.parentFile?.mkdirs()
            dest.writeBytes(p.data)
            CursorPackEntry(p.shape, dest, p.hx, p.hy)
        }
        return CursorPackResult(name, author, entries)
    }

    private fun isZip(d: ByteArray): Boolean =
        d.size > 4 && d[0] == 'P'.code.toByte() && d[1] == 'K'.code.toByte()

    private fun readLimited(input: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            total += n
            if (total > max) throw IOException("El archivo es demasiado grande")
            out.write(chunk, 0, n)
        }
        return out.toByteArray()
    }

    /** Lee el zip en memoria con limites de tamano y de numero de archivos. */
    private fun readZip(input: InputStream): Map<String, ByteArray> {
        val out = HashMap<String, ByteArray>()
        var total = 0
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    if (out.size >= MAX_ENTRIES) throw IOException("El pack tiene demasiados archivos")
                    val buf = ByteArrayOutputStream()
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
