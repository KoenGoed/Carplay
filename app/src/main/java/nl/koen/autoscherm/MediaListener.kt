package nl.koen.autoscherm

import android.app.Notification
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView

/** Wat er nu in de melding van Flitsmeister staat. */
data class FlitsAlert(val lines: List<String>, val ongoing: Boolean, val at: Long) {

    /** Afstand als die in de tekst staat, bijv. "600 m" (maar niet "80 km/u"). */
    val distance: String? = lines.firstNotNullOfOrNull { DISTANCE.find(it)?.value }

    /** Flitsmeister vraagt dit pas als je er al voorbij bent, dus dat is geen waarschuwing. */
    val question: Boolean = lines.any { QUESTION.containsMatchIn(it) }
    val justPassed: Boolean get() = question && SystemClock.elapsedRealtime() - at < 60_000

    /** Echte waarschuwing, of alleen de vaste melding dat Flitsmeister aan staat? */
    val isWarning: Boolean
        get() = !question && SystemClock.elapsedRealtime() - at < 60_000 &&
                (distance != null || (!ongoing && lines.any { KEYWORDS.containsMatchIn(it) }))

    companion object {
        private val DISTANCE = Regex("\\b\\d+(?:[.,]\\d+)?\\s?(?:km|meter|m)\\b(?!\\s?/)", RegexOption.IGNORE_CASE)
        private val QUESTION = Regex("staat ie er nog|staat die er nog|klopt dit", RegexOption.IGNORE_CASE)
        private val KEYWORDS = Regex("flitser|controle|file|ongeval|ongeluk|incident|pech|object|traject|hulpdienst|spookrijder", RegexOption.IGNORE_CASE)
    }
}

/**
 * Geeft de app toegang tot de muziekbediening van Spotify en leest de melding van Flitsmeister.
 * Kan ook de navigatie stoppen via de knop "Afsluiten" in de melding van Google Maps of Waze.
 */
class MediaListener : NotificationListenerService() {

    companion object {
        @Volatile
        private var instance: MediaListener? = null

        private const val FLITS = "flitsmeister"
        private val NAV_APPS = setOf("com.google.android.apps.maps", "com.waze")
        private val EXIT_WORDS = Regex("afsluiten|sluiten|stop|beëindig|beeindig|exit|end|close|annuleren|cancel", RegexOption.IGNORE_CASE)

        private val flitsByKey = LinkedHashMap<String, FlitsAlert>()

        /** Het scherm zet hier zijn verversfunctie neer zolang het in beeld is. */
        var onFlitsChanged: (() -> Unit)? = null

        /** De belangrijkste melding: eerst een echte waarschuwing, anders de nieuwste. */
        fun flits(): FlitsAlert? =
            flitsByKey.values.filter { it.isWarning }.maxByOrNull { it.at }
                ?: flitsByKey.values.filter { it.justPassed }.maxByOrNull { it.at }
                ?: flitsByKey.values.maxByOrNull { it.at }

        /** Drukt op "Afsluiten" in de navigatiemelding. Geeft false als dat niet lukte. */
        fun stopNavigation(): Boolean {
            val listener = instance ?: return false
            val active = try { listener.activeNotifications } catch (e: Exception) { null } ?: return false
            for (sbn in active) {
                if (sbn.packageName !in NAV_APPS) continue
                val action = sbn.notification.actions?.firstOrNull { EXIT_WORDS.containsMatchIn(it.title?.toString().orEmpty()) }
                    ?: continue
                return try {
                    action.actionIntent.send()
                    true
                } catch (e: Exception) {
                    false
                }
            }
            return false
        }
    }

    private val lastLogged = HashMap<String, Pair<String, Long>>()

