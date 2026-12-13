package app.pagedrop.data

import app.pagedrop.data.SendFormatSetting.KEEP_ORIGINAL
import app.pagedrop.data.SendFormatSetting.CONVERT
import app.pagedrop.data.SendPlan.ConvertOnPhoneMobi
import app.pagedrop.data.SendPlan.KeepOriginal
import app.pagedrop.ui.book.AddPlan
import app.pagedrop.ui.book.addPlanFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

class SendFormatTest {
    private fun decide(
        format: String,
        setting: SendFormatSetting = CONVERT,
        keep: Boolean? = null,
        server: String? = null,
        convertOnly: Boolean = false,
    ) = SendFormatDecision.decide(format, setting, keep, server, convertOnly)

    // ── EPUB ──

    @Test fun epubFollowsTheSettingWhenThereIsNoOverride() {
        assertEquals(ConvertOnPhoneMobi, decide("EPUB", CONVERT))
        assertEquals(KeepOriginal, decide("EPUB", KEEP_ORIGINAL))
    }

    @Test fun epubOverrideBeatsTheSetting() {
        assertEquals(KeepOriginal, decide("EPUB", CONVERT, keep = true))
        assertEquals(ConvertOnPhoneMobi, decide("EPUB", KEEP_ORIGINAL, keep = false))
    }

    @Test fun epubConvertGoesToTheServerWhenItIsOn() {
        assertEquals(SendPlan.Server("azw3"), decide("EPUB", CONVERT, server = "AZW3"))
        assertEquals(SendPlan.Server("mobi"), decide("epub", KEEP_ORIGINAL, keep = false, server = "MOBI"))
    }

    @Test fun epubKeepNeverUsesTheServerEvenWhenItIsOn() {
        assertEquals(KeepOriginal, decide("EPUB", KEEP_ORIGINAL, server = "MOBI"))
        assertEquals(KeepOriginal, decide("EPUB", CONVERT, keep = true, server = "MOBI"))
    }

    @Test fun convertOnlyAlwaysConvertsEvenWithKeepEpub() {
        assertEquals(ConvertOnPhoneMobi, decide("EPUB", KEEP_ORIGINAL, keep = true, convertOnly = true))
        assertEquals(SendPlan.Server("mobi"), decide("EPUB", KEEP_ORIGINAL, server = "mobi", convertOnly = true))
    }

    // ── Other formats are unchanged ──

    @Test fun pdfFollowsTheSettingLikeEveryOtherFormat() {
        assertEquals(ConvertOnPhoneMobi, decide("PDF", CONVERT))
        assertEquals(KeepOriginal, decide("PDF", KEEP_ORIGINAL))
        assertEquals(KeepOriginal, decide("PDF", CONVERT, keep = true))
        assertEquals(ConvertOnPhoneMobi, decide("PDF", KEEP_ORIGINAL, keep = false))
        assertEquals(SendPlan.Server("mobi"), decide("PDF", CONVERT, keep = false, server = "MOBI"))
    }

    @Test fun kindleReadyFormatsAreAlwaysAsIs() {
        listOf("MOBI", "AZW3", "AZW", "PRC", "mobi").forEach { f ->
            assertEquals(f, KeepOriginal, decide(f, CONVERT, keep = false, server = "MOBI"))
            assertEquals(f, KeepOriginal, decide(f, KEEP_ORIGINAL))
        }
    }

    @Test fun txtFollowsTheSettingAndOverride() {
        assertEquals(ConvertOnPhoneMobi, decide("TXT", CONVERT))
        assertEquals(KeepOriginal, decide("TXT", KEEP_ORIGINAL))
        assertEquals(KeepOriginal, decide("TXT", CONVERT, keep = true))
        assertEquals(ConvertOnPhoneMobi, decide("TXT", KEEP_ORIGINAL, keep = false))
        assertEquals(SendPlan.Server("mobi"), decide("TXT", CONVERT, server = "mobi"))
        assertEquals(KeepOriginal, decide("TXT", KEEP_ORIGINAL, server = "mobi"))
    }

    @Test fun unknownFormatsAreSentAsIs() {
        assertEquals(KeepOriginal, decide("CBZ", CONVERT))
        assertEquals(KeepOriginal, decide("DJVU", CONVERT))
    }

    @Test fun serverOffMeansOnPhoneMobi() {
        assertEquals(ConvertOnPhoneMobi, decide("EPUB", CONVERT, server = null))
        assertEquals(ConvertOnPhoneMobi, decide("EPUB", CONVERT, server = " "))
    }

    @Test fun onlyConvertibleFormatsOfferAChoice() {
        assertTrue(SendFormatDecision.hasChoice("EPUB"))
        assertTrue(SendFormatDecision.hasChoice("pdf"))
        assertTrue(SendFormatDecision.hasChoice("TXT"))
        assertFalse(SendFormatDecision.hasChoice("MOBI"))
        assertFalse(SendFormatDecision.hasChoice("EPUB", convertOnly = true))
    }

    @Test fun everyConvertibleFormatOffersAChoiceAndTheDefaultFollowsTheSetting() {
        listOf("epub", "PDF", "TXT").forEach { assertEquals(it, AddPlan.Choice, addPlanFor(it)) }
        assertFalse(SendFormatDecision.keepByDefault(CONVERT))
        assertTrue(SendFormatDecision.keepByDefault(KEEP_ORIGINAL))
    }

