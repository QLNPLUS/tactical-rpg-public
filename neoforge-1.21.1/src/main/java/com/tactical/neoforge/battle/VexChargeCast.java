package com.tactical.neoforge.battle;

import com.tactical.core.combat.BattleRules;

import java.util.Objects;
import java.util.UUID;

/**
 * One vex charge's bounded stage arithmetic: the take-off, the one price it owes, the one native contact and the
 * abnormal ceiling.
 *
 * <p>Vanilla's {@code Vex$VexChargeAttackGoal} is free and randomly scheduled, and its own flight has no ceiling:
 * the goal keeps re-aiming at the opponent's eyes for as long as its target lives. An encounter spends one main
 * action on it instead, so the two facts that have to be decidable without a world are the price and its one
 * take-off: the <em>first legal real displacement</em> inside a server frame commits the frozen price once, and an
 * interruption later in the same flight never refunds it - while a charge refused before it left its own feet owes
 * nothing. The ceiling is above every ordinary flight, so it can never cut a real charge short.</p>
 *
 * <p>This class owns no world and no entity: it is the arithmetic only, so the timeline is decidable in a pure test
 * while the server stays the single commit point for the price and for the damage.</p>
 */
public final class VexChargeCast {

    /** The native band a charge is chosen in, in blocks of real feet distance. */
    public static final double MIN_RANGE = BattleRules.VEX_CHARGE_MIN_RANGE;

    /** The native band a charge is chosen in, in blocks of real feet distance. */
    public static final double MAX_RANGE = BattleRules.VEX_CHARGE_MAX_RANGE;

    /** The longest one charge may hold an own turn, whatever the native goal does. */
    public static final int MAX_TICKS = BattleRules.VEX_CHARGE_MAX_TICKS;

    private final UUID actorId;
    private final UUID targetId;
    private final long epoch;
    private final int price;
    private final int startTick;
    private int takeoffTick = -1;
    private boolean paid;
    private boolean closed;
    private boolean ended;
    private boolean hurtAttempted;
    private boolean hurtLanded;

    public VexChargeCast(UUID actorId, UUID targetId, long epoch, int price, int startTick) {
        this.actorId = Objects.requireNonNull(actorId, "actor id");
        this.targetId = Objects.requireNonNull(targetId, "target id");
        if (price <= 0) throw new IllegalArgumentException("A charge must have a positive frozen price");
        this.epoch = epoch;
        this.price = price;
        this.startTick = startTick;
    }

    public UUID actorId() { return actorId; }

    public UUID targetId() { return targetId; }

    /** The turn epoch this charge was planned in; a charge never survives into another own turn. */
    public long epoch() { return epoch; }

    /** The price frozen before the goal was started; never re-quoted and never charged twice. */
    public int price() { return price; }

    public int startTick() { return startTick; }

    /** True while this charge may still move and hurt; cleared the moment the encounter gives it up. */
    public boolean active() { return !ended; }

    /** True once the body really left its own feet inside one of this charge's frames. */
    public boolean tookOff() { return takeoffTick >= 0; }

    /** The server tick the first legal real displacement happened on, or -1 before it. */
    public int takeoffTick() { return takeoffTick; }

    /**
     * Record the one take-off.
     *
     * @return true when this call is the take-off, false when the body had already left the ground
     */
    public boolean takeoff(int now) {
        if (takeoffTick >= 0) return false;
        takeoffTick = now;
        return true;
    }

    /** The ceiling, counted from the launch: a charge still running here is not advancing. */
    public int deadlineTick() { return startTick + MAX_TICKS; }

    /** Whether this charge has been flying longer than any real one may hold a turn. */
    public boolean expired(int now) { return now >= deadlineTick(); }

    /**
     * Close the one resource commit.
     *
     * <p>The price belongs to the take-off, not to a frame: a charge that really left the ground owes it exactly
     * once, whatever happens later in the flight - and a charge that never left owes nothing. This is also the one
     * place the settlement is closed, so a charge can never be settled twice, and {@link #paid()} means "the price
     * was really deducted" and not "a settlement was attempted".</p>
     *
     * @param reallyPaid whether the frozen price was really deducted from this actor before this call
     * @return true only when this call closed the settlement <em>and</em> the price really was paid
     */
    public boolean commit(boolean reallyPaid) {
        if (closed) return false;
        closed = true;
        paid = reallyPaid;
        return paid;
    }

    /** Whether the price was really deducted; a charge that never paid it is never a paid flight. */
    public boolean paid() { return paid; }

    /** Whether the one settlement is closed, whether or not it was paid. */
    public boolean closed() { return closed; }

    /** Record the one native contact attempt and its own return value. */
    public void contact(boolean landed) {
        if (hurtAttempted) return;
        hurtAttempted = true;
        hurtLanded = landed;
    }

    /** Whether the native contact branch ran at all. */
    public boolean hurtAttempted() { return hurtAttempted; }

    /** Whether that native call really returned true. */
    public boolean hurtLanded() { return hurtLanded; }

    /** Give this charge up: every authority bound to it refuses from now on. */
    public void end() { ended = true; }

    public boolean names(UUID actor, UUID target) {
        return actor != null && target != null && actor.equals(actorId) && target.equals(targetId);
    }
}
