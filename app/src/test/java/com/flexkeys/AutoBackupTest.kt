package com.flexkeys

import com.flexkeys.settings.AutoBackup
import com.flexkeys.theme.Looks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoBackupTest {
    @Test fun keepsNewestFour() {
        val names = (1..6).map { "SakuriKey-auto-2026-01-0$it-0900.json" } + "notes.txt"
        assertEquals(listOf("SakuriKey-auto-2026-01-02-0900.json", "SakuriKey-auto-2026-01-01-0900.json"), AutoBackup.toDelete(names))
    }

    @Test fun nothingToDeleteWithFour() {
        assertTrue(AutoBackup.toDelete((1..4).map { "SakuriKey-auto-2026-01-0$it-0900.json" }).isEmpty())
    }

    @Test fun fileNamesSortByDate() {
        assertTrue(AutoBackup.fileName(1_700_000_000_000L) < AutoBackup.fileName(1_800_000_000_000L))
    }

    @Test fun sakuriLooksAreAdded() {
        val names = Looks.builtIn.map { it.name }
        listOf("Sakuri Night", "Midnight Ice", "Rose Noir", "Sakuri Frost").forEach { assertTrue(it in names) }
        assertEquals(names.size, names.toSet().size)
    }
}

class FillersTest {
    @Test fun removesFillers() {
        assertEquals("I think we should go.", com.flexkeys.voice.Fillers.clean("um, I think we should uh go."))
    }

    @Test fun keepsRealWords() {
        assertEquals("the umbrella is humming", com.flexkeys.voice.Fillers.clean("the umbrella is humming"))
    }

    @Test fun neverReturnsEmpty() {
        assertEquals("um", com.flexkeys.voice.Fillers.clean("um"))
    }
}

class AcronymCaseTest {
    @Test fun usStaysLowercase() {
        val d = com.flexkeys.suggest.WordDictionary.parse(sequenceOf("us\t1346903", "US\t10", "iPhone\t10", "NASA\t10", "UK\t10"))
        assertEquals("us", d.displayForm("us"))
        assertEquals("iPhone", d.displayForm("iphone"))
        assertEquals("NASA", d.displayForm("nasa"))
        assertEquals("UK", d.displayForm("uk")) // no lowercase entry
        val rare = com.flexkeys.suggest.WordDictionary.parse(sequenceOf("fbi\t25000", "FBI\t10", "la\t52000", "LA\t10"))
        assertEquals("FBI", rare.displayForm("fbi"))
        assertEquals("la", rare.displayForm("la"))
    }

    @Test fun firstEntryWinsWhenNeitherIsABrand() {
        val d = com.flexkeys.suggest.WordDictionary.parse(sequenceOf("US\t10", "us\t1000"))
        assertEquals("US", d.displayForm("us")) // first entry wins when neither is a brand
    }
}
