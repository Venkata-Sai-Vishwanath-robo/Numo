package com.electricdreams.numo.payment.card

import android.content.Intent
import android.nfc.NfcAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CardTapDetectorTest {

    @Test
    fun `PPSE command selects 2PAY SYS DDF01`() {
        val name = EmvPpse.SELECT_PPSE.copyOfRange(5, 19).toString(Charsets.US_ASCII)
        assertEquals("2PAY.SYS.DDF01", name)
        assertEquals(14, EmvPpse.SELECT_PPSE[4].toInt())
    }

    @Test
    fun `FCI template ending in 9000 is a payment card`() {
        val response = byteArrayOf(0x6F, 0x02, 0x84.toByte(), 0x00, 0x90.toByte(), 0x00)
        assertTrue(EmvPpse.isPaymentCardResponse(response))
        assertEquals("9000", EmvPpse.statusWord(response))
    }

    @Test
    fun `file not found is not a payment card`() {
        val response = byteArrayOf(0x6A, 0x82.toByte())
        assertFalse(EmvPpse.isPaymentCardResponse(response))
        assertEquals("6A82", EmvPpse.statusWord(response))
    }

    @Test
    fun `9000 without FCI template is not a payment card`() {
        assertFalse(EmvPpse.isPaymentCardResponse(byteArrayOf(0x01, 0x90.toByte(), 0x00)))
    }

    @Test
    fun `missing response is not a payment card`() {
        assertFalse(EmvPpse.isPaymentCardResponse(null))
        assertNull(EmvPpse.statusWord(null))
    }

    @Test
    fun `debug trigger reports a payment card`() {
        var received: CardTapResult? = null
        val detector = DebugCardTapDetector { received = it }

        val consumed = detector.onNewIntent(Intent(DebugCardTapDetector.ACTION_FAKE_CARD_TAP))

        assertTrue(consumed)
        assertTrue(received?.isPaymentCard == true)
    }

    @Test
    fun `debug trigger ignores other intents`() {
        var calls = 0
        val detector = DebugCardTapDetector { calls++ }

        assertFalse(detector.onNewIntent(Intent(Intent.ACTION_VIEW)))
        assertEquals(0, calls)
    }

    @Test
    fun `NFC detector ignores intents without a tag`() {
        var calls = 0
        val detector = NfcCardTapDetector({ calls++ })

        assertFalse(detector.onNewIntent(Intent(NfcAdapter.ACTION_TECH_DISCOVERED)))
        assertFalse(detector.onNewIntent(Intent(Intent.ACTION_MAIN)))
        assertEquals(0, calls)
    }
}
