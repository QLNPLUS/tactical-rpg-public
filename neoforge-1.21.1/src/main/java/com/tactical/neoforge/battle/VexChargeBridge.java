package com.tactical.neoforge.battle;

import com.tactical.neoforge.Tactical;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.phys.Vec3;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * The narrow door between this encounter and one vex's own native charge frame.
 *
 * <p>Vanilla's charge is three private objects working together: {@code VexChargeAttackGoal} aims at the opponent's
 * eyes and, on a real body-box intersection, calls {@code doHurtTarget}; {@code Vex.VexMoveControl} accelerates the
 * body toward that point and turns it; and {@code LivingEntity.travel} carries the velocity into
 * {@code Vex.move}. A battle holds its units under {@code NoAI}, which is exactly the state in which
 * {@code Mob.aiStep} never runs, so none of those three moves or aims by itself and the encounter owns the frame.</p>
 *
 * <p>What this bridge provides is that one frame, in vanilla's own effective order - the slide controller chooses and
 * accelerates, the body travels under vanilla's own friction and {@code Vex.move}, and only then does the goal look at
 * where the body really is - plus the receipts a turn-based encounter needs: whether the body really left its feet,
 * whether the requested sweep was refused, whether the native contact branch ran and what it returned. It never
 * writes a damage number, never invents a destination and never ticks the selector.</p>
 *
 * <p><b>One body, one frame.</b> Identity is binding: the seam is opened for the exact body and the exact goal object,
 * every hook answers only for that pair, and a frame can never nest. Outside an open frame the two hooks are transparent,
 * so an ordinary vex in an ordinary world moves and hurts exactly as vanilla does.</p>
 */
public final class VexChargeBridge {

    /** What a call into one driven frame came to. */
    public enum Outcome {
        /** The frame really ran. */
        FRAME,
        /** The native frame threw; the charge must be abandoned. */
        FAILED,
        /** The captured goal is no longer the object installed in that body's selector. */
        NOT_INSTALLED,
        /** A frame was already open on this thread. */
        REENTERED
    }

    /**
     * What one driven frame of that body really did, including the native velocity it produced.
     *
     * <p>That velocity is vanilla's own post-friction output of this one {@code travel}. It is kept in the receipt
     * instead of on the entity, because outside a driven frame this body must carry no velocity of its own: the
     * encounter holds the only command state, and the next frame is the one place it is injected back.</p>
     */
    public record Frame(Outcome outcome, boolean moved, boolean refused, boolean hurtAttempted, boolean hurtLanded,
                        Vec3 velocity) {
        public static Frame idle(Outcome outcome) { return new Frame(outcome, false, false, false, false, Vec3.ZERO); }
    }

    /**
     * The encounter's own questions about one frame of that body.
     *
     * <p>Asked before vanilla's own move (whether the real swept body may pass), after a real displacement (which is
     * this charge's take-off when it is the first), before the native contact (whether that exact body may be hurt
     * right now) and after it (what the native call really returned).</p>
     */
    public interface ChargeSink {
        /**
         * Whether the real body may pass from those feet to those feet.
         *
         * <p>Asked at the native move itself, before one block of that swept path is touched, so a refused segment
         * leaves the body exactly where it is - no clipped position, no partial step.</p>
         */
        boolean segmentAllowed(Vec3 from, Vec3 to);

        /** That native displacement really happened. The first one of this charge is its take-off. */
        void displaced(Vec3 from, Vec3 to);

        /**
         * Whether that exact body may be hurt by this frame's native contact.
         *
         * <p>Asked immediately before vanilla's own {@code doHurtTarget}: the answer decides whether the native call
         * runs at all, and never rewrites what it does.</p>
         */
        boolean mayHurt(LivingEntity victim);

        /** The native contact call returned this value. */
        void hurt(boolean landed);
    }

    /** The one frame currently being driven on this thread. */
    private static final ThreadLocal<Attempt> CURRENT = new ThreadLocal<>();
    private static int CONTACT_ATTEMPTS;

    private static final class Attempt {
        final Vex vex;
        final Goal goal;
        final ChargeSink sink;
        boolean moved;
        boolean refused;
        boolean hurtAttempted;
        boolean hurtLanded;
        boolean hurtClosed;
        /** The one native move this frame's own travel may consume; later moves are somebody else's context. */
        boolean moveConsumed;
        /** True only while this frame's own native travel is running, so no other context is ever intercepted. */
        boolean travelOpen;
        boolean closed;

        private Attempt(Vex vex, Goal goal, ChargeSink sink) {
            this.vex = vex;
            this.goal = goal;
            this.sink = sink;
        }
    }

    private VexChargeBridge() { }

