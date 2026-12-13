package app.pagedrop.data

import android.content.Context
import android.content.SharedPreferences
import app.pagedrop.converter.BookConverter
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** What PageDrop does by default with formats it can convert (EPUB, PDF, TXT). Kindle-ready formats are never touched. */
enum class SendFormatSetting {
    /** Convert to Kindle format (MOBI), so the Kindle's own reader can open it too. */
    CONVERT,

    /** Keep the original format: no conversion. Right for people who read in KOReader (EPUB stays EPUB). */
    KEEP_ORIGINAL,
}

/**
 * The persisted "Send format" choice.
 *
 * Nothing saved yet means the user never chose. A fresh install then defaults to [SendFormatSetting.KEEP_ORIGINAL],
 * because most people with a jailbroken Kindle read in KOReader. An install updated from an earlier version keeps
 * the old default, [SendFormatSetting.CONVERT], so books keep showing on the Kindle home screen. Either way
 * [askWhereYouRead] stays true until the user answers "Where do you read?" or picks a format in Settings. The
 * unanswered default is decided once, by [decideDefault] at the first start of this version (off the main thread),
 * and stored, so later updates don't change it. An install restored from a backup looks fresh to the package
 * manager, so a library that already has books or a Kindle that is already set up also counts as an existing user.
 */
@Singleton
class SendFormatSettings internal constructor(
    private val prefs: SharedPreferences,
    /** True when this install was updated from an earlier version rather than installed fresh. */
    private val isUpdatedInstall: () -> Boolean = { false },
) {
    @Inject
    constructor(@ApplicationContext context: Context) :
        this(context.getSharedPreferences("pagedrop_send_format", Context.MODE_PRIVATE), { isUpdatedInstall(context) })

    private val _format = MutableStateFlow(read())
    val format: StateFlow<SendFormatSetting> = _format.asStateFlow()

    private val _askWhereYouRead = MutableStateFlow(prefs.getString(KEY, null) == null)
    /** True until a Send format is saved: the first send asks "Where do you read?". */
    val askWhereYouRead: StateFlow<Boolean> = _askWhereYouRead.asStateFlow()

    fun set(value: SendFormatSetting) {
        prefs.edit().putString(KEY, value.name).apply()
        _format.value = value
        _askWhereYouRead.value = false
    }

    /** "In KOReader" keeps books as they are; "On the Kindle home screen" converts them to Kindle format. */
    fun answerWhereYouRead(inKoreader: Boolean) =
        set(if (inKoreader) SendFormatSetting.KEEP_ORIGINAL else SendFormatSetting.CONVERT)

    /** Sent without answering: the default in use is saved and the question isn't asked again. */
    fun skipWhereYouRead() {
        if (_askWhereYouRead.value) set(_format.value)
    }

    /** The saved choice, else the stored unanswered default, else the new-install default until [decideDefault] runs. */
    private fun read(): SendFormatSetting =
        saved(KEY) ?: saved(KEY_UNANSWERED_DEFAULT) ?: NEW_INSTALL_DEFAULT

    private fun saved(key: String): SendFormatSetting? =
        SendFormatSetting.entries.firstOrNull { it.name == prefs.getString(key, null) }

    /**
     * Decides, once, what an unanswered install uses: Convert for anyone who used PageDrop before this version
     * (an update, or [existingUser]: books in the library or a Kindle set up), Keep for a new user. Blocking
     * (package manager, database): call at app start off the main thread. Does nothing once decided or chosen.
     */
    suspend fun decideDefault(existingUser: suspend () -> Boolean) {
        if (saved(KEY) != null || saved(KEY_UNANSWERED_DEFAULT) != null) return
        val existing = runCatching(isUpdatedInstall).getOrDefault(false) || runCatching { existingUser() }.getOrDefault(false)
        val decided = if (existing) SendFormatSetting.CONVERT else NEW_INSTALL_DEFAULT
        prefs.edit().putString(KEY_UNANSWERED_DEFAULT, decided.name).apply()
        if (saved(KEY) == null) _format.value = decided
    }

    private companion object {
        const val KEY = "send_format"
        const val KEY_UNANSWERED_DEFAULT = "unanswered_default"
        val NEW_INSTALL_DEFAULT = SendFormatSetting.KEEP_ORIGINAL

        /** An update keeps firstInstallTime and moves lastUpdateTime; a fresh install has them equal. */
        @Suppress("DEPRECATION")
        fun isUpdatedInstall(context: Context): Boolean {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            return info.firstInstallTime != info.lastUpdateTime
        }
    }
}

/** What to do with a file on its way to the Kindle. */
sealed interface SendPlan {
    /** No conversion, no upload: the file is used as is. */
    data object KeepOriginal : SendPlan

    /** Convert to MOBI with PageDrop's on-phone converter. */
    data object ConvertOnPhoneMobi : SendPlan

    /** Convert on the PageDrop server to [format] (lower-case). */
    data class Server(val format: String) : SendPlan
}

object SendFormatDecision {
    private val KINDLE_READY = setOf("MOBI", "AZW3", "AZW", "PRC")

    /** Kindle-native formats: always sent as is, and PageDrop embeds metadata into them. */
    fun isKindleNative(format: String): Boolean = format.uppercase() in KINDLE_READY

    /** Whether PageDrop can convert [sourceFormat] at all: on this phone, or on the server when [serverAvailable]. */
    fun canConvert(sourceFormat: String, serverAvailable: Boolean = false): Boolean =
        sourceFormat.uppercase() !in KINDLE_READY && (BookConverter.canConvert(sourceFormat) || serverAvailable)

    /** Whether the user is offered a keep/convert choice for [sourceFormat]. */
    fun hasChoice(sourceFormat: String, convertOnly: Boolean = false, serverAvailable: Boolean = false): Boolean =
        !convertOnly && canConvert(sourceFormat, serverAvailable)

    /** The default for every format comes from the setting alone. */
    fun keepByDefault(setting: SendFormatSetting): Boolean = setting == SendFormatSetting.KEEP_ORIGINAL

    /**
     * @param keepOverride the user's per-book pick on the sheet (true = keep as is), or null for the [setting].
     * @param serverOutput the server output format when the conversion server is usable, else null.
     * @param convertOnly "Convert format" on a library book: always converts.
     */
    fun decide(
        sourceFormat: String,
        setting: SendFormatSetting,
        keepOverride: Boolean? = null,
        serverOutput: String? = null,
        convertOnly: Boolean = false,
    ): SendPlan {
        val keep = when {
            convertOnly -> false
            // Kindle-ready, or nothing to convert it with (no on-phone converter, server off): sent as is.
            !canConvert(sourceFormat, serverAvailable = !serverOutput.isNullOrBlank()) -> true
            else -> keepOverride ?: keepByDefault(setting)
        }
        if (keep) return SendPlan.KeepOriginal
        return serverOutput?.takeIf { it.isNotBlank() }?.let { SendPlan.Server(it.lowercase()) }
            ?: SendPlan.ConvertOnPhoneMobi
    }
}
