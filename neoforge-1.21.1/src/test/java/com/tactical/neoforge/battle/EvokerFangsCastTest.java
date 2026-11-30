package com.tactical.neoforge.battle;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cast's pure arithmetic: the native warmup, the release, the fang timeline and the one settlement.
 *
 * <p>The dedicated-server fixture proves what the entity and the goal really do. These tests prove the part that
 * must be decidable without a world: the release ceiling is above vanilla's warmup, the post-release ceiling covers
 * the longest fang vanilla can place, the price is frozen at the launch, and exactly one close can ever owe it.</p>
 */
class EvokerFangsCastTest {

    private static final UUID ACTOR = UUID.fromString("00000000-0000-0000-0000-0000000000e1");
    private static final UUID TARGET = UUID.fromString("00000000-0000-0000-0000-0000000000f2");

    @Test
    void theReleaseCeilingIsAboveTheNativeWarmupSoItCanNeverShortenACast() {
        assertTrue(EvokerFangsCast.CHARGE_DEADLINE_TICKS > EvokerFangsCast.WARMUP_TICKS,
                "a real twenty tick native warmup must fit inside the release ceiling");
        EvokerFangsCast cast = new EvokerFangsCast(ACTOR, TARGET, 4L, 20, 100);
        assertEquals(124, cast.chargeDeadlineTick());
        assertFalse(cast.chargeExpired(123));
        assertTrue(cast.chargeExpired(124));
    }

    @Test
    void thePostReleaseCeilingCoversTheLongestFangVanillaCanPlace() {
        // The far branch's sixteenth fang carries a native startup delay of 1 * 15 ticks and a 22 tick life counter;
        // the ceiling has to sit above that whole timeline, not above the shortest one.
        assertTrue(EvokerFangsCast.RELEASE_DEADLINE_TICKS > EvokerFangsCast.LONGEST_FANG_WARMUP_TICKS
                + EvokerFangsCast.FANG_LIFE_TICKS, "a slow fang must never be cut short by the ceiling");
        assertEquals(40, EvokerFangsCast.RELEASE_DEADLINE_TICKS);
        EvokerFangsCast cast = new EvokerFangsCast(ACTOR, TARGET, 4L, 20, 0);
        assertEquals(Integer.MAX_VALUE, cast.releaseDeadlineTick(), "a running charge has no post-release ceiling yet");
        assertTrue(cast.release(20));
        assertEquals(60, cast.releaseDeadlineTick());
        assertFalse(cast.releaseExpired(59));
        assertTrue(cast.releaseExpired(60));
    }

    @Test
    void thePriceIsFrozenAndTheOneCommitCanNeverPayTwice() {
        EvokerFangsCast cast = new EvokerFangsCast(ACTOR, TARGET, 9L, 25, 40);
        assertEquals(25, cast.price());
        assertEquals(9L, cast.epoch());
        assertEquals(ACTOR, cast.actorId());
        assertEquals(TARGET, cast.targetId());
        assertTrue(cast.names(ACTOR, TARGET));
        assertFalse(cast.names(TARGET, ACTOR), "a cast names one actor and one opponent, not a set");
        cast.accept();
        cast.accept();
        assertEquals(2, cast.accepted());
        assertTrue(cast.commit(true), "the settlement pays once the price was really deducted");
        assertFalse(cast.commit(true), "the same cast can never be settled a second time");
        assertTrue(cast.committed());
    }

    @Test
    void aReleaseThatPlacedNothingOwesNothingAndStillClosesOnce() {
        EvokerFangsCast cast = new EvokerFangsCast(ACTOR, TARGET, 9L, 25, 40);
        assertEquals(0, cast.accepted());
        assertFalse(cast.commit(false), "no accepted fang means nothing is owed");
        assertTrue(cast.closed(), "but the settlement is closed, so a later tick cannot reopen it");
        assertFalse(cast.committed(), "an unpaid settlement never reads as committed");
        assertFalse(cast.commit(true), "and it can never be paid after the fact");
    }

    @Test
    void anUnpayableBatchStaysUncommittedSoItsFangsMayNeverHurtAnybody() {
        // A batch that could not really be paid for must not read as committed: the guard asks exactly this, so the
        // fangs that were already placed stay harmless until the encounter withdraws them.
        EvokerFangsCast cast = new EvokerFangsCast(ACTOR, TARGET, 9L, 25, 40);
        cast.accept();
        assertTrue(cast.active());
        assertFalse(cast.commit(false), "a settlement that could not deduct the price is not a payment");
        assertTrue(cast.closed());
        assertFalse(cast.committed());
        cast.end();
        assertFalse(cast.active());
    }

    @Test
    void theReleaseIsWrittenOnceAndEndingWithdrawsTheCast() {
        EvokerFangsCast cast = new EvokerFangsCast(ACTOR, TARGET, 9L, 25, 0);
        assertFalse(cast.released());
        assertEquals(-1, cast.releaseTick());
        assertTrue(cast.release(20));
        assertEquals(20, cast.releaseTick());
        assertFalse(cast.release(21), "a second release is not this cast's release");
        assertTrue(cast.active());
        cast.end();
        assertFalse(cast.active(), "a given-up cast holds no authority any more");
    }
}