    /**
     * The native charge goal that exact body really has installed right now, or null.
     *
     * <p>The object is captured where vanilla creates it - inside the goal's own constructor - and this answer also
     * proves it is still the object in that body's own selector. A goal that was removed, replaced by a freshly
     * constructed one, or never created at all answers null.</p>
     */
    public static Goal installedGoal(Vex vex) {
        if (vex == null || !(vex instanceof TacticalVexAccess access)) return null;
        Goal goal = access.tactical$chargeGoal();
        if (goal == null || !access.tactical$chargeGoalInstalled()) return null;
        return goal;
    }

    /** Whether that exact goal object is still the one installed in that body's own selector. */
    public static boolean stillInstalled(Vex vex, Goal goal) {
        return vex != null && goal != null && installedGoal(vex) == goal;
    }

    /**
     * Point that body at this exact opponent and start its own charge goal.
     *
     * <p>The target is set through the native setter and re-read afterwards, because a target change is an event and a
     * listener may cancel it; the charge pose, the native sound and the wanted eye point are all vanilla's.</p>
     *
     * @return true when the body really holds that target afterwards, the goal is still installed and it was started
     */
    public static boolean start(Vex vex, Goal goal, LivingEntity target) {
        Objects.requireNonNull(vex, "charge actor");
        Objects.requireNonNull(target, "charge target");
        if (!stillInstalled(vex, goal)) return false;
        vex.setTarget(target);
        if (vex.getTarget() != target) return false;
        goal.start();
        return stillInstalled(vex, goal) && vex.getTarget() == target;
    }

    /** Let the native goal end that body's charge exactly as the selector would. */
    public static void stop(Vex vex, Goal goal) {
        if (goal == null) return;
        goal.stop();
    }

