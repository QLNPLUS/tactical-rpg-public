package com.tactical.neoforge.battle;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The charge's pure arithmetic: the native band, the one take-off, the one price and the one contact.
 *
 * <p>The dedicated-server fixture proves what the goal and the body really do. These tests prove the part that must
 * be decidable without a world: the ceiling sits above every ordinary flight, only the first real displacement is a
 * take-off, and exactly one close can ever owe the frozen price.</p>
 */
class VexChargeCastTest {

    private static final UUID ACTOR = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    private static final UUID TARGET = UUID.fromString("00000000-0000-0000-0000-0000000000b2");

    @Test
    void theChargeBandIsTheNativeOne() {
        assertEquals(2.0D, VexChargeCast.MIN_RANGE,
                "an opponent at two blocks or closer is never a charge, and the rule's boundary is exclusive");
        assertEquals(8.0D, VexChargeCast.MAX_RANGE);
    }

    @Test
    void aChargeEndsAtItsFortyTickDeadline() {
        assertEquals(40, VexChargeCast.MAX_TICKS);
        VexChargeCast cast = new VexChargeCast(ACTOR, TARGET, 4L, 15, 100);
        assertEquals(140, cast.deadlineTick());
        assertFalse(cast.expired(139));
        assertTrue(cast.expired(140));
    }

    @Test
    void onlyTheFirstRealDisplacementIsATakeOff() {
        VexChargeCast cast = new VexChargeCast(ACTOR, TARGET, 4L, 15, 40);
        assertFalse(cast.tookOff());
        assertEquals(-1, cast.takeoffTick());
        assertTrue(cast.takeoff(43), "the first legal real displacement is the take-off");
        assertEquals(43, cast.takeoffTick());
        assertFalse(cast.takeoff(44), "a later frame never re-dates the take-off");
        assertEquals(43, cast.takeoffTick());
    }

    @Test
    void thePriceIsOwedOnceByTheTakeOffAndNeverTwice() {
        VexChargeCast cast = new VexChargeCast(ACTOR, TARGET, 9L, 15, 40);
        assertEquals(15, cast.price());
        assertEquals(9L, cast.epoch());
        assertEquals(ACTOR, cast.actorId());
        assertEquals(TARGET, cast.targetId());
        assertTrue(cast.names(ACTOR, TARGET));
        assertFalse(cast.names(TARGET, ACTOR), "a charge names one actor and one opponent, not a set");
        assertTrue(cast.commit(true), "the settlement pays once the take-off really paid");
        assertFalse(cast.commit(true), "the same charge can never be settled a second time");
        assertTrue(cast.paid());
    }

    @Test
    void aChargeThatNeverLeftItsFeetOwesNothingAndStillClosesOnce() {
        VexChargeCast cast = new VexChargeCast(ACTOR, TARGET, 9L, 15, 40);
        assertFalse(cast.tookOff());
        assertFalse(cast.commit(false), "no take-off means nothing is owed");
        assertTrue(cast.closed(), "but the settlement is closed, so a later tick cannot reopen it");
        assertFalse(cast.paid(), "an unpaid flight never reads as paid");
        assertFalse(cast.commit(true), "and it can never be paid after the fact");
    }

    @Test
    void oneChargeCarriesAtMostOneNativeContact() {
        VexChargeCast cast = new VexChargeCast(ACTOR, TARGET, 9L, 15, 40);
        cast.takeoff(41);
        assertFalse(cast.hurtAttempted());
        cast.contact(false);
        assertTrue(cast.hurtAttempted());
        assertFalse(cast.hurtLanded(), "a refused native contact is not a hit");
        cast.contact(true);
        assertFalse(cast.hurtLanded(), "a repeated receipt cannot replace the first result");
        cast.end();
        assertFalse(cast.active());
    }
}
