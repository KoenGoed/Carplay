package nl.koen.autoscherm

import java.text.Normalizer
import java.util.Locale

/** Alles wat Golf met een spraakopdracht kan doen. [vraag] past in "Bedoel je ...?" */
sealed class Command(val vraag: String) {
    object StopNavigation : Command("de navigatie stoppen")
    object Pause : Command("de muziek pauzeren")
    object Play : Command("de muziek aanzetten")
    object Next : Command("het volgende nummer")
    object Previous : Command("het vorige nummer")
    data class Repeat(val on: Boolean) : Command(if (on) "dit nummer herhalen" else "stoppen met herhalen")
    object Louder : Command("het geluid harder")
    object Softer : Command("het geluid zachter")
    data class Night(val mode: String) : Command("de nachtstand " + when (mode) { "on" -> "aan"; "off" -> "uit"; else -> "automatisch" })
    object FindCar : Command("de weg naar je auto")
    data class Call(val name: String, val others: List<String> = emptyList()) : Command("$name bellen")
    object FastestHome : Command("de snelste route naar huis")
    object GoHome : Command("Maps aanzetten naar huis")
    object GoWork : Command("Maps aanzetten naar je werk")
    data class GoTo(val place: String) : Command("Maps aanzetten naar $place")
    /** [road] zoals "A15", of [place], of allebei leeg voor de buurt waar je rijdt. */
    data class Traffic(val road: String?, val place: String?) : Command("de files " + (road?.let { "op de $it" } ?: place?.let { "bij $it" } ?: "in de buurt"))
    data class Roadworks(val road: String?, val place: String?) : Command("de wegwerkzaamheden " + (road?.let { "op de $it" } ?: place?.let { "bij $it" } ?: "in de buurt"))
    data class Distance(val place: String) : Command("hoe ver $place is")
    data class OpenApp(val label: String) : Command("$label openen")
    data class PlaySearch(val query: String) : Command("$query afspelen")
}

data class Understood(val command: Command, val score: Double, val heard: String)

/**
 * Zoekt de bedoeling in een gewone zin. Kijkt naar alle varianten die de spraakherkenning hoorde,
 * en kan tegen een weggevallen begin ("elste" = "snelste") en tegen kleine verhaspelingen.
 */
class Understand(private val workName: String = "Werk") {

    companion object {
        /** Vanaf hier voert Golf het meteen uit. */
        const val SURE = 0.78
        /** Vanaf hier vraagt Golf "Bedoel je ...?" */
        const val MAYBE = 0.55

        private val FILLER = Regex(
            "\\b(hey|hee|he|hoi|golf|kun|kan|kunt|wil|zou|zal|mag|je|jij|ik|we|mij|me|eens|even|eventjes|alsjeblieft|alstublieft|graag|nou|maar|dan|voor|willen|kunnen|please|oke|ok)\\b"
        )

        fun clean(raw: String): String = Normalizer.normalize(raw.lowercase(Locale("nl", "NL")), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace(Regex("[^a-z0-9* ]"), " ")
            .replace(Regex("\\s+"), " ").trim()

        fun isYes(raw: String) = Regex("\\b(ja|jawel|jazeker|klopt|precies|goed|inderdaad|doe|yes|jep|oke|graag)\\b").containsMatchIn(clean(raw)) && !isNo(raw)
        fun isNo(raw: String) = Regex("\\b(nee|neen|niet|no|fout|verkeerd|stop|laat|annuleer)\\b").containsMatchIn(clean(raw))

        fun isNever(raw: String) = Regex("^(nee|nee laat maar|laat maar|niks|nee niks|annuleer|annuleren|nee stop|laat maar zitten)$").matches(clean(raw))

        private fun similarity(a: String, b: String): Double {
            var prev = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val cur = IntArray(b.length + 1)
                cur[0] = i
                for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = cur
            }
            return 1.0 - prev[b.length].toDouble() / maxOf(a.length, b.length)
        }

        /** Hoe goed lijkt een gehoord woord op het bedoelde woord? */
        fun wordMatch(heard: String, wanted: String): Double = when {
            heard == wanted -> 1.0
            wanted.length >= 6 && heard.length >= 4 && heard.length * 10 >= wanted.length * 6 && wanted.endsWith(heard) -> 0.92
            wanted.length >= 6 && heard.length >= 5 && similarity(heard, wanted) >= 0.8 -> 0.9
            else -> 0.0
        }
    }

