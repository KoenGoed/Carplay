package nl.koen.autoscherm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** De eerste reeks komt letterlijk uit het testlogboek van 29 december. */
class UnderstandTest {
    private val u = Understand("Werk")

    private fun sure(expected: Command, heard: String) {
        val r = u.parse(heard.split(" | "))
        assertEquals(heard, expected, r?.command)
        assertTrue("$heard: score ${r?.score}", r!!.score >= Understand.SURE)
    }

    private fun maybe(expected: Command, heard: String) {
        val r = u.parse(heard.split(" | "))
        assertEquals(heard, expected, r?.command)
        assertTrue("$heard: score ${r?.score}", r!!.score < Understand.SURE)
    }

    @Test fun logboek() {
        sure(Command.FastestHome, "asterit naar huis | rit naar huis | de rit naar huis | asterrit naar huis | Astrid naar huis")
        sure(Command.FastestHome, "elste rit naar huis | snelste rit naar huis | elgste rit naar huis | rit naar huis | g****** rit naar huis")
        sure(Command.FastestHome, "snelste rit naar huis")
        sure(Command.Next, "volgende nummer")
        sure(Command.Next, "nummer hierna | nummer Juna | nummer Jenna | nummer jina")
        sure(Command.Repeat(true), "nummer op Repeat")
        sure(Command.Previous, "terug")
        sure(Command.Traffic("A15", null), "files op de A15")
        sure(Command.Traffic(null, "oostvoorne"), "files in Oostvoorne | in Oostvoorne | plus in Oostvoorne | les in Oostvoorne | is in Oostvoorne")
        sure(Command.FastestHome, "de route naar huis | route naar huis | te route naar huis")
        sure(Command.FastestHome, "de route naar huis | route naar huis | beste route naar huis")
        sure(Command.FastestHome, "snelste route naar huis | als de route naar huis | route naar huis | veelste route naar huis")
        sure(Command.Distance("brielle"), "er is Brielle | is Brielle | Where is Brielle | ver is Brielle | Waar is Brielle")
        sure(Command.Distance("brielle"), "ver is Brielle | ver is briele")
        sure(Command.Distance("brielle"), "Hoe ver is Brielle")
        assertNull(u.parse(listOf("is in Oostvoorne", "in Oostvoorne", "dus in Oostvoorne")))
    }

    @Test fun logboekRitten() {
        sure(Command.Louder, "Zet muziek harder")
        sure(Command.Louder, "Zet muziek beetje harder")
        sure(Command.Softer, "Zet muziek zachter")
        sure(Command.Call("marit", emptyList()), "Bel Marit")
        sure(Command.Traffic("A1", null), "files op de A1 | op de A1 | is op de A1 | dus op de A1")
        sure(Command.Traffic(null, null), "files | en files")
        sure(Command.Roadworks(null, null), "Waar zijn wegwerkzaamheden | maar zijn wegwerkzaamheden")
        sure(Command.Roadworks("A15", null), "werkzaamheden op de A15")
        sure(Command.GoTo("albert heijn"), "route naar Albert Heijn | groeten naar Albert Heijn | route naar albertink")
        assertTrue(Understand.isNever("nee laat maar"))
        assertTrue(!Understand.isNever("nee zet de muziek uit"))
    }

    @Test fun gewoneZinnen() {
        sure(Command.Call("mama"), "kun je mama even bellen")
        sure(Command.Call("mama"), "bel mama")
        sure(Command.Call("tom jansen"), "wil je Tom Jansen opbellen alsjeblieft")
        sure(Command.GoHome, "rij naar huis")
        sure(Command.GoHome, "naar huis")
        sure(Command.GoWork, "breng me naar mijn werk")
        sure(Command.GoTo("albert heijn lelystad"), "ik wil naar de Albert Heijn Lelystad")
        sure(Command.GoTo("rotterdam"), "navigeer naar Rotterdam")
        sure(Command.StopNavigation, "zet de navigatie uit")
        sure(Command.StopNavigation, "stop de route maar")
        sure(Command.Pause, "kun je de muziek stoppen")
        sure(Command.Pause, "zet Spotify uit")
        sure(Command.Play, "zet de muziek weer aan")
        sure(Command.Louder, "kan de muziek wat harder")
        sure(Command.Softer, "iets zachter graag")
        sure(Command.OpenApp("Flitsmeister"), "zet Flitsmeister aan")
        sure(Command.OpenApp("WhatsApp"), "open WhatsApp")
        sure(Command.PlaySearch("racoon"), "speel iets van Racoon")
        sure(Command.FindCar, "waar staat mijn auto")
        sure(Command.Night("off"), "nachtstand uit")
        sure(Command.Distance("den haag"), "hoe lang is het rijden naar Den Haag")
        sure(Command.FastestHome, "hoe lang is het nog naar huis")
        sure(Command.Traffic("N57", null), "is het druk op de N57")
        sure(Command.Traffic(null, null), "zijn er files")
        sure(Command.Repeat(false), "stop met herhalen")
    }

    @Test fun bijTwijfelVragen() {
        maybe(Command.FastestHome, "asterit naar huis")
        assertNull(u.parse(listOf("het regent vandaag")))
        assertTrue(Understand.isYes("ja doe maar"))
        assertTrue(Understand.isNo("nee dat bedoel ik niet"))
        assertTrue(!Understand.isYes("nee"))
    }
}
