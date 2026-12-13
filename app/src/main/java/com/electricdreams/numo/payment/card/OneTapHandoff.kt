package com.electricdreams.numo.payment.card

import android.content.Context
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * Hands a card detected on the checkout screen to Stripe Tap to Pay without the customer
 * lifting it.
 *
 * Android does not deliver a tag that is still connected to a reader that starts later: it
 * defers the reader-mode change while the tag is present. Once Stripe's tap screen has taken
 * the foreground, [onStripeTookForeground] calls [NfcAdapter.ignore] with a tiny debounce,
 * which disconnects the tag and re-polls, so the held card is discovered again by Stripe's
 * reader. Measured with a stand-in reader on a Motorola edge 60 pro: 84 to 99 ms.
 *
 * Also records timings for the attempt, because Tap to Pay with real cards needs developer
 * options off, which rules out reading logcat during a test.
 */
class OneTapHandoff(
    private val context: Context,
    private val repollDelayMs: Long = DEFAULT_REPOLL_DELAY_MS,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {

    private val handler = Handler(Looper.getMainLooper())

    private var tag: Tag? = null
    private var detectedAt = 0L
    private var screenStartingAt = 0L
    private var repollAt = 0L
    private var repollAccepted: Boolean? = null
    private var repollScheduled = false

    /** True between a detected card and the end of its card attempt. */
    val isActive: Boolean get() = detectedAt != 0L

    /** A payment card was detected while checkout emulated the Cashu tag. */
    fun begin(detectedTag: Tag?) {
        clear()
        tag = detectedTag
        detectedAt = clock()
        Log.i(TAG, "ONE_TAP handoff: card detected, starting card payment")
    }

    /** Stripe is about to open its tap screen. */
    fun onStripeScreenStarting() {
        if (!isActive) return
        screenStartingAt = clock()
        Log.i(TAG, "ONE_TAP handoff: Stripe screen starting at +${screenStartingAt - detectedAt} ms")
    }

    /** Checkout was paused by Stripe's tap screen; re-poll the held card once its reader is on. */
    fun onStripeTookForeground() {
        val heldTag = tag ?: return
        if (!isActive || repollScheduled) return
        repollScheduled = true
        handler.postDelayed({ repoll(heldTag) }, repollDelayMs)
    }

    private fun repoll(heldTag: Tag) {
        if (!isActive) return
        val adapter = NfcAdapter.getDefaultAdapter(context) ?: return
        repollAt = clock()
        repollAccepted = try {
            adapter.ignore(heldTag, IGNORE_DEBOUNCE_MS, null, handler)
        } catch (e: Exception) {
            Log.w(TAG, "ignore() failed: ${e.message}")
            false
        }
        Log.i(TAG, "ONE_TAP handoff: re-poll at +${repollAt - detectedAt} ms, accepted=$repollAccepted")
    }

    /**
     * Stripe has read the card. Returns a one-line timing summary for the screen, or null when
     * this card attempt did not start from a detected tap.
     */
    fun onCardRead(): String? {
        if (!isActive) return null
        val readAt = clock()
        val summary = buildString {
            append("One tap: card read ${readAt - detectedAt} ms after detection")
            if (screenStartingAt != 0L) append(" (Stripe screen +${screenStartingAt - detectedAt} ms")
            if (repollAt != 0L) append(", re-poll +${repollAt - detectedAt} ms")
            if (screenStartingAt != 0L) append(")")
            if (repollAccepted == false) append(", re-poll refused")
        }
        Log.i(TAG, "ONE_TAP handoff: $summary")
        clear()
        return summary
    }

    /** The card attempt ended, or checkout closed. */
    fun clear() {
        handler.removeCallbacksAndMessages(null)
        tag = null
        detectedAt = 0L
        screenStartingAt = 0L
        repollAt = 0L
        repollAccepted = null
        repollScheduled = false
    }

    companion object {
        private const val TAG = "OneTapHandoff"
        private const val IGNORE_DEBOUNCE_MS = 1

        /**
         * Wait after Stripe's screen takes the foreground before re-polling. Too early and the
         * card is re-discovered before Stripe's reader is listening; to be tuned on a device.
         */
        const val DEFAULT_REPOLL_DELAY_MS = 700L
    }
}
