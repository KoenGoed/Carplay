package nl.koen.autoscherm

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp

/**
 * Laat het muziekvolume van de telefoon meegaan met de snelheid, zolang de carkit verbonden is.
 * De radio blijft op een vaste stand staan. Zet je zelf harder of zachter, dan onthoudt Golf dat.
 */
object SpeedVolume {

    enum class Result { OK, AT_MAX, BLOCKED }

    /** Aan tijdens praten en luisteren: dan regelt de spraak het volume. */
    @Volatile
    var busy = false

    private var smooth: Float? = null
    private var smoothAt = 0L
    private var lastSet: Int? = null
    private var steppedAt = 0L
    private var loggedAt = 0L
    private var blockedLogged = false

    private fun prefs(c: Context) = c.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
    fun enabled(c: Context) = prefs(c).getBoolean("speed_volume", true)
    fun setEnabled(c: Context, on: Boolean) { prefs(c).edit().putBoolean("speed_volume", on).apply(); reset() }
    private fun offset(c: Context) = prefs(c).getFloat("speed_volume_offset", 0f)
    private fun setOffset(c: Context, v: Float) = prefs(c).edit().putFloat("speed_volume_offset", v.coerceIn(-0.6f, 0.4f)).apply()
    fun clearOffset(c: Context) = setOffset(c, 0f)

    /** Deel van het hoogste telefoonvolume: in de stad 75%, op de snelweg voluit. */
    fun level(kmh: Float): Float {
        val points = listOf(50f to 0.75f, 80f to 0.87f, 100f to 1f)
        if (kmh <= points.first().first) return points.first().second
        for ((a, b) in points.zipWithNext()) {
            if (kmh <= b.first) return a.second + (b.second - a.second) * (kmh - a.first) / (b.first - a.first)
        }
        return points.last().second
    }

    /** Nieuwe rit: begin opnieuw met meten. De eigen bijstelling blijft bewaard. */
    fun reset() {
        smooth = null
        lastSet = null
        blockedLogged = false
    }

    private fun carSound(audio: AudioManager) =
        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }

    fun onSpeed(c: Context, kmh: Float) {
        if (busy || !enabled(c) || !prefs(c).getBoolean("car_connected", false)) return
        val audio = c.getSystemService(AudioManager::class.java)
        if (!carSound(audio)) return
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)

        // Zelf aan de volumeknop gezeten? Dan is dat de nieuwe voorkeur
        lastSet?.let { if (it != now) setOffset(c, offset(c) + (now - it).toFloat() / max) }
        lastSet = now

        // Gemiddelde over ongeveer 8 seconden, zodat het niet bij elk stoplicht verandert
        val t = SystemClock.elapsedRealtime()
        val old = smooth
        val s = if (old == null) kmh else old + (kmh - old) * (1 - exp(-(t - smoothAt) / 8000f))
        smooth = s
        smoothAt = t

        val wanted = (level(s) + offset(c)).coerceIn(0.1f, 1f) * max
        if (abs(wanted - now) <= 0.6f || t - steppedAt < 1400) return
        steppedAt = t
        val next = if (wanted > now) now + 1 else now - 1
        val got = set(audio, next)
        lastSet = got
        if (got < next && !blockedLogged) {
            blockedLogged = true
            TestLog.add(c, "VOLUME wordt tegengehouden op $got van $max")
        } else if (t - loggedAt > 20_000) {
            loggedAt = t
            TestLog.add(c, "VOLUME $got van $max bij ${s.toInt()} km/u (eigen bijstelling ${Math.round(offset(c) * 100)}%)")
        }
    }

    /** "Harder" of "zachter": een duidelijke stap, en controleren of de telefoon het echt doet. */
    fun nudge(c: Context, up: Boolean): Result {
        val audio = c.getSystemService(AudioManager::class.java)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val before = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val step = ceil(max * 0.2).toInt()
        val target = (if (up) before + step else before - step).coerceIn(1, max)
        setOffset(c, offset(c) + if (up) 0.2f else -0.2f)
        val got = set(audio, target, AudioManager.FLAG_SHOW_UI)
        lastSet = got
        val result = when {
            up && before >= max -> Result.AT_MAX
            up && got < target -> Result.BLOCKED
            else -> Result.OK
        }
        TestLog.add(c, "VOLUME van $before naar $got van $max${if (result == Result.OK) "" else " ($result)"}")
        return result
    }

    private fun set(audio: AudioManager, index: Int, flags: Int = 0): Int {
        try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, index, flags) } catch (ignored: Exception) { }
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC)
    }
}
