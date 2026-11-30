package com.tactical.neoforge.battle;

import java.util.UUID;

/**
 * One native fang cast's bounded stage arithmetic: the vanilla warmup, the release, the fang lifetime and the
 * abnormal ceilings.
 *
 * <p>Vanilla's {@code Evoker$EvokerAttackSpellGoal} is a {@code SpellcasterUseSpellGoal}: its {@code start()} sets
 * {@code attackWarmupDelay = adjustedTickDelay(20)}, and because that goal does not require an update every tick,
 * {@code adjustedTickDelay} halves it to ten and the goal selector only ticks a running reduced-cadence goal on
 * every other server tick. Ten goal ticks therefore take twenty server ticks, and {@code performSpellCasting} runs
 * on the tick the counter reaches zero. That is the whole warmup; it is the same arithmetic the vex summon uses, so
 * it lives in {@link EvokerSpellCast} and nothing here re-times it.</p>
 *
 * <p>Every fang it creates then owns its own timeline: a native startup delay of at most {@code 1 * 15} ticks, the
 * damage pass seven ticks later and a {@code lifeTicks} counter that starts at {@code 22}. The post-release ceiling
 * is that longest startup plus the life counter plus the removal tick, so it can never cut a real fang short - and
 * that part really is the fang's own, which is why it stays here instead of in the shared state.</p>
 *
 * <p>This class owns no world and no entity: it is the arithmetic only, so the timeline is decidable in a pure
 * test while the server stays the single commit point for the price and for the entities.</p>
 */
public final class EvokerFangsCast {

    /**
     * The server ticks a reduced-cadence spell goal really needs to reach its release.
     *
     * <p>Vanilla's {@code 20} is halved to ten goal ticks by {@code reducedTickDelay}, and {@code Mob.serverAiStep}
     * ticks a running reduced-cadence goal only when {@code (tickCount + id)} is even.</p>
     */
    public static final int WARMUP_TICKS = EvokerSpellCast.WARMUP_TICKS;

    /** Slack over the warmup: a launch that has not released inside this window is not advancing any more. */
    public static final int CHARGE_SLACK_TICKS = EvokerSpellCast.CHARGE_SLACK_TICKS;

    /** The charge ceiling: above the native warmup, so a real cast is never shortened by it. */
    public static final int CHARGE_DEADLINE_TICKS = EvokerSpellCast.CHARGE_DEADLINE_TICKS;

    /** The longest native startup delay a far cast really produces: {@code 1 * l} for the sixteenth fang. */
    public static final int LONGEST_FANG_WARMUP_TICKS = 15;

    /** {@code EvokerFangs.lifeTicks}' initial value: the counter that runs once the startup delay is spent. */
    public static final int FANG_LIFE_TICKS = 22;

    /** Slack over the fang's whole timeline: the removal tick and the server's own ordering. */
    public static final int RELEASE_SLACK_TICKS = 2;

    /**
     * The post-release ceiling: the longest startup, the tick that starts the life counter, the whole life counter
     * and the removal tick.
     *
     * <p>A fang that still exists after this window did not advance, so the encounter stops waiting and hands the
     * turn back instead of holding it forever.</p>
     */
    public static final int RELEASE_DEADLINE_TICKS =
            LONGEST_FANG_WARMUP_TICKS + 1 + FANG_LIFE_TICKS + RELEASE_SLACK_TICKS;

    private final EvokerSpellCast state;

    public EvokerFangsCast(UUID actorId, UUID targetId, long epoch, int price, int startTick) {
        this.state = new EvokerSpellCast(actorId, targetId, epoch, price, startTick);
    }

    public UUID actorId() { return state.actorId(); }

    public UUID targetId() { return state.targetId(); }

    /** The turn epoch this cast was planned in; a cast never survives into another own turn. */
    public long epoch() { return state.epoch(); }

    /** The price frozen before the goal was started; never re-quoted and never charged twice. */
    public int price() { return state.price(); }

    public int startTick() { return state.startTick(); }

    /** True while this cast may still own damage; cleared the moment the encounter gives it up. */
    public boolean active() { return state.active(); }

    /** True once the one native release really happened. */
    public boolean released() { return state.released(); }

    /** The server tick the native release really ran on, or -1 before it. */
    public int releaseTick() { return state.releaseTick(); }

    /** The charge ceiling: a launch still charging here is not advancing and must be given up. */
    public int chargeDeadlineTick() { return state.chargeDeadlineTick(); }

    /** Whether this cast has been charging longer than any real native cast could. */
    public boolean chargeExpired(int now) { return state.chargeExpired(now); }

    /**
     * Mark the one native release.
     *
     * @return true when this call is the release, false when the cast had already released
     */
    public boolean release(int now) { return state.release(now); }

    /** The post-release ceiling, counted from the release itself. */
    public int releaseDeadlineTick() {
        return state.released() ? state.releaseTick() + RELEASE_DEADLINE_TICKS : Integer.MAX_VALUE;
    }

    /** Whether fangs are still around after the whole native timeline should have ended. */
    public boolean releaseExpired(int now) { return state.released() && now >= releaseDeadlineTick(); }

    /** Record one fang the world really registered inside this cast. */
    public void accept() { state.accept(); }

    /** How many fangs of this cast really joined the world. */
    public int accepted() { return state.accepted(); }

    /**
     * Close the one resource commit, exactly as {@link EvokerSpellCast#commit(boolean)} does.
     *
     * @param reallyPaid whether the frozen price was really deducted from this actor before this call
     * @return true only when this call closed the settlement <em>and</em> the price really was paid
     */
    public boolean commit(boolean reallyPaid) { return state.commit(reallyPaid); }

    /** Whether the price was really deducted; a cast that never paid it is never committed. */
    public boolean committed() { return state.committed(); }

    /** Whether the one settlement is closed, whether or not it was paid. */
    public boolean closed() { return state.closed(); }

    /** Give this cast up: every authority bound to it refuses from now on. */
    public void end() { state.end(); }

    public boolean names(UUID actor, UUID target) { return state.names(actor, target); }
}
