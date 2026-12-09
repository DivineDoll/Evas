// CustomCursorImage.kt
// Va en la misma carpeta que MouseLayout.kt y CursorLoader.kt:
//   ZalithLauncher/src/main/java/com/movtery/zalithlauncher/ui/control/mouse/

package com.movtery.zalithlauncher.ui.control.mouse

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.movtery.zalithlauncher.ui.components.rememberLocalImageModel
import java.io.File

/**
 * Carga (fuera del hilo principal) el cursor de [file] solo si es .ani, .cur o .ico.
 * Para cualquier otro formato (PNG, GIF, SVG...) devuelve null y se sigue usando LocalImage.
 */
@Composable
fun rememberCustomCursor(file: File?): CursorImage? {
    // Se lee el modelo de Zalith solo para enterarnos cuando el archivo cambia
    // (la pantalla de ajustes avisa con LocalFileRevisions al reemplazar el puntero).
    val revision = rememberLocalImageModel(file)
    val stamp = file?.lastModified() ?: 0L
    val state = produceState<CursorImage?>(initialValue = null, file, revision, stamp) {
        value = null
        value = withContext(Dispatchers.IO) { loadCustomCursor(file) }
    }
    return state.value
}

/** true si el archivo es un .ani, .cur o .ico (se mira el contenido, no la extension). */
fun File.isCustomCursorFile(): Boolean = try {
    if (!isFile) {
        false
    } else {
        val head = ByteArray(32)
        val n = inputStream().use { it.read(head) }
        n >= 12 && CursorLoader.needsCustomDecoder(head.copyOf(n))
    }
} catch (e: Exception) {
    false
}

private fun loadCustomCursor(file: File?): CursorImage? {
    if (file == null || !file.isFile) return null
    return try {
        val head = ByteArray(32)
        val n = file.inputStream().use { it.read(head) }
        if (n < 12 || !CursorLoader.needsCustomDecoder(head.copyOf(n))) {
            null
        } else {
            file.inputStream().use { CursorLoader.load(it) }
        }
    } catch (e: Exception) {
        null
    }
}

/** Dibuja un [CursorImage], animandolo si trae varios pasos (.ani). */
@Composable
fun CustomCursorImage(
    cursor: CursorImage,
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.TopStart,
    contentScale: ContentScale = ContentScale.Fit,
) {
    val bitmaps = remember(cursor) { cursor.frames.map { it.asImageBitmap() } }
    var step by remember(cursor) { mutableIntStateOf(0) }

    if (cursor.isAnimated) {
        LaunchedEffect(cursor) {
            var i = 0
            while (true) {
                step = i
                delay(cursor.stepDurationsMs[i])
                i = (i + 1) % cursor.steps.size
            }
        }
    }

    Image(
        bitmap = bitmaps[cursor.steps[step.coerceIn(0, cursor.steps.size - 1)]],
        contentDescription = null,
        modifier = modifier,
        alignment = alignment,
        contentScale = contentScale,
    )
}