    override fun onListenerConnected() {
        instance = this
        flitsByKey.clear()
        try { activeNotifications?.forEach { readFlits(it) } } catch (ignored: Exception) { }
        onFlitsChanged?.invoke()
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        flitsByKey.clear()
        onFlitsChanged?.invoke()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null && readFlits(sbn)) onFlitsChanged?.invoke()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null && flitsByKey.remove(sbn.key) != null) onFlitsChanged?.invoke()
    }

    private fun readFlits(sbn: StatusBarNotification): Boolean {
        if (!sbn.packageName.contains(FLITS, ignoreCase = true)) return false
        val n = sbn.notification
        val lines = textsOf(n)
        flitsByKey[sbn.key] = FlitsAlert(lines, sbn.isOngoing, SystemClock.elapsedRealtime())
        log(sbn, lines)
        return true
    }

    /** Alle tekst uit de melding, ook als Flitsmeister een eigen vormgeving gebruikt. */
    @Suppress("DEPRECATION")
    private fun textsOf(n: Notification): List<String> {
        val out = LinkedHashSet<String>()
        val e = n.extras
        for (key in listOf(
            Notification.EXTRA_TITLE, Notification.EXTRA_TITLE_BIG, Notification.EXTRA_TEXT,
            Notification.EXTRA_BIG_TEXT, Notification.EXTRA_SUB_TEXT, Notification.EXTRA_INFO_TEXT,
        )) e.getCharSequence(key)?.toString()?.let { out += it }
        e.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { out += it.toString() }
        n.tickerText?.let { out += it.toString() }
        for (rv in listOfNotNull(n.contentView, n.bigContentView, n.headsUpContentView)) collect(rv, out)
        return out.map { it.replace("\u00AD", "").trim() }.filter { it.isNotEmpty() }
    }

    private fun collect(rv: RemoteViews, out: MutableSet<String>) {
        try {
            walk(rv.apply(this, FrameLayout(this)), out)
        } catch (ignored: Throwable) { }
    }

    private fun walk(v: View, out: MutableSet<String>) {
        if (v.visibility != View.VISIBLE) return
        if (v is TextView) out += v.text.toString()
        if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), out)
    }

    private var detailsLogged = false

    /** Hoe de melding zonder tekst is opgebouwd, om uit te zoeken of er toch iets uit te halen is. */
    @Suppress("DEPRECATION")
    private fun describe(n: Notification): String {
        val shapes = listOf("klein" to n.contentView, "groot" to n.bigContentView, "boven" to n.headsUpContentView).mapNotNull { (name, rv) ->
            rv ?: return@mapNotNull null
            try {
                val kinds = ArrayList<String>()
                fun look(v: View) {
                    kinds += v.javaClass.simpleName + (v.contentDescription?.let { "=$it" } ?: "") + ((v as? TextView)?.let { "'${it.text}'" } ?: "") + if (v.visibility == View.VISIBLE) "" else "(verborgen)"
                    if (v is ViewGroup) for (i in 0 until v.childCount) look(v.getChildAt(i))
                }
                look(rv.apply(this, FrameLayout(this)))
                "$name: ${kinds.take(25).joinToString(",")}"
            } catch (e: Throwable) {
                "$name: fout ${e.javaClass.simpleName} ${e.message?.take(80)}"
            }
        }
        return "kanaal ${n.channelId}; velden ${n.extras.keySet().filter { n.extras.get(it) != null }.joinToString(",") { it.removePrefix("android.") }}; $shapes"
    }

    /** Alleen loggen als de tekst echt anders is, of om de 10 seconden als alleen de afstand verandert. */
    private fun log(sbn: StatusBarNotification, lines: List<String>) {
        val text = lines.joinToString(" | ").ifEmpty { "(geen leesbare tekst)" }
        val shape = text.replace(Regex("\\d+"), "#")
        val now = SystemClock.elapsedRealtime()
        val last = lastLogged[sbn.key]
        if (last != null && last.first == shape && now - last.second < 10_000) return
        lastLogged[sbn.key] = shape to now
        if (lines.isEmpty() && !detailsLogged) {
            detailsLogged = true
            TestLog.add(this, "FLITSMEISTER kenmerken: " + describe(sbn.notification))
        }
        TestLog.add(this, "FLITSMEISTER [${if (sbn.isOngoing) "vast" else "los"}] $text")
    }
}