    /**
     * Give the slide controller and the body back to a stationary, command-free state.
     *
     * <p>Vanilla has no public way to clear a {@code MoveControl}'s operation, but a wanted position at the body's
     * own feet really produces the native {@code WAIT} branch: the source of that order is asked to stop where it
     * is, and the velocity it accumulated over the flight is cleared here, so nothing of this charge can push the
     * body on a later tick.</p>
     */
    public static void releaseMovement(Vex vex) {
        if (vex == null) return;
        try {
            vex.getMoveControl().setWantedPosition(vex.getX(), vex.getY(), vex.getZ(), 0.0D);
            vex.getMoveControl().tick();
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] could not release the slide controller of {}", vex.getUUID(), failure);
        } finally {
            try {
                vex.setDeltaMovement(Vec3.ZERO);
            } catch (RuntimeException failure) {
                Tactical.LOGGER.error("[Tactical] could not clear the velocity of {}", vex.getUUID(), failure);
            }
        }
    }

    /**
     * Drive exactly one vanilla server frame of that body and report what it really did.
     *
     * <p>The order is the one a vanilla mob's own update produces: the slide controller chooses the wanted point and
     * accelerates, the body travels under vanilla's own gravity flag, friction and {@code move}, and only then does
     * the goal look at where the body really is - which is what makes the native body-box intersection decide a
     * contact the same way it does in an ordinary world. Under {@code NoAI} nothing else may move that body, so
     * this frame is the single displacement path per server tick.</p>
     */
    public static Frame frame(Vex vex, Goal goal, Vec3 carriedVelocity, ChargeSink sink) {
        Objects.requireNonNull(vex, "charge actor");
        Objects.requireNonNull(sink, "charge sink");
        if (!stillInstalled(vex, goal)) return Frame.idle(Outcome.NOT_INSTALLED);
        Attempt running = CURRENT.get();
        if (running != null && !running.closed) return Frame.idle(Outcome.REENTERED);
        Attempt attempt = new Attempt(vex, goal, sink);
        CURRENT.set(attempt);
        boolean previousNoPhysics = vex.noPhysics;
        Vec3 nativeVelocity = Vec3.ZERO;
        Outcome outcome = Outcome.FRAME;
        try {
            // The velocity this flight produced last frame is injected back here, at the one place that owns it.
            vex.setDeltaMovement(carriedVelocity == null ? Vec3.ZERO : carriedVelocity);
            // The native slide controller: it aims at whatever the last goal tick asked for, accelerates and turns
            // the body, all of it vanilla's own arithmetic.
            vex.getMoveControl().tick();
            // Vanilla's own vex tick runs its body with collision skipped; the same flag is used here so the native
            // travel really is the same travel, and this encounter's own sweep proof is the only gate on the way.
            // The travel window is the only context whose native move this bridge may validate: a listener or
            // another controller moving the same body in the same tick is never intercepted.
            vex.noPhysics = true;
            attempt.travelOpen = true;
            try {
                vex.travel(Vec3.ZERO);
                // The native post-friction output of this one travel, taken before anything else can write it.
                nativeVelocity = vex.getDeltaMovement();
            } finally {
                attempt.travelOpen = false;
                vex.noPhysics = previousNoPhysics;
            }
            // Only now does the goal look at the body: the wanted point for the next frame and the native contact
            // check both read the position this frame really produced.
            goal.tick();
        } catch (RuntimeException failure) {
            outcome = Outcome.FAILED;
            Tactical.LOGGER.error("[Tactical] native vex charge frame failed for {} at {}", vex.getUUID(),
                    vex.position(), failure);
        } finally {
            attempt.travelOpen = false;
            attempt.closed = true;
            CURRENT.remove();
            try {
                // Outside a driven frame this body carries no velocity of its own, whatever the frame came to: the
                // one place the native output is kept is the receipt, and the next frame injects it back.
                vex.setDeltaMovement(Vec3.ZERO);
            } catch (RuntimeException ignored) {
                // A velocity write on a body that is already gone harms nobody.
            }
        }
        return new Frame(outcome, attempt.moved, attempt.refused, attempt.hurtAttempted, attempt.hurtLanded,
                outcome == Outcome.FRAME ? nativeVelocity : Vec3.ZERO);
    }

    /**
     * One native move of a driven body, asked before it may happen.
     *
     * <p>Called from that body's own {@code move} override, at the exact {@code super.move} call. Inside a frame the
     * requested sweep is offered to the encounter first; a refused sweep runs no native move at all, so the body
     * stays exactly where it is instead of being clipped into a wall. Outside a frame the native call runs untouched.
     * </p>
     */
    public static void move(Goal goal, Vex vex, net.minecraft.world.entity.MoverType type, Vec3 delta,
                             Runnable nativeMove) {
        Attempt attempt = CURRENT.get();
        if (attempt == null || attempt.closed || attempt.vex != vex || attempt.goal != goal
                || !attempt.travelOpen || attempt.moveConsumed
                || type != net.minecraft.world.entity.MoverType.SELF || delta == null) {
            nativeMove.run();
            return;
        }
        // The one native move this frame's own travel may consume; anything after it belongs to another context
        // that this charge does not own.
        attempt.moveConsumed = true;
        Vec3 from = vex.position();
        if (delta.lengthSqr() <= 1.0E-12D) {
            nativeMove.run();
            return;
        }
        Vec3 to = from.add(delta);
        if (!attempt.sink.segmentAllowed(from, to)) {
            attempt.refused = true;
            return;
        }
        nativeMove.run();
        Vec3 landed = vex.position();
        if (landed.distanceToSqr(from) > 1.0E-12D) {
            attempt.moved = true;
            attempt.sink.displaced(from, landed);
        }
    }

    /**
     * The one native contact of a driven body, asked before it may hurt anybody.
     *
     * <p>Inside a frame the encounter answers first, and only an answer that names that exact opponent lets vanilla's
     * own {@code doHurtTarget} run; its return value is recorded as it is. One charge may hand the native damage
     * exactly once, so a second contact branch inside the same charge is refused here rather than passed through.
     * Outside a frame the native call runs untouched.</p>
     */
    public static boolean hurt(Goal goal, Vex vex, LivingEntity victim, BooleanSupplier nativeHurt) {
        Attempt attempt = CURRENT.get();
        if (attempt == null || attempt.closed || attempt.vex != vex || attempt.goal != goal) {
            return nativeHurt.getAsBoolean();
        }
        if (attempt.hurtClosed) return false;
        // The one permission of this charge is consumed before any question is asked: a damage listener that
        // re-enters this same frame can never use the same contact allowance twice.
        attempt.hurtClosed = true;
        attempt.hurtAttempted = true;
        CONTACT_ATTEMPTS++;
        if (victim == null || !attempt.sink.mayHurt(victim)) return false;
        boolean landed = nativeHurt.getAsBoolean();
        attempt.hurtLanded = landed;
        attempt.sink.hurt(landed);
        return landed;
    }

    /**
     * Whether this exact body's own frame is being driven right now.
     *
     * <p>The only question {@code Vex}'s own contact/control seam asks: vanilla's {@code travel} refuses to move a
     * body that is not locally controlled, and a battle holds its units under {@code NoAI}, so that door is opened
     * for this one body and this one frame and nothing else.</p>
     */
    public static boolean controlsFrame(Vex vex) {
        Attempt attempt = CURRENT.get();
        // Only the native travel window: the slide controller, the goal and every listener keep vanilla's own
        // answer, so nothing else in this tick believes this body is locally controlled.
        return attempt != null && !attempt.closed && attempt.travelOpen && attempt.vex == vex;
    }

    /** Whether one of this mod's charge frames is being driven right now, for diagnostics only. */
    /** Every native contact a driven frame has ever offered, whatever came of it: the fixture's own record. */
    public static int contactAttempts() {
        return CONTACT_ATTEMPTS;
    }

    public static boolean inScope() {
        Attempt attempt = CURRENT.get();
        return attempt != null && !attempt.closed;
    }
}
