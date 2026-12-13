package com.electricdreams.numo.payment.card

import android.app.Activity
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.IOException

/**
 * Experiment: after a card is detected, imitates Stripe Tap to Pay taking over NFC, to learn
 * whether a card that stays on the phone reaches the new reader.
 *
 * Stripe's EMV kernel calls enableReaderMode with flags 0x83 (NFC-A, NFC-B, skip NDEF check)
 * and default extras. This probe does the same, then:
 * 1. waits [PLAIN_WAIT_MS] to see whether the held card is delivered without lifting;
 * 2. if not, calls [NfcAdapter.ignore] with a tiny debounce to force a re-poll, and waits
 *    [IGNORE_WAIT_MS] more.
 */
class ReaderHandoffProbe(
    private val activity: Activity,
    private val onFinished: (Outcome) -> Unit,
) {

    enum class Phase { PLAIN, AFTER_IGNORE, NOT_READ }

    data class Outcome(
        val phase: Phase,
        /** Time from enabling reader mode (or from ignore()) to the card reaching the reader. */
        val millis: Long,
        val ppseStatusWord: String?,
        val ignoreAccepted: Boolean?,
    )

    private val handler = Handler(Looper.getMainLooper())
    private val adapter: NfcAdapter? = NfcAdapter.getDefaultAdapter(activity)

    @Volatile private var phase = Phase.PLAIN
    @Volatile private var phaseStartedAt = 0L
    @Volatile private var finished = true
    private var ignoreAccepted: Boolean? = null

    val isRunning: Boolean get() = !finished

    fun run(detectedTag: Tag) {
        val nfc = adapter ?: return
        finished = false
        phase = Phase.PLAIN
        ignoreAccepted = null
        try {
            nfc.disableForegroundDispatch(activity)
        } catch (e: Exception) {
            Log.w(TAG, "disableForegroundDispatch failed: ${e.message}")
        }
        phaseStartedAt = SystemClock.elapsedRealtime()
        nfc.enableReaderMode(activity, ::onTagDiscovered, STRIPE_READER_FLAGS, Bundle())
        Log.i(TAG, "ONE_TAP probe: reader mode on (flags 0x83), waiting for held card")
        handler.postDelayed({ forceRepoll(nfc, detectedTag) }, PLAIN_WAIT_MS)
    }

    fun cancel() {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(null)
        disableReaderMode()
        Log.i(TAG, "ONE_TAP probe: cancelled")
    }

    private fun forceRepoll(nfc: NfcAdapter, detectedTag: Tag) {
        if (finished) return
        phase = Phase.AFTER_IGNORE
        phaseStartedAt = SystemClock.elapsedRealtime()
        val accepted = try {
            nfc.ignore(detectedTag, IGNORE_DEBOUNCE_MS, { Log.i(TAG, "ONE_TAP probe: tag removed") }, handler)
        } catch (e: Exception) {
            Log.w(TAG, "ignore() failed: ${e.message}")
            false
        }
        ignoreAccepted = accepted
        Log.i(TAG, "ONE_TAP probe: plain wait expired; ignore() accepted=$accepted")
        handler.postDelayed({ finish(Phase.NOT_READ, 0, null) }, IGNORE_WAIT_MS)
    }

    /** Reader-mode callback; runs on an NFC binder thread. */
    private fun onTagDiscovered(tag: Tag) {
        if (finished) return
        val elapsed = SystemClock.elapsedRealtime() - phaseStartedAt
        val currentPhase = phase
        var response: ByteArray? = null
        IsoDep.get(tag)?.let { isoDep ->
            try {
                isoDep.connect()
                response = isoDep.transceive(EmvPpse.SELECT_PPSE)
            } catch (e: IOException) {
                Log.w(TAG, "PPSE in reader mode failed: ${e.message}")
            } finally {
                try {
                    isoDep.close()
                } catch (e: IOException) {
                    Log.w(TAG, "Closing IsoDep failed: ${e.message}")
                }
            }
        }
        handler.post { finish(currentPhase, elapsed, EmvPpse.statusWord(response)) }
    }

    private fun finish(result: Phase, millis: Long, statusWord: String?) {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(null)
        disableReaderMode()
        val outcome = Outcome(result, millis, statusWord, ignoreAccepted)
        Log.i(TAG, "ONE_TAP probe result: $outcome")
        onFinished(outcome)
    }

    private fun disableReaderMode() {
        try {
            adapter?.disableReaderMode(activity)
        } catch (e: Exception) {
            Log.w(TAG, "disableReaderMode failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "ReaderHandoffProbe"

        /** The flags Stripe's Tap to Pay kernel passes to enableReaderMode (SDK 6.0.0). */
        const val STRIPE_READER_FLAGS = NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK

        private const val PLAIN_WAIT_MS = 1_000L
        private const val IGNORE_WAIT_MS = 4_000L
        private const val IGNORE_DEBOUNCE_MS = 1
    }
}
