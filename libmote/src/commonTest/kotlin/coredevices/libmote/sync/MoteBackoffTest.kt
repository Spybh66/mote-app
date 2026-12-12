package coredevices.libmote.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class MoteBackoffTest {
    private val time = TestTimeSource()
    private val backoff = MoteBackoff(time)

    @Test
    fun unknownDeviceIsAllowed() {
        assertTrue(backoff.allows("a"))
        assertNull(backoff.nextExpiry())
    }

    @Test
    fun heldDeviceIsIgnoredUntilTheHoldEnds() {
        backoff.hold("a", 2.minutes)
        assertFalse(backoff.allows("a"))
        assertTrue(backoff.allows("b"))
        time += 119.seconds
        assertFalse(backoff.allows("a"))
        time += 1.seconds
        assertTrue(backoff.allows("a"))
        assertNull(backoff.nextExpiry())
    }

    @Test
    fun nextExpiryIsTheEarliestHold() {
        backoff.hold("a", 2.minutes)
        backoff.hold("b", 20.seconds)
        time += 5.seconds
        assertEquals(15.seconds, backoff.nextExpiry())
        time += 15.seconds
        assertEquals(100.seconds, backoff.nextExpiry())
    }

    @Test
    fun aNewHoldReplacesTheOldOne() {
        backoff.hold("a", 2.minutes)
        backoff.hold("a", 20.seconds)
        time += 20.seconds
        assertTrue(backoff.allows("a"))
    }
}
