package com.tactical.neoforge.battle;

import java.util.Objects;
import java.util.UUID;

/**
 * The part of one borrowed evoker spell that both of this family's casts really share: the frozen price, the own-turn
 * epoch it was planned in, the native charge ceiling, the count of things the release really produced, and the one
 * settlement that can ever owe that price.
 *
 * <p>Vanilla's {@code SpellcasterIllager$SpellcasterUseSpellGoal} is one warmup arithmetic for both of the evoker's
 * spells: neither goal overrides {@code getCastWarmupTime}, so {@code start()} sets {@code
 * attackWarmupDelay = adjustedTickDelay(20)}, which the reduced-cadence halving turns into ten goal ticks, and {@code
 * Mob.serverAiStep} then ticks a running goal only on every other server tick. Both casts are therefore launched,
 * charged and settled by exactly the same arithmetic, and keeping that arithmetic in one place is what stops the
 * fang's timeline and the summon's registration from drifting into two different notions of "paid once".</p>
 *
 * <p>What is deliberately <em>not</em> shared: the fang's post-release timeline (its fangs keep hurting on their own
 * native clock) and the summon's registration of real children into the roster. Those belong to their own classes,
 * because generalising them would mean generalising each spell's native callback - and those really differ.</p>
 */
public final class EvokerSpellCast {

    /** The base warmup vanilla's shared spell goal uses, in goal ticks before the reduced-cadence halving. */
    public static final int WARMUP_TICKS = 20;

    /** Slack over the warmup: a launch that has not released inside this window is not advancing any more. */
    public static final int CHARGE_SLACK_TICKS = 4;

    /** The charge ceiling: above the native warmup, so a real cast is never shortened by it. */
    public static final int CHARGE_DEADLINE_TICKS = WARMUP_TICKS + CHARGE_SLACK_TICKS;

    private final UUID actorId;
    private final UUID targetId;
    private final long epoch;
    private final int price;
    private final int startTick;
    private int releaseTick = -1;
    private int accepted;
    private boolean committed;
    private boolean closed;
    private boolean ended;

    public EvokerSpellCast(UUID actorId, UUID targetId, long epoch, int price, int startTick) {
        this.actorId = Objects.requireNonNull(actorId, "actor id");
        this.targetId = Objects.requireNonNull(targetId, "target id");
        if (price <= 0) throw new IllegalArgumentException("A spell cast must have a positive frozen price");
        this.epoch = epoch;
        this.price = price;
        this.startTick = startTick;
    }

    public UUID actorId() { return actorId; }

    public UUID targetId() { return targetId; }

    /** The turn epoch this cast was planned in; a cast never survives into another own turn. */
    public long epoch() { return epoch; }

    /** The price frozen before the goal was started; never re-quoted and never charged twice. */
    public int price() { return price; }

    public int startTick() { return startTick; }

    /** True while this cast may still own what it produced; cleared the moment the encounter gives it up. */
    public boolean active() { return !ended; }

    /** True once the one native release really happened. */
    public boolean released() { return releaseTick >= 0; }

    /** The server tick the native release really ran on, or -1 before it. */
    public int releaseTick() { return releaseTick; }

    /** The charge ceiling: a launch still charging here is not advancing and must be given up. */
    public int chargeDeadlineTick() { return startTick + CHARGE_DEADLINE_TICKS; }

    /** Whether this cast has been charging longer than any real native cast could. */
    public boolean chargeExpired(int now) { return now >= chargeDeadlineTick(); }

    /**
     * Mark the one native release.
     *
     * @return true when this call is the release, false when the cast had already released
     */
    public boolean release(int now) {
        if (releaseTick >= 0) return false;
        releaseTick = now;
        return true;
    }

    /** Record one thing the release really produced and the encounter really took. */
    public void accept() { accepted++; }

    /** How many things of this cast really joined the encounter. */
    public int accepted() { return accepted; }

    /**
     * Close the one resource commit.
     *
     * <p>Vanilla produces a whole batch from one gesture, so the price belongs to the batch: at least one accepted
     * thing owes it exactly once, and a release whose every candidate was refused owes nothing. This is also the one
     * place the settlement is closed - a cast can never be settled twice, and a cast that could not really be paid
     * for stays uncommitted, because {@link #committed()} means "the price was really deducted" and not "a settlement
     * was attempted".</p>
     *
     * @param reallyPaid whether the frozen price was really deducted from this actor before this call
     * @return true only when this call closed the settlement <em>and</em> the price really was paid
     */
    public boolean commit(boolean reallyPaid) {
        if (closed) return false;
        closed = true;
        committed = reallyPaid;
        return committed;
    }

    /** Whether the price was really deducted; a cast that never paid it is never committed. */
    public boolean committed() { return committed; }

    /** Whether the one settlement is closed, whether or not it was paid. */
    public boolean closed() { return closed; }

    /** Give this cast up: every authority bound to it refuses from now on. */
    public void end() { ended = true; }

    public boolean names(UUID actor, UUID target) {
        return actor != null && target != null && actor.equals(actorId) && target.equals(targetId);
    }
}
