package nl.koen.autoscherm

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Logboek dat alleen op de telefoon staat: wat Flitsmeister meldt en wat de spraak hoorde. */
object TestLog {
    private const val MAX_LINES = 500
    private fun file(c: Context) = File(c.filesDir, "testlogboek.txt")

    @Synchronized
    fun add(c: Context, line: String) {
        try {
            val stamp = SimpleDateFormat("d MMM HH:mm:ss", Locale("nl", "NL")).format(Date())
            val f = file(c)
            f.appendText("$stamp  ${line.replace('\n', ' ')}\n")
            if (f.length() > 90_000) {
                val keep = f.readLines().takeLast(MAX_LINES)
                f.writeText(keep.joinToString("\n") + "\n")
            }
        } catch (ignored: Exception) { }
    }

    @Synchronized
    fun read(c: Context): String = try { file(c).readText() } catch (e: Exception) { "" }

    @Synchronized
    fun clear(c: Context) { file(c).delete() }
}
