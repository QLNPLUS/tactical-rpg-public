package com.tactical.neoforge.battle;

import com.tactical.neoforge.Tactical;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.monster.Evoker;
import net.minecraft.world.entity.projectile.EvokerFangs;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * The narrow bridge to the fang spell goal an Evoker <em>really</em> has installed, plus the receipt for what one
 * driven goal tick produced.
 *
 * <p>{@code Evoker.registerGoals} creates one {@code EvokerAttackSpellGoal} and adds it to the goal selector. That
 * object is the creature's own fang spell: its {@code start()} sets the warmup and the spell-casting pose, its
 * {@code tick()} counts the warmup down and calls {@code performSpellCasting}, and {@code createSpellEntity} scans
 * the real ground under each candidate point and places a real {@code EvokerFangs} with {@code addFreshEntity}.
 * Nothing of that is re-implemented here.</p>
 *
 * <p>What this bridge does is exactly what vanilla's selector would otherwise do - drive that one goal's
 * {@code start()}, {@code tick()} and {@code stop()} for a body this encounter holds - plus two receipts vanilla
 * does not need: every candidate the cast really tried to place, and every fang the world really registered. It
 * deliberately does not tick the selector, does not add or remove a goal, does not open {@code NoAI} or
 * {@code customServerAiStep}, and never writes a damage number.</p>
 *
 * <p><b>Identity is binding, not advice.</b> The scope names the exact body <em>and</em> the exact goal object: every
 * placement and every placement event of the drive is reported only by that goal object of that body, so a
 * synchronous callback belonging to another goal of the same evoker - or to any other evoker - never fills this
 * receipt. A scope is never nested: a drive re-entered from a listener, or another encounter's cast started inside
 * one, answers {@link Outcome#REENTERED} instead of adding to a receipt that is already being written.</p>
 *
 * <p><b>A failed batch is not a partial success.</b> A native throw, a re-entry, or the actor losing its eligibility
 * inside the placement callback makes the whole release uncommittable: the receipt says so, and the controller
 * withdraws every authority of the batch, removes the fangs it never committed and charges nothing. Only an
 * ordinary release whose individual candidates were refused by the admission question still settles once by
 * accepted count.</p>
 */
public final class EvokerFangsBridge {

    /** What became of one driven native goal tick. */
    public enum Outcome {
        /** The goal charged and produced nothing yet. */
        CHARGING,
        /** The one native release really ran; candidates may be settled by accepted count. */
        RELEASED,
        /** The native goal threw; nothing of this batch may be committed. */
        FAILED,
        /** The actor lost its eligibility inside the native placement callback; nothing may be committed. */
        ABORTED,
        /** A drive was already open on this thread; this cast is never started on a borrowed receipt. */
        REENTERED,
        /** The captured goal is no longer the object installed in that body's selector. */
        NOT_INSTALLED
    }

    /** What one driven native goal tick really did. */
    public record Receipt(Outcome outcome, int offered, int accepted) {
        /** A tick the encounter could not drive at all. */
        public static Receipt idle(Outcome outcome) { return new Receipt(outcome, 0, 0); }

        /** True when this release may be settled by accepted count. */
        public boolean settled() { return outcome == Outcome.RELEASED; }
    }

    /**
     * The encounter's own admission question for one candidate fang.
     *
     * <p>Two separate answers on purpose: {@code admit} is asked <em>before</em> the entity may join the world (a
     * refused candidate must not be placed at all), and {@code accepted} is the acknowledgement that the world
     * really registered it, so only a real entity ever enters the encounter's accounting.</p>
     */
    public interface FangSink {
        /** Whether this cast would own that exact fang, judged from its real position and its real owner. */
        boolean admit(EvokerFangs fang);

        /**
         * That exact fang really joined the world.
         *
         * @return whether the encounter still kept it; false when the cast (or the whole encounter) ended inside
         *         this very native callback, in which case the entity was made harmless and removed on the spot
         *         instead of being appended to a batch that no longer owns anything
         */
        boolean accepted(EvokerFangs fang);

        /**
         * Whether the chunk column the native position scan is about to read is loaded.
         *
         * <p>The question is asked at the live candidate's own {@code x}/{@code z}, before the scan reads a single
         * block, so vanilla never loads or generates terrain far from the battlefield - and it is asked again at the
         * release, because a column can change its state during a charge.</p>
         */
        default boolean columnLoaded(double x, double z, double lowest, double highest) { return true; }

        /**
         * The native call refused this candidate, so nothing entered the world.
         *
         * <p>Asked right after a placement reports false: a candidate the encounter had already bound an authority
         * to must be dropped again, and ordinary refusals are never counted as accepted.</p>
         */
        default void refused(EvokerFangs fang) { }

        /**
         * Whether this cast can no longer be settled as a whole.
         *
         * <p>Asked after every admission and after every real placement: the native callback is the one moment the
         * actor can die, leave the encounter or lose its side, and a cast whose caster is gone half way through the
         * batch must be abandoned instead of being charged for the fangs that were already placed.</p>
         */
        default boolean aborted() { return false; }
    }

    /** The live native drive whose result is being awaited, one per thread. */
    private static final ThreadLocal<Attempt> CURRENT = new ThreadLocal<>();

    private static final class Attempt {
        final Evoker evoker;
        final Goal goal;
        final LivingEntity target;
        final FangSink sink;
        boolean cast;
        int offered;
        int accepted;
        /** Whether the candidate this drive is inside of may still announce its own placement. */
        boolean placementAnnounced = true;
        boolean failed;
        boolean aborted;
        boolean closed;

        private Attempt(Evoker evoker, Goal goal, LivingEntity target, FangSink sink) {
            this.evoker = evoker;
            this.goal = goal;
            this.target = target;
            this.sink = sink;
        }
    }

    private EvokerFangsBridge() { }

    /**
     * The native fang goal that exact body really has installed right now, or null.
     *
     * <p>The object is captured where vanilla creates it - inside the goal's own constructor - and this answer also
     * proves it is still the object in that body's own selector. A goal that was removed, replaced by a freshly
     * constructed one, or never created at all answers null.</p>
     */
    public static Goal installedGoal(Evoker evoker) {
        if (evoker == null || !(evoker instanceof TacticalEvokerAccess access)) return null;
        Goal goal = access.tactical$fangGoal();
        if (goal == null || !access.tactical$fangGoalInstalled()) return null;
        return goal;
    }

    /** Whether that exact goal object is still the one installed in that body's own selector. */
    public static boolean stillInstalled(Evoker evoker, Goal goal) {
        return evoker != null && goal != null && installedGoal(evoker) == goal;
    }

    /**
     * How far that goal's own warmup has advanced, read from the object itself.
     *
     * <p>Vanilla's {@code attackWarmupDelay} is the whole native charge arithmetic, so a proof that the goal really
     * charged is a proof that this counter really counted down.</p>
     */
    public static int spellWarmup(Evoker evoker) {
        if (!(evoker instanceof TacticalEvokerAccess access)) return Integer.MIN_VALUE;
        return access.tactical$fangGoal() instanceof SpellUseGoalAccess counters
                ? counters.tactical$warmupDelay() : Integer.MIN_VALUE;
    }

    /**
     * Point that body at this exact opponent and start its own goal: the warmup, the pose and the native "next
     * attack" stamp are all vanilla's.
     *
     * @return true when the body really holds that target afterwards, the goal is still installed and it was started
     */
    public static boolean start(Evoker evoker, Goal goal, LivingEntity target) {
        Objects.requireNonNull(evoker, "cast actor");
        Objects.requireNonNull(target, "cast target");
        if (!stillInstalled(evoker, goal)) return false;
        evoker.setTarget(target);
        // A target change is an event: a listener may cancel it or name another body. Starting the goal on a target
        // the body does not really hold would charge for a spell aimed at somebody else.
        if (evoker.getTarget() != target) return false;
        goal.start();
        // A start callback may itself change the target or the selector; the launch only counts if the same object
        // is still installed and still pointed at this opponent.
        return stillInstalled(evoker, goal) && evoker.getTarget() == target;
    }

    /**
     * Advance that goal by exactly one vanilla goal tick and report what it really produced.
     *
     * <p>The caller decides the cadence: a reduced-cadence goal is only ticked by the native selector on the ticks
     * where {@code (tickCount + id)} is even, and the encounter reproduces exactly that. A goal that is no longer
     * installed is never ticked at all, so a replaced object cannot cast on this turn's behalf, and a drive that
     * would nest inside another drive is refused rather than merged into the receipt being written.</p>
     *
     * <p>The scope is opened before the call and closed in a {@code finally}. A native throw is reported as
     * {@link Outcome#FAILED} - never as an ordinary release - so the controller can withdraw the batch instead of
     * charging for part of it; whatever really joined the world before the throw is still named in the receipt so
     * the controller can find and remove exactly those entities.</p>
     */
    public static Receipt tick(Evoker evoker, Goal goal, LivingEntity target, FangSink sink) {
        Objects.requireNonNull(evoker, "cast actor");
        Objects.requireNonNull(target, "cast target");
        Objects.requireNonNull(sink, "fang sink");
        if (!stillInstalled(evoker, goal)) return Receipt.idle(Outcome.NOT_INSTALLED);
        Attempt running = CURRENT.get();
        if (running != null && !running.closed) {
            // One scope per thread. A nested drive is never started on this cast's behalf and never adds to this
            // receipt: the exact goal object of the exact body that is already in scope keeps it.
            return Receipt.idle(Outcome.REENTERED);
        }
        Attempt attempt = new Attempt(evoker, goal, target, sink);
        CURRENT.set(attempt);
        try {
            goal.tick();
        } catch (RuntimeException failure) {
            // The goal throws only out of its own casting branch (a native callback or one of its listeners). That
            // branch is not a normal release: the batch is uncommittable, and the controller must give up the cast,
            // withdraw the authority of everything it already placed and charge nothing.
            attempt.failed = true;
            attempt.cast = true;
            Tactical.LOGGER.error("[Tactical] native evoker fang cast failed for {} at {} (offered={}, accepted={})",
                    evoker.getUUID(), evoker.position(), attempt.offered, attempt.accepted, failure);
        } finally {
            attempt.closed = true;
            CURRENT.remove();
        }
        Outcome outcome = attempt.failed ? Outcome.FAILED
                : attempt.aborted ? Outcome.ABORTED
                : attempt.cast ? Outcome.RELEASED
                : Outcome.CHARGING;
        return new Receipt(outcome, attempt.offered, attempt.accepted);
    }

    /**
     * Let the native goal end that body's spell, exactly as the selector would.
     *
     * <p>Called on the exact object this action launched, never on a look-alike looked up later.</p>
     */
    public static void stop(Evoker evoker, Goal goal) {
        if (goal == null) return;
        goal.stop();
    }

    /**
     * The one fang placement of this driven cast, asked before the entity may join the world.
     *
     * @param goal the exact goal object that is running this placement; a report from any other object is passed
     *             straight through to vanilla and never counted here
     * @return the native result, or false when the encounter refused the candidate and nothing was placed
     */
    public static boolean admit(Goal goal, Entity entity, BooleanSupplier nativeAdd) {
        Attempt attempt = CURRENT.get();
        if (attempt == null || attempt.closed || attempt.goal != goal) return nativeAdd.getAsBoolean();
        if (!(entity instanceof EvokerFangs fang) || fang.getOwner() != attempt.evoker) {
            attempt.placementAnnounced = true;
            return nativeAdd.getAsBoolean();
        }
        attempt.cast = true;
        attempt.offered++;
        if (attempt.aborted || !attempt.sink.admit(fang)) {
            // A refused candidate never enters the world: no entity, no independent placement event.
            attempt.placementAnnounced = false;
            if (attempt.sink.aborted()) attempt.aborted = true;
            return false;
        }
        boolean added = nativeAdd.getAsBoolean();
        attempt.placementAnnounced = added;
        if (!added) attempt.sink.refused(fang);
        if (added) {
            // The listener this native call ran may itself have ended this cast or the whole encounter before the
            // world returned, so the acknowledgement decides what the receipt may count.
            if (attempt.sink.accepted(fang)) attempt.accepted++;
        }
        if (attempt.sink.aborted()) attempt.aborted = true;
        return added;
    }

    /**
     * Whether this cast may really let vanilla scan that candidate column, asked at the candidate's own coordinates.
     *
     * <p>Called from the very head of the goal's own {@code createSpellEntity}, with the exact {@code x}/{@code z}
     * the native code is about to read: nothing is predicted from a guessed radius, and an unloaded column is
     * refused before a single block resolves. The call also proves the release: the native casting branch really
     * ran, even when every candidate of it is refused - which is exactly a zero-cost release.</p>
     *
     * @return false when the encounter refuses that column, in which case the native scan must not run at all
     */
    public static boolean candidateAllowed(Goal goal, double x, double z, double lowest, double highest) {
        Attempt attempt = CURRENT.get();
        if (attempt == null || attempt.closed || attempt.goal != goal) return true;
        attempt.cast = true;
        return attempt.sink.columnLoaded(x, z, lowest, highest);
    }

    /**
     * Whether the placement event that follows this candidate's own placement may be announced.
     *
     * <p>A candidate the encounter refused never exists, so vanilla's separate {@code ENTITY_PLACE} event for it
     * must not be emitted either - a controlled cast that owns nothing leaves no trace of its own.</p>
     */
    public static boolean placementIsAnnounced(Goal goal) {
        Attempt attempt = CURRENT.get();
        if (attempt == null || attempt.closed || attempt.goal != goal) return true;
        return attempt.placementAnnounced;
    }

    /**
     * Drive the spell-casting pose this encounter borrowed, one server tick.
     *
     * <p>Vanilla counts this down inside {@code SpellcasterIllager.customServerAiStep}, which a {@code NoAI} battle
     * never runs. The encounter therefore owns the countdown, and clears the synched spell id when it reaches zero
     * exactly as vanilla's own casting goal does - so a released or cancelled cast never leaves an arms-raised pose
     * behind on a body that is no longer casting.</p>
     */
    public static void tickCastingPose(Evoker evoker) {
        if (evoker == null || !(evoker instanceof TacticalSpellcasterAccess caster)) return;
        int ticks = caster.tactical$spellCastingTicks();
        if (ticks <= 0) {
            if (caster.tactical$castingSpell()) caster.tactical$clearSpellPose();
            return;
        }
        caster.tactical$spellCastingTicks(ticks - 1);
        if (ticks - 1 <= 0) caster.tactical$clearSpellPose();
    }

    /**
     * Give the borrowed spell state back exactly as a body that never cast would hold it.
     *
     * <p>Used at admission (a wild caster may be admitted mid-spell) and at every exit: the pose is cleared and
     * the goal's own warmup counter is returned to zero, so no animation from before the fight keeps running on
     * somebody else's turn. Vanilla's own "next attack" stamp is pushed to that body's current {@code tickCount}
     * instead of to a value this mod invented, so a released caster is a plain vanilla caster again.</p>
     */
    public static void clearCastState(Evoker evoker) {
        if (evoker == null) return;
        if (evoker instanceof TacticalSpellcasterAccess caster) caster.tactical$clearSpellPose();
        if (evoker instanceof TacticalEvokerAccess access
                && access.tactical$fangGoal() instanceof SpellUseGoalAccess counters) {
            counters.tactical$resetCounters(0, evoker.tickCount);
        }
    }

    /**
     * End the borrowed gesture without touching vanilla's own "next attack" stamp.
     *
     * <p>This is the shape a cast that already released leaves behind: the pose is over and the warmup counter is
     * zero, but the 100 tick native interval the launch stamped stays exactly where vanilla put it.</p>
     */
    public static void clearSpellPose(Evoker evoker) {
        if (evoker == null) return;
        if (evoker instanceof TacticalSpellcasterAccess caster) caster.tactical$clearSpellPose();
        if (evoker instanceof TacticalEvokerAccess access
                && access.tactical$fangGoal() instanceof SpellUseGoalAccess counters) {
            counters.tactical$resetCounters(0, counters.tactical$nextAttackTick());
        }
    }

    /** Whether one of this mod's casts is being driven right now, for diagnostics only. */
    public static boolean inScope() {
        Attempt attempt = CURRENT.get();
        return attempt != null && !attempt.closed;
    }
}
