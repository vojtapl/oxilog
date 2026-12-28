package cz.oxilog.app

import android.app.Activity
import android.app.AlertDialog
import android.widget.Toast
import java.io.File

/** Asks, then deletes a recording folder. A recording that is still running cannot be deleted. */
fun Activity.confirmDelete(dir: File, onDeleted: () -> Unit) {
    val active = RecordingService.sessionDir?.absolutePath ?: RecordingService.activeDir(this)
    if (dir.absolutePath == active) {
        Toast.makeText(this, "This recording is still running. Stop it first.", Toast.LENGTH_LONG).show()
        return
    }
    val size = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
        .setTitle("Delete this recording?")
        .setMessage("${niceName(dir.name)}   ·   %.1f MB\n\nAll its files are removed from the phone. This cannot be undone.".format(size / 1048576.0))
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Delete") { _, _ ->
            val ok = dir.deleteRecursively()
            Toast.makeText(this, if (ok) "Recording deleted" else "Could not delete everything in ${dir.name}", Toast.LENGTH_SHORT).show()
            onDeleted()
        }
        .show()
        .apply {
            window?.setBackgroundDrawable(android.graphics.drawable.InsetDrawable(rounded(Ui.CARD_HI, dp(24)), dpi(20)))
            getButton(AlertDialog.BUTTON_POSITIVE).apply { setTextColor(Ui.BAD); typeface = Ui.medium }
            getButton(AlertDialog.BUTTON_NEGATIVE).apply { setTextColor(Ui.TEXT2); typeface = Ui.medium }
        }
}

/** "Mon 28 Dec · 17:53" from a session folder name (yyyyMMdd_HHmmss). */
fun niceName(name: String): String = try {
    java.time.LocalDateTime.parse(name, java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        .format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM  ·  H:mm", java.util.Locale.getDefault()))
} catch (_: Exception) { name }