    @Test fun serverOnMakesAnyNonKindleFormatConvertibleAndKeepStillSkipsIt() {
        assertEquals(AddPlan.Other, addPlanFor("CBZ"))
        assertEquals(AddPlan.Choice, addPlanFor("CBZ", serverAvailable = true))
        assertEquals(AddPlan.KindleReady, addPlanFor("MOBI", serverAvailable = true))
        assertEquals(SendPlan.Server("mobi"), decide("DOCX", CONVERT, server = "MOBI"))
        assertEquals(KeepOriginal, decide("DOCX", KEEP_ORIGINAL, server = "MOBI"))
        assertEquals(KeepOriginal, decide("DOCX", CONVERT, keep = true, server = "MOBI"))
        assertEquals(KeepOriginal, decide("DOCX", CONVERT))
    }

    @Test fun everyFormatBySettingByOverrideKeepMeansNoConversionAndNoServer() {
        listOf("EPUB", "PDF", "TXT", "DOCX", "CBZ", "MOBI", "AZW3").forEach { f ->
            listOf(CONVERT, KEEP_ORIGINAL).forEach { s ->
                listOf(true, false).forEach { serverOn ->
                    val plan = decide(f, s, keep = true, server = if (serverOn) "MOBI" else null)
                    assertEquals("$f $s $serverOn", KeepOriginal, plan)
                }
            }
        }
    }

    @Test fun addSheetPlanForKindleReadyAndOthersIsUnchanged() {
        assertEquals(AddPlan.KindleReady, addPlanFor("AZW3"))
        assertEquals(AddPlan.Other, addPlanFor("CBZ"))
    }

    // ── Setting persistence ──

    @Test fun newInstallDefaultsToKoreaderAndAsksWhereYouRead() {
        val settings = SendFormatSettings(NullSharedPreferences())
        assertEquals(KEEP_ORIGINAL, settings.format.value)
        assertEquals(true, settings.askWhereYouRead.value)
    }

    /** What PageDrop does at app start, off the main thread. */
    private fun started(prefs: NullSharedPreferences, updated: Boolean, existing: Boolean = false) =
        SendFormatSettings(prefs, isUpdatedInstall = { updated }).also { runBlocking { it.decideDefault { existing } } }

    @Test fun updatedInstallThatNeverChoseKeepsConvertingUntilItAnswers() {
        val prefs = NullSharedPreferences()
        val settings = started(prefs, updated = true)
        assertEquals(CONVERT, settings.format.value)
        assertEquals(true, settings.askWhereYouRead.value)
        // Still the old default on the next start, until the question is answered.
        assertEquals(CONVERT, SendFormatSettings(prefs).format.value)

        settings.answerWhereYouRead(inKoreader = true)
        assertEquals(KEEP_ORIGINAL, started(prefs, updated = true).format.value)
    }

    @Test fun freshInstallDefaultsToKeepAndALaterUpdateDoesNotChangeIt() {
        val prefs = NullSharedPreferences()
        assertEquals(KEEP_ORIGINAL, started(prefs, updated = false).format.value)
        // The default was decided on the first start; updating the app later doesn't flip it to Convert.
        assertEquals(KEEP_ORIGINAL, started(prefs, updated = true, existing = true).format.value)
    }

    @Test fun restoredFromBackupWithBooksOrAKindleCountsAsAnExistingUser() {
        // A restore looks like a fresh install to the package manager.
        assertEquals(CONVERT, started(NullSharedPreferences(), updated = false, existing = true).format.value)
    }

    @Test fun updatedInstallSkippingTheQuestionSavesConvert() {
        val prefs = NullSharedPreferences()
        started(prefs, updated = true).skipWhereYouRead()
        val again = started(prefs, updated = false)
        assertEquals(CONVERT, again.format.value)
        assertEquals(false, again.askWhereYouRead.value)
    }

    @Test fun answeringWhereYouReadSetsTheDefaultOnce() {
        val prefs = NullSharedPreferences()
        val koreader = SendFormatSettings(prefs)
        koreader.answerWhereYouRead(inKoreader = true)
        assertEquals(KEEP_ORIGINAL, koreader.format.value)
        assertEquals(false, koreader.askWhereYouRead.value)

        val homeScreen = SendFormatSettings(NullSharedPreferences())
        homeScreen.answerWhereYouRead(inKoreader = false)
        assertEquals(CONVERT, homeScreen.format.value)

        // Asked once: the next start remembers the answer.
        assertEquals(false, SendFormatSettings(prefs).askWhereYouRead.value)
    }

    @Test fun existingSavedFormatIsKeptAndNotAsked() {
        val prefs = NullSharedPreferences()
        prefs.edit().putString("send_format", "CONVERT").apply()
        val settings = SendFormatSettings(prefs)
        assertEquals(CONVERT, settings.format.value)
        assertEquals(false, settings.askWhereYouRead.value)
        settings.skipWhereYouRead() // nothing to skip
        assertEquals(CONVERT, settings.format.value)
    }

    @Test fun skippingTheQuestionSavesTheKoreaderDefault() {
        val prefs = NullSharedPreferences()
        SendFormatSettings(prefs).skipWhereYouRead()
        val again = SendFormatSettings(prefs)
        assertEquals(KEEP_ORIGINAL, again.format.value)
        assertEquals(false, again.askWhereYouRead.value)
    }

    @Test fun choosingInSettingsAlsoAnswersTheQuestion() {
        val settings = SendFormatSettings(NullSharedPreferences())
        settings.set(CONVERT)
        assertEquals(false, settings.askWhereYouRead.value)
    }

    @Test fun settingPersists() {
        val prefs = NullSharedPreferences()
        val first = SendFormatSettings(prefs)
        first.set(KEEP_ORIGINAL)
        assertEquals(KEEP_ORIGINAL, first.format.value)
        assertEquals(KEEP_ORIGINAL, SendFormatSettings(prefs).format.value)
        first.set(CONVERT)
        assertEquals(CONVERT, SendFormatSettings(prefs).format.value)
    }
}
