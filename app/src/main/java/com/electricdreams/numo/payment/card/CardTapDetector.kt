package com.electricdreams.numo.payment.card

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.IntentFilter
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.IOException

/**
 * Prototype for "one tap for both": while checkout emulates the Cashu NFC tag, notices when a
 * contactless bank card is held to the phone so checkout can hand off to Stripe Tap to Pay.
 *
 * Stripe's reader turns off card emulation, so the two cannot run together. Instead the phone
 * keeps emulating the Cashu tag and also polls for cards in the background; only a card that
 * answers the EMV payment directory (PPSE) counts as a card tap.
 */
interface CardTapDetector {

    /** Starts watching for card taps. Call from onResume. */
    fun start(activity: Activity)

    /** Stops watching. Call from onPause. */
    fun stop(activity: Activity)

    /**
     * Hands an intent delivered to onNewIntent to the detector. Returns true when the intent
     * was an NFC tag discovery that the detector consumed.
     */
    fun onNewIntent(intent: Intent): Boolean

    fun interface Listener {
        /** Called on a background thread with how long the tag took to identify. */
        fun onCardTapped(result: CardTapResult)
    }
}

/** The outcome of examining one tag the phone discovered while polling. */
data class CardTapResult(
    val isPaymentCard: Boolean,
    val techList: List<String>,
    /** Time from the tag intent arriving to the PPSE answer, in milliseconds. */
    val identifyMillis: Long,
    val ppseStatusWord: String?,
    /** The discovered tag, kept so an experiment can act on it; null for the debug trigger. */
    val tag: Tag? = null,
) {
    override fun toString(): String =
        "CardTapResult(isPaymentCard=$isPaymentCard, techList=$techList, " +
            "identifyMillis=$identifyMillis, ppseStatusWord=$ppseStatusWord)"
}

/** Pure helpers for the EMV PPSE check, kept apart so they can be unit tested. */
object EmvPpse {

    /** SELECT by name "2PAY.SYS.DDF01", the contactless payment directory every card answers. */
    val SELECT_PPSE: ByteArray = byteArrayOf(
        0x00, 0xA4.toByte(), 0x04, 0x00, 0x0E,
        0x32, 0x50, 0x41, 0x59, 0x2E, 0x53, 0x59, 0x53, 0x2E, 0x44, 0x44, 0x46, 0x30, 0x31,
        0x00,
    )

    /** True when [response] ends in 90 00 and carries an FCI template (tag 6F). */
    fun isPaymentCardResponse(response: ByteArray?): Boolean {
        if (response == null || response.size < 3) return false
        val sw1 = response[response.size - 2].toInt() and 0xFF
        val sw2 = response[response.size - 1].toInt() and 0xFF
        return sw1 == 0x90 && sw2 == 0x00 && (response[0].toInt() and 0xFF) == 0x6F
    }

    /** The trailing status word as hex, e.g. "9000", or null when there is none. */
    fun statusWord(response: ByteArray?): String? {
        if (response == null || response.size < 2) return null
        return "%02X%02X".format(
            response[response.size - 2].toInt() and 0xFF,
            response[response.size - 1].toInt() and 0xFF,
        )
    }
}

/**
 * Real detector: NFC foreground dispatch for IsoDep tags. Foreground dispatch, unlike reader
 * mode, leaves host card emulation running, so the Cashu tag stays readable while it polls.
 */
class NfcCardTapDetector(
    private val listener: CardTapDetector.Listener,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) : CardTapDetector {

    override fun start(activity: Activity) {
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: run {
            Log.w(TAG, "No NFC adapter; card tap detection off")
            return
        }
        try {
            val intent = Intent(activity, activity.javaClass)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            // Mutable so the system can attach the discovered Tag to the intent.
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getActivity(activity, REQUEST_CODE, intent, flags)
            val filters = arrayOf(IntentFilter(NfcAdapter.ACTION_TECH_DISCOVERED))
            val techLists = arrayOf(arrayOf(IsoDep::class.java.name))
            adapter.enableForegroundDispatch(activity, pendingIntent, filters, techLists)
            Log.d(TAG, "Card tap detection started (foreground dispatch, HCE kept)")
        } catch (e: Exception) {
            Log.e(TAG, "Could not start card tap detection", e)
        }
    }

    override fun stop(activity: Activity) {
        try {
            NfcAdapter.getDefaultAdapter(activity)?.disableForegroundDispatch(activity)
            Log.d(TAG, "Card tap detection stopped")
        } catch (e: Exception) {
            Log.e(TAG, "Could not stop card tap detection", e)
        }
    }

    override fun onNewIntent(intent: Intent): Boolean {
        val action = intent.action ?: return false
        if (action != NfcAdapter.ACTION_TECH_DISCOVERED &&
            action != NfcAdapter.ACTION_TAG_DISCOVERED &&
            action != NfcAdapter.ACTION_NDEF_DISCOVERED
        ) {
            return false
        }
        val tag = tagFrom(intent) ?: return false
        val arrivedAt = clock()
        Log.d(TAG, "Tag discovered: ${tag.techList.joinToString()}")
        Thread({ identify(tag, arrivedAt) }, "card-tap-identify").start()
        return true
    }

    private fun identify(tag: Tag, arrivedAt: Long) {
        val techs = tag.techList.map { it.substringAfterLast('.') }
        var response: ByteArray? = null
        val isoDep = IsoDep.get(tag)
        if (isoDep != null) {
            try {
                isoDep.connect()
                isoDep.timeout = PPSE_TIMEOUT_MS
                response = isoDep.transceive(EmvPpse.SELECT_PPSE)
            } catch (e: IOException) {
                Log.w(TAG, "PPSE select failed: ${e.message}")
            } catch (e: SecurityException) {
                Log.w(TAG, "Tag went away before PPSE: ${e.message}")
            } finally {
                try {
                    isoDep.close()
                } catch (e: IOException) {
                    Log.w(TAG, "Closing IsoDep failed: ${e.message}")
                }
            }
        }
        val result = CardTapResult(
            isPaymentCard = EmvPpse.isPaymentCardResponse(response),
            techList = techs,
            identifyMillis = clock() - arrivedAt,
            ppseStatusWord = EmvPpse.statusWord(response),
            tag = tag,
        )
        Log.i(TAG, "ONE_TAP identify: $result")
        listener.onCardTapped(result)
    }

    @Suppress("DEPRECATION")
    private fun tagFrom(intent: Intent): Tag? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        } else {
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
        }

    companion object {
        private const val TAG = "CardTapDetector"
        private const val REQUEST_CODE = 4711
        private const val PPSE_TIMEOUT_MS = 1000
    }
}

/**
 * Debug trigger: lets a test or an adb broadcast fake a card tap on devices or emulators
 * without a card, so the hand-off path can be exercised.
 */
class DebugCardTapDetector(private val listener: CardTapDetector.Listener) : CardTapDetector {
    override fun start(activity: Activity) = Unit
    override fun stop(activity: Activity) = Unit
    override fun onNewIntent(intent: Intent): Boolean {
        if (intent.action != ACTION_FAKE_CARD_TAP) return false
        listener.onCardTapped(
            CardTapResult(
                isPaymentCard = true,
                techList = listOf("Debug"),
                identifyMillis = 0,
                ppseStatusWord = "9000",
            )
        )
        return true
    }

    companion object {
        const val ACTION_FAKE_CARD_TAP = "com.electricdreams.numo.debug.FAKE_CARD_TAP"
    }
}
