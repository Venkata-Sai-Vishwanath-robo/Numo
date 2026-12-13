package com.electricdreams.numo.payment.card

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class OneTapHandoffTest {

    private var now = 1_000L
    private val handoff = OneTapHandoff(
        context = ApplicationProvider.getApplicationContext(),
        repollDelayMs = 700L,
        clock = { now },
    )

    @Test
    fun `card read after detection reports timings`() {
        handoff.begin(null)
        now += 250
        handoff.onStripeScreenStarting()
        now += 1_150

        val summary = handoff.onCardRead()

        assertEquals("One tap: card read 1400 ms after detection (Stripe screen +250 ms)", summary)
        assertFalse(handoff.isActive)
    }

    @Test
    fun `card read without a detected tap reports nothing`() {
        handoff.onStripeScreenStarting()

        assertNull(handoff.onCardRead())
    }

    @Test
    fun `clear ends the attempt`() {
        handoff.begin(null)
        assertTrue(handoff.isActive)

        handoff.clear()

        assertFalse(handoff.isActive)
        assertNull(handoff.onCardRead())
    }

    @Test
    fun `stripe taking foreground without a tag schedules no re-poll`() {
        handoff.begin(null)
        handoff.onStripeTookForeground()

        ShadowLooper.idleMainLooper(1_000, java.util.concurrent.TimeUnit.MILLISECONDS)

        assertEquals(
            "One tap: card read 0 ms after detection",
            handoff.onCardRead(),
        )
    }
}
