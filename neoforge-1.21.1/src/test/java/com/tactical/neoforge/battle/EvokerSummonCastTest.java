package com.tactical.neoforge.battle;

import com.tactical.core.combat.BattleRules;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The summon's pure arithmetic and the one settlement it shares with the fang cast.
 *
 * <p>The dedicated-server fixture proves what the goal and the entities really do. These tests prove the part that
 * must be decidable without a world: the release ceiling is above vanilla's warmup, the batch size is vanilla's own
 * three, the price is frozen at the launch, and exactly one close can ever owe it - the same shared truth the fang
 * cast uses.</p>
 */
class EvokerSummonCastTest {

    private static final UUID ACTOR = UUID.fromString("00000000-0000-0000-0000-0000000000e1");
    private static final UUID TARGET = UUID.fromString("00000000-0000-0000-0000-0000000000f2");

    @Test
    void theReleaseCeilingIsAboveTheNativeWarmupSoItCanNeverShortenASummon() {
        assertTrue(EvokerSummonCast.CHARGE_DEADLINE_TICKS > EvokerSummonCast.WARMUP_TICKS,
                "a real twenty tick native warmup must fit inside the release ceiling");
        assertEquals(EvokerSpellCast.CHARGE_DEADLINE_TICKS, EvokerSummonCast.CHARGE_DEADLINE_TICKS,
                "the shared spell arithmetic owns the ceiling, so both spells cannot drift apart");
        EvokerSummonCast cast = new EvokerSummonCast(ACTOR, TARGET, 4L, 30, 100);
        assertEquals(124, cast.chargeDeadlineTick());
        assertFalse(cast.chargeExpired(123));
        assertTrue(cast.chargeExpired(124));
    }

    @Test
    void oneBatchIsVanillasOwnThreeChildren() {
        assertEquals(3, EvokerSummonCast.BATCH_CANDIDATES);
        assertEquals(BattleRules.EVOKER_SUMMON_VEX_BATCH, EvokerSummonCast.BATCH_CANDIDATES,
                "the ruleset's per-parent ceiling is the one batch vanilla's spell really produces");
    }

    @Test
    void thePriceIsFrozenAndTheOneCommitCanNeverPayTwice() {
        EvokerSummonCast cast = new EvokerSummonCast(ACTOR, TARGET, 9L, 30, 40);
        assertEquals(30, cast.price());
        assertEquals(9L, cast.epoch());
        assertEquals(ACTOR, cast.actorId());
        assertEquals(TARGET, cast.targetId());
        assertTrue(cast.names(ACTOR, TARGET));
        assertFalse(cast.names(TARGET, ACTOR), "a summon names one actor and one opponent, not a set");
        cast.accept();
        cast.accept();
        cast.accept();
        assertEquals(3, cast.accepted(), "the whole batch is counted by registered children");
        assertTrue(cast.commit(true), "the settlement pays once the price was really deducted");
        assertFalse(cast.commit(true), "the same summon can never be settled a second time");
        assertTrue(cast.committed());
    }

    @Test
    void aReleaseThatRegisteredNothingOwesNothingAndStillClosesOnce() {
        EvokerSummonCast cast = new EvokerSummonCast(ACTOR, TARGET, 9L, 30, 40);
        assertEquals(0, cast.accepted());
        assertFalse(cast.commit(false), "no registered child means nothing is owed");
        assertTrue(cast.closed(), "but the settlement is closed, so a later tick cannot reopen it");
        assertFalse(cast.committed(), "an unpaid settlement never reads as committed");
        assertFalse(cast.commit(true), "and it can never be paid after the fact");
    }

    @Test
    void anUnpayableBatchStaysUncommittedSoItsChildrenWereTakenBack() {
        EvokerSummonCast cast = new EvokerSummonCast(ACTOR, TARGET, 9L, 30, 40);
        cast.accept();
        assertFalse(cast.commit(false));
        assertFalse(cast.committed(), "a batch that could not be paid for is never a paid batch");
        assertTrue(cast.active(), "the cast itself is only ended by the encounter");
        cast.end();
        assertFalse(cast.active());
    }

    @Test
    void theReleaseIsMarkedOnceAndMovementReachesTheSlots() {
        EvokerSummonCast cast = new EvokerSummonCast(ACTOR, TARGET, 9L, 30, 0);
        assertFalse(cast.released());
        assertEquals(-1, cast.releaseTick());
        assertTrue(cast.release(20), "the first release call is the release");
        assertEquals(20, cast.releaseTick());
        assertFalse(cast.release(21), "a release is never counted twice");
        assertEquals(20, cast.releaseTick());
    }
}
