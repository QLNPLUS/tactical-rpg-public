package com.tactical.neoforge.battle;

import com.tactical.core.combat.BattleRules;

import java.util.UUID;

/**
 * One native vex summon's bounded stage arithmetic: the vanilla warmup, the release and the abnormal ceiling.
 *
 * <p>Vanilla's {@code Evoker$EvokerSummonSpellGoal} is a {@code SpellcasterIllager$SpellcasterUseSpellGoal} that does
 * not override {@code getCastWarmupTime}, so its warmup is exactly the shared twenty goal-tick arithmetic - ten goal
 * ticks over twenty server ticks - and {@code performSpellCasting} runs on the tick it reaches zero. The frozen price,
 * the own-turn epoch and the one settlement live in {@link EvokerSpellCast}, which is the same truth the fang cast
 * uses; nothing here re-times or re-prices the spell.</p>
 *
 * <p>Unlike a fang cast, a summon owns no lingering native timeline: the children it produced exist afterwards as
 * roster units of their own, with their own vanilla limited life, so this cast ends with its one release and the turn
 * goes back in the same server tick. Nothing here invents a second clock for them.</p>
 *
 * <p>This class owns no world and no entity: it is the arithmetic only, so the timeline is decidable in a pure test
 * while the server stays the single commit point for the price and for the children.</p>
 */
public final class EvokerSummonCast {

    /** The shared native warmup, in goal ticks before the reduced-cadence halving. */
    public static final int WARMUP_TICKS = EvokerSpellCast.WARMUP_TICKS;

    /** Slack over the warmup: a launch that has not released inside this window is not advancing any more. */
    public static final int CHARGE_SLACK_TICKS = EvokerSpellCast.CHARGE_SLACK_TICKS;

    /** The charge ceiling: above the native warmup, so a real cast is never shortened by it. */
    public static final int CHARGE_DEADLINE_TICKS = EvokerSpellCast.CHARGE_DEADLINE_TICKS;

    /** Vanilla's own batch size: the most children one release can produce. */
    public static final int BATCH_CANDIDATES = BattleRules.EVOKER_SUMMON_VEX_BATCH;

    private final EvokerSpellCast state;

    public EvokerSummonCast(UUID actorId, UUID targetId, long epoch, int price, int startTick) {
        this.state = new EvokerSpellCast(actorId, targetId, epoch, price, startTick);
    }

    public UUID actorId() { return state.actorId(); }

    public UUID targetId() { return state.targetId(); }

    /** The turn epoch this summon was planned in; a summon never survives into another own turn. */
    public long epoch() { return state.epoch(); }

    /** The price frozen before the goal was started; never re-quoted and never charged twice. */
    public int price() { return state.price(); }

    public int startTick() { return state.startTick(); }

    /** True while this summon may still take children in; cleared the moment the encounter gives it up. */
    public boolean active() { return state.active(); }

    /** True once the one native release really happened. */
    public boolean released() { return state.released(); }

    /** The server tick the native release really ran on, or -1 before it. */
    public int releaseTick() { return state.releaseTick(); }

    /** The charge ceiling: a launch still charging here is not advancing and must be given up. */
    public int chargeDeadlineTick() { return state.chargeDeadlineTick(); }

    /** Whether this summon has been charging longer than any real native cast could. */
    public boolean chargeExpired(int now) { return state.chargeExpired(now); }

    /**
     * Mark the one native release.
     *
     * @return true when this call is the release, false when the cast had already released
     */
    public boolean release(int now) { return state.release(now); }

    /** Record one child the encounter really registered inside this cast. */
    public void accept() { state.accept(); }

    /** How many children of this cast really joined this encounter's roster. */
    public int accepted() { return state.accepted(); }

    /**
     * Close the one resource commit, exactly as {@link EvokerSpellCast#commit(boolean)} does.
     *
     * @param reallyPaid whether the frozen price was really deducted from this actor before this call
     * @return true only when this call closed the settlement <em>and</em> the price really was paid
     */
    public boolean commit(boolean reallyPaid) { return state.commit(reallyPaid); }

    /** Whether the price was really deducted; a summon that never paid it is never committed. */
    public boolean committed() { return state.committed(); }

    /** Whether the one settlement is closed, whether or not it was paid. */
    public boolean closed() { return state.closed(); }

    /** Give this summon up: every authority bound to it refuses from now on. */
    public void end() { state.end(); }

    public boolean names(UUID actor, UUID target) { return state.names(actor, target); }
}