    fun parse(alternatives: List<String>): Understood? =
        alternatives.mapIndexedNotNull { i, raw ->
            one(raw, alternatives)?.let { Understood(it.first, it.second - i * 0.02, raw) }
        }.maxByOrNull { it.score }?.takeIf { it.score >= MAYBE }

    private fun one(raw: String, all: List<String>): Pair<Command, Double>? {
        val full = clean(raw)
        val t = full.replace(FILLER, " ").replace(Regex("\\s+"), " ").trim()
        if (t.isEmpty()) return null
        val words = t.split(" ")

        fun has(vararg wanted: String): Double = wanted.maxOf { w -> words.maxOf { wordMatch(it, w) } }
        fun any(vararg wanted: String) = has(*wanted) > 0
        fun after(regex: String): String? = Regex(regex).find(t)?.groupValues?.last()?.trim()?.takeIf { it.isNotEmpty() }

        val stop = any("stop", "stoppen", "uit", "uitzetten", "beeindig", "afsluiten", "sluit", "sluiten", "annuleer", "annuleren")
        val on = any("aan", "aanzetten", "start", "starten", "open", "openen")
        val music = any("muziek", "spotify", "liedje", "nummer", "nummers", "lied")
        val toward = after("\\bnaar (?:de |het |een )?(.+)$")

        // --- Parkeerplek
        if (Regex("\\bauto\\b").containsMatchIn(t) && any("waar", "staat", "geparkeerd", "vind", "zoek", "mijn")) return Command.FindCar to 1.0
        if (any("geparkeerd", "parkeerplek", "parkeerplaats")) return Command.FindCar to 0.95

        // --- Nachtstand
        if (any("nachtstand", "nachtmodus")) return Command.Night(if (stop) "off" else if (on) "on" else "auto") to 1.0

        // --- Bellen
        val callWord = Regex("\\b(bel|bellen|belt|opbellen|telefoneer|telefoneren)\\b")
        if (callWord.containsMatchIn(t)) {
            fun nameIn(s: String): String? {
                val c = clean(s).replace(FILLER, " ")
                if (!callWord.containsMatchIn(c)) return null
                return c.replace(callWord, " ").replace(Regex("\\b(naar|op|met|de|het|telefoon)\\b"), " ").replace(Regex("\\s+"), " ").trim().ifEmpty { null }
            }
            nameIn(raw)?.let { name -> return Command.Call(name, all.mapNotNull { nameIn(it) }.distinct() - name) to 0.97 }
        }

        // --- Navigatie stoppen
        if (stop && toward == null && any("navigatie", "navigeren", "route", "maps")) return Command.StopNavigation to 0.97

        // --- Files
        val traffic = has("files", "file", "vertraging", "verkeer", "druk", "filemelding", "opstopping", "ongeluk")
        val works = has("wegwerkzaamheden", "werkzaamheden", "wegwerk", "wegopbreking")
        if ((traffic > 0 || works > 0) && toward == null) {
            val road = Regex("\\b([an]) ?(\\d{1,3})\\b").find(t)?.let { it.groupValues[1].uppercase() + it.groupValues[2] }
            val place = if (road != null) null else after("\\b(?:in|bij|rond|rondom|op) (?:de |het )?(.+)$")?.takeIf { !it.startsWith("buurt") && !it.startsWith("weg") }
            val score = if (road != null || place != null) 0.96 else if (words.size <= 5) 0.88 else 0.65
            return if (works > 0) Command.Roadworks(road, place) to score * works else Command.Traffic(road, place) to score * traffic
        }

        // --- Hoe ver, hoe lang rijden, waar ligt
        after("\\b(?:hoe )?(?:ver|lang) (?:is |rijden |rij |duurt |nog |het |is het |rijden is het )*(?:naar |tot )?(?:de |het )?(.+)$")?.let { p ->
            if (p !in listOf("huis", "thuis") && !p.startsWith("speel")) return Command.Distance(p) to if (full.startsWith("hoe")) 0.97 else 0.86
        }
        after("\\bwaar (?:is|ligt) (?:de |het )?(.+)$")?.let { return Command.Distance(it) to 0.9 }

        // --- Naar huis. "Rij naar huis" = Maps aan. "Route/rit naar huis" = zeggen wat het snelst is.
        val home = Regex("\\b(huis|thuis)\\b").containsMatchIn(t)
        if (home) {
            val fast = has("snelste", "snelst", "beste", "vlugste", "kortste")
            if (fast > 0) return Command.FastestHome to fast
            if (any("lang", "laat", "files", "file", "welke")) return Command.FastestHome to 0.92
            if (any("navigeer", "navigatie", "maps", "breng", "start") || Regex("\\b(rij|rijd|rijden|ga)\\b").containsMatchIn(t)) return Command.GoHome to 0.96
            if (any("route", "rit", "weg")) return Command.FastestHome to 0.9
            return if (words.size <= 2) Command.GoHome to 0.85 else Command.FastestHome to 0.66
        }

        // --- Naar een plek
        if (toward != null) {
            val verb = any("navigeer", "navigatie", "maps", "route", "breng") || Regex("\\b(rij|rijd|rijden|ga|gaan|rit|moet)\\b").containsMatchIn(t)
            val work = toward == clean(workName) || toward in listOf("werk", "school", "mijn werk", "kantoor")
            val command = if (work) Command.GoWork else Command.GoTo(toward)
            return command to if (verb) 0.93 else if (t.startsWith("naar ")) 0.82 else 0.6
        }

        // --- Volume
        if (any("harder", "luider") || (any("volume", "geluid") && any("omhoog", "hoger", "meer"))) return Command.Louder to 0.95
        if (any("zachter", "stiller") || (any("volume", "geluid") && any("omlaag", "lager", "minder"))) return Command.Softer to 0.95

        // --- Muziek
        if (any("repeat", "herhaal", "herhalen", "herhaling")) return Command.Repeat(!stop) to 0.95
        val app = Regex("\\b(flitsmeister|flits meister|flitser|whatsapp|whats app|wats app|watsapp|maps|kaart|navigatie|spotify)\\b").find(t)?.value
        if (any("volgende", "volgend", "hierna", "skip", "overslaan") || t == "ander nummer") return Command.Next to 0.95
        if (any("vorige", "vorig", "hiervoor") || t == "terug" || (music && any("terug"))) return Command.Previous to 0.95
        if (any("pauze", "pauzeer", "pauzeren") || t == "stop" || t == "stoppen" || (stop && music)) return Command.Pause to 0.95
        if (t in listOf("play", "afspelen", "speel", "speel af", "verder", "ga verder", "ga door", "hervat", "muziek") ||
            (any("muziek") && (on || any("speel")))
        ) return Command.Play to 0.93

        // --- App openen
        if (app != null) {
            val label = when {
                app.startsWith("flits") -> "Flitsmeister"
                app.startsWith("wh") || app.startsWith("wat") -> "WhatsApp"
                app == "spotify" -> "Spotify"
                else -> "Maps"
            }
            if (!t.startsWith("speel")) return Command.OpenApp(label) to if (on || any("zet")) 0.95 else if (words.size <= 2) 0.88 else 0.62
        }

        // --- Een artiest of nummer opzetten
        after("^(?:speel|draai) (?:een nummer van |iets van |muziek van |het nummer )?(.+?)(?: af| op spotify)?$")?.let { return Command.PlaySearch(it) to 0.9 }
        after("^zet (.+) op$")?.let { return Command.PlaySearch(it) to 0.85 }

        // --- Losse woorden die ergens op lijken
        return listOf(
            Command.Next to has("volgende"), Command.Pause to has("pauze"), Command.FastestHome to has("snelste"),
        ).filter { it.second > 0 }.maxByOrNull { it.second }?.let { it.first to it.second * 0.65 }
    }
}
