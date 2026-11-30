package com.tactical.neoforge.battle;

import com.tactical.neoforge.Tactical;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.monster.Evoker;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.PlayerTeam;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The narrow bridge to the summon spell goal an Evoker <em>really</em> has installed, plus the receipts for what one
 * driven goal tick produced.
 *
 * <p>{@code Evoker.registerGoals} creates one {@code EvokerSummonSpellGoal} and adds it to the goal selector. That
 * object is the creature's own vex summon: its {@code start()} sets the warmup and the spell-casting pose, its
 * {@code tick()} counts the warmup down and calls {@code performSpellCasting}, and that method computes three real
 * birth-block positions, creates a real {@code Vex} from the vanilla entity type, moves it to its own point, runs
 * {@code finalizeSpawn} with {@code MOB_SUMMONED}, sets the owner, the bound origin and the native limited life, joins
 * it to the caster's scoreboard team, adds it to the world and announces the placement. Nothing of that is
 * re-implemented here.</p>
 *
 * <p>What this bridge does is exactly what vanilla's selector would otherwise do - drive that one goal's
 * {@code start()}, {@code tick()} and {@code stop()} for a body this encounter holds - plus the receipts vanilla does
 * not need: the exact candidate the release is about to read, the exact child it really created, the exact child the
 * world really registered together with its real birth box, the team entry vanilla wrote for it, and the placement
 * event it wanted to announce. It deliberately does not tick the selector, does not add or remove a goal, does not
 * open {@code NoAI} or {@code customServerAiStep}, and never invents a birth point, a difficulty or a lifetime.</p>
 *
 * <p><b>Identity is binding, not advice.</b> The scope names the exact body <em>and</em> the exact goal object: every
 * candidate, every created child, every team entry and every placement event of the drive is reported only by that
 * goal object of that body, so a synchronous callback belonging to another goal of the same evoker - or to another
 * evoker - never fills this receipt. Inside the scope not one child may join the world through a path this drive does
 * not own: a placement whose entity does not read back as the exact child of the exact candidate this release just
 * created is refused instead of let in unmarked, and only a child that is neither riding nor carrying passengers is
 * placed through the narrow add at all. A scope is never nested: a drive re-entered from a listener answers
 * {@link Outcome#REENTERED} instead of adding to a receipt that is already being written.</p>
 *
 * <p><b>A failed batch is not a partial success.</b> A native throw, a re-entry, or the actor losing its eligibility
 * inside the release makes the whole batch uncommittable: the receipt says so, and the controller withdraws every
 * mark of the batch, removes the children it never committed and charges nothing. Only an ordinary release whose
 * individual children were refused by the admission question still settles once by accepted count.</p>
 *
 * <p><b>No trace before the money.</b> A refused candidate never emits vanilla's {@code ENTITY_PLACE}, and a child
 * that did join only has its placement announced once the batch it belongs to was really registered in the roster and
 * really paid for - the call is captured here with its own arguments and replayed from the settlement, so an
 * abandoned batch leaves the world exactly as it found it. The per-child latch that carries this is cleared at the
 * start of every controlled placement and consumed by the capture, so one iteration's event can never be attributed
 * to a later child.</p>
 */
public final class EvokerSummonBridge {

    /** What became of one driven native goal tick. */
    public enum Outcome {
        /** The goal charged and produced nothing yet. */
        CHARGING,
        /** The one native release really ran; children may be settled by accepted count. */
        RELEASED,
        /** The native goal threw; nothing of this batch may be committed. */
        FAILED,
        /** The actor lost its eligibility inside the native release; nothing may be committed. */
        ABORTED,
        /** A drive was already open on this thread; this summon is never started on a borrowed receipt. */
        REENTERED,
        /** The captured goal is no longer the object installed in that body's selector. */
        NOT_INSTALLED
    }

    /**
     * One placement event the native body really wanted to announce, kept until its child is really committed.
     *
     * <p>The arguments are vanilla's own: the same {@code Holder<GameEvent>}, the same {@code BlockPos} and the same
     * {@code GameEvent.Context} that the release passed. Only the exact child this receipt names may replay it.</p>
     */
    public record Placement(Holder<GameEvent> event, BlockPos position, GameEvent.Context context, UUID childId) { }

    /** What one driven native goal tick really did. */
    public record Receipt(Outcome outcome, int offered, int accepted, List<Placement> placements) {
        public Receipt {
            placements = placements == null ? List.of() : List.copyOf(placements);
        }

        /** A tick the encounter could not drive at all. */
        public static Receipt idle(Outcome outcome) { return new Receipt(outcome, 0, 0, List.of()); }

        /** True when this release may be settled by accepted count. */
        public boolean settled() { return outcome == Outcome.RELEASED; }
    }

    /**
     * The encounter's own admission questions for one native birth.
     *
     * <p>Three separate answers on purpose: {@code candidateAllowed} is asked <em>before</em> anything is created,
     * so a refused candidate reads no block, spawns no difficulty and creates no entity; {@code admit} is asked
     * <em>before</em> the child may join the world (a refused child must not be placed at all); and
     * {@code accepted} is the acknowledgement that the world really registered that exact object, so only a real
     * body ever enters the encounter's roster and its accounting.</p>
     */
    public interface SummonSink {
        /**
         * Whether this release may really read that candidate's own column and zone.
         *
         * <p>Asked with the live {@code BlockPos} the native release computed for this one iteration, before the
         * entity is created, so an unloaded column or a point outside this battlefield leaves no entity, no
         * difficulty roll and no placement event behind - vanilla's own "no candidate" branch is what the native
         * code takes instead.</p>
         */
        default boolean candidateAllowed(BlockPos candidate) { return true; }

        /**
         * That exact child was really created by the native spell, at that candidate point, and is not yet in the
         * world.
         *
         * <p>This is where the encounter marks the body it is about to place, so a child that joins and is then
         * abandoned can still be found and removed.</p>
         */
        default void created(Vex vex, BlockPos candidate) { }

        /** Whether this exact child would be owned by the cast, judged from its real position and its real box. */
        boolean admit(Vex vex);

        /**
         * That exact child really joined the world and still holds the birth this release gave it.
         *
         * @return whether the encounter still kept it; false when the cast (or the whole encounter) ended inside
         *         this very native callback, in which case the entity was made harmless and removed on the spot
         *         instead of being appended to a batch that no longer owns anything
         */
        boolean accepted(Vex vex);

        /** The real body box of that child at its birth point still fits this battlefield's rules after the join. */
        boolean birthBoxHolds(Vex vex);

        /**
         * The child this release produced did not enter, or did not stay in, the world.
         *
         * <p>Asked right after a refusal: the encounter drops that exact object from its own bookkeeping, and the
         * marking that keeps it battle-transient stays on the instance until it is really gone - a failed removal
         * must never hand a still-existing body back to vanilla's saving rules.</p>
         */
        default void refused(Vex vex) { }

        /**
         * The native scoreboard team write for that exact child changed its membership from {@code previous}
         * (which may be null) to {@code assigned}.
         *
         * <p>A batch that is abandoned must give this one membership back: a birth the encounter never committed
         * may not leave a team entry behind for a body that no longer exists.</p>
         */
        default void teamJoined(Vex vex, PlayerTeam assigned, PlayerTeam previous) { }

        /**
         * Whether this cast can no longer be settled as a whole.
         *
         * <p>Asked after every child: the native callback is the one moment the actor can die, leave the encounter
         * or lose its side, and a summon whose caster is gone half way through the batch must be abandoned instead
         * of being charged for the children that were already admitted.</p>
         */
        default boolean aborted() { return false; }
    }

    /** The live native drive whose result is being awaited, one per thread. */
    private static final ThreadLocal<Attempt> CURRENT = new ThreadLocal<>();

    private static final class Attempt {
        final Evoker evoker;
        final Goal goal;
        final LivingEntity target;
        final SummonSink sink;
        /** The candidate the native release computed for the iteration it is about to create for. */
        BlockPos pendingCandidate;
        /** The candidate the child now being placed was created for, and the child itself. */
        BlockPos candidate;
        Vex current;
        /** The exact membership vanilla wrote for the child being placed, and the one it replaced. */
        PlayerTeam currentTeam;
        PlayerTeam currentPreviousTeam;
        /** The child this drive placed last, whether the encounter kept it, and what it wrote for it. */
        Vex lastChild;
        boolean lastAccepted;
        PlayerTeam lastTeam;
        PlayerTeam lastPreviousTeam;
        boolean cast;
        int offered;
        int accepted;
        final List<Placement> placements = new ArrayList<>();
        boolean failed;
        boolean aborted;
        boolean closed;

        private Attempt(Evoker evoker, Goal goal, LivingEntity target, SummonSink sink) {
            this.evoker = evoker;
            this.goal = goal;
            this.target = target;
            this.sink = sink;
        }
    }

    private EvokerSummonBridge() { }

    /** The drive open on this thread for that exact goal object, or null. */
    private static Attempt live(Goal goal) {
        Attempt attempt = CURRENT.get();
        if (attempt == null || attempt.closed || attempt.goal != goal) return null;
        return attempt;
    }

    /**
     * The native summon goal that exact body really has installed right now, or null.
     *
     * <p>The object is captured where vanilla creates it - inside the goal's own constructor - and this answer also
     * proves it is still the object in that body's own selector. A goal that was removed, replaced by a freshly
     * constructed one, or never created at all answers null.</p>
     */
    public static Goal installedGoal(Evoker evoker) {
        if (evoker == null || !(evoker instanceof TacticalEvokerAccess access)) return null;
        Goal goal = access.tactical$summonGoal();
        if (goal == null || !access.tactical$summonGoalInstalled()) return null;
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
        return access.tactical$summonGoal() instanceof SpellUseGoalAccess counters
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
     * installed is never ticked at all, and a drive that would nest inside another drive is refused rather than
     * merged into the receipt being written.</p>
     *
     * <p>The scope is opened before the call and closed in a {@code finally}. A native throw is reported as
     * {@link Outcome#FAILED} - never as an ordinary release - so the controller can withdraw the batch instead of
     * charging for part of it; whatever really joined the world before the throw is still named in the receipt so
     * the controller can find and remove exactly those entities.</p>
     */
    public static Receipt tick(Evoker evoker, Goal goal, LivingEntity target, SummonSink sink) {
        Objects.requireNonNull(evoker, "cast actor");
        Objects.requireNonNull(target, "cast target");
        Objects.requireNonNull(sink, "summon sink");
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
            // withdraw every mark and charge nothing.
            attempt.failed = true;
            attempt.cast = true;
            Tactical.LOGGER.error("[Tactical] native evoker summon failed for {} at {} (offered={}, accepted={})",
                    evoker.getUUID(), evoker.position(), attempt.offered, attempt.accepted, failure);
        } finally {
            attempt.closed = true;
            CURRENT.remove();
        }
        Outcome outcome = attempt.failed ? Outcome.FAILED
                : attempt.aborted ? Outcome.ABORTED
                : attempt.cast ? Outcome.RELEASED
                : Outcome.CHARGING;
        return new Receipt(outcome, attempt.offered, attempt.accepted,
                attempt.failed || attempt.aborted ? List.of() : attempt.placements);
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
     * The candidate the native release just computed for the child it is about to create.
     *
     * <p>Called from the goal's own {@code performSpellCasting}, right where vanilla builds the birth point from the
     * caster's block position and its own random offsets. That point is the only place the live candidate exists
     * before anything is created, so it is read here and handed to the next question.</p>
     */
    public static void candidateAt(Goal goal, BlockPos candidate) {
        Attempt attempt = live(goal);
        if (attempt == null || candidate == null) return;
        attempt.pendingCandidate = candidate;
    }

    /**
     * Whether this release may really create a child for the candidate it just computed.
     *
     * <p>Asked at the vanilla {@code EntityType.create} call itself, before one block of that column is read: a
     * refused answer makes the native call produce nothing, so vanilla takes its own "no child" branch and the whole
     * rest of that iteration - the move, the difficulty, the owner, the lifetime, the team entry, the placement - is
     * skipped exactly as vanilla skips a null entity.</p>
     *
     * @return false when the encounter refuses this candidate - and also when this drive no longer knows which
     *         candidate it is creating for, because a child nobody could prove must never be let into the world
     */
    public static boolean mayCreate(Goal goal) {
        Attempt attempt = live(goal);
        if (attempt == null) return true;
        BlockPos candidate = attempt.pendingCandidate;
        attempt.pendingCandidate = null;
        attempt.candidate = candidate;
        // From here the native release really ran, whatever its candidates decide.
        attempt.cast = true;
        if (candidate == null) return false;
        return attempt.sink.candidateAllowed(candidate);
    }

    /** That exact child was really created by the native spell for this drive's current candidate. */
    public static void created(Goal goal, Vex vex) {
        Attempt attempt = live(goal);
        if (attempt == null || vex == null) return;
        attempt.offered++;
        attempt.current = vex;
        attempt.currentTeam = null;
        attempt.currentPreviousTeam = null;
        attempt.sink.created(vex, attempt.candidate);
    }

    /**
     * Report vanilla's own scoreboard team write for the child this drive is placing.
     *
     * <p>Called from the wrapper's {@code finally} with the membership read <em>before</em> and <em>after</em> the
     * native call, because the native write can change the roster and then throw: a boolean that never returned would
     * otherwise hide the one entry an abandoned batch has to give back. Only a real change of that exact child's own
     * membership is recorded, and the team it replaced is remembered so the give-back restores what vanilla found.</p>
     */
    public static void teamEntry(Goal goal, ServerScoreboard scoreboard, String name, PlayerTeam before,
                                 PlayerTeam after, boolean added) {
        Attempt attempt = live(goal);
        if (attempt == null || attempt.current == null || scoreboard == null || name == null) return;
        if (!name.equals(attempt.current.getScoreboardName())) return;
        if (after == null || after == before) return;
        attempt.currentTeam = after;
        attempt.currentPreviousTeam = before;
        attempt.sink.teamJoined(attempt.current, after, before);
    }

    /**
     * The one real placement of this drive's current child.
     *
     * <p>Asked before the entity may join the world, so a refused child leaves no entity and no placement event
     * behind. Inside the driven scope the encounter places the child itself with the narrow {@code addFreshEntity} of
     * this very server level, and proves the join by that call's own boolean, the world's readback of that same
     * object as still present and not removed, the real body box of the child at its birth point, and the fact that
     * the narrow add took a body with no passengers and no vehicle. Outside the scope the native call runs untouched,
     * so a wild evoker's summon is exactly vanilla's. A placement whose entity is not the exact child of the exact
     * candidate this release just created is refused rather than let into the world unmarked - an entity this drive
     * cannot account for must not exist.</p>
     */
    public static void place(Goal goal, ServerLevel level, Entity entity, Runnable nativePlace) {
        Attempt attempt = live(goal);
        if (attempt == null) {
            nativePlace.run();
            return;
        }
        // Every controlled placement starts from a clean latch: the child of the previous iteration may never be
        // credited with this one's event, so a refusal here cannot replay somebody else's placement at commit time.
        attempt.lastChild = null;
        attempt.lastAccepted = false;
        attempt.lastTeam = null;
        attempt.lastPreviousTeam = null;
        if (level == null || !(entity instanceof Vex vex) || attempt.current != vex || attempt.candidate == null) {
            // Inside this exact goal's scope every placement is the release's own child. Anything else cannot be
            // attributed to this cast, so it is refused: an unmarked vex entering here would belong to nobody.
            Tactical.LOGGER.warn("[Tactical] refused an unattributable summon placement of {} for {}",
                    entity == null ? "nothing" : entity.getType().toShortString(), attempt.evoker.getUUID());
            if (entity instanceof Vex stray) attempt.sink.refused(stray);
            return;
        }
        Vex child = vex;
        BlockPos candidate = attempt.candidate;
        attempt.current = null;
        attempt.candidate = null;
        PlayerTeam assigned = attempt.currentTeam;
        PlayerTeam previous = attempt.currentPreviousTeam;
        attempt.currentTeam = null;
        attempt.currentPreviousTeam = null;
        // The narrow add carries one body and its own passengers only; a candidate that is riding something or
        // carrying a passenger of its own is never placed through it.
        boolean narrow = child.getVehicle() == null && child.getPassengers().isEmpty();
        if (attempt.aborted || !narrow || !attempt.sink.admit(child)) {
            // A refused child never enters the world: the team entry the native body just wrote is given back and
            // nothing is counted.
            if (attempt.sink.aborted()) attempt.aborted = true;
            giveBackTeamEntry(level, child, assigned, previous);
            attempt.sink.refused(child);
            return;
        }
        // The exact native start vanilla's own moveTo wrote, proved before the world may take this child and again
        // after it returned: the feet point is the block's bottom centre, and a body the native code moved elsewhere is
        // not the birth this release decided.
        Vec3 birth = candidate.getBottomCenter();
        if (!child.position().equals(birth)) {
            giveBackTeamEntry(level, child, assigned, previous);
            Tactical.LOGGER.error("[Tactical] a summon candidate of {} was not at its native birth point ({} vs {})",
                    attempt.evoker.getUUID(), child.position(), birth);
            attempt.sink.refused(child);
            return;
        }
        boolean added = level.addFreshEntity(child);
        boolean joined = added && level.getEntity(child.getUUID()) == child && !child.isRemoved()
                && child.position().equals(birth)
                && child.getVehicle() == null && child.getPassengers().isEmpty()
                && attempt.sink.birthBoxHolds(child);
        if (!joined) {
            giveBackTeamEntry(level, child, assigned, previous);
            attempt.sink.refused(child);
            if (attempt.sink.aborted()) attempt.aborted = true;
            return;
        }
        attempt.lastChild = child;
        // The listener this native call ran may itself have ended this cast or the whole encounter before the world
        // returned, so the acknowledgement decides what the receipt may count.
        attempt.lastAccepted = attempt.sink.accepted(child);
        if (attempt.lastAccepted) {
            attempt.accepted++;
            attempt.lastTeam = assigned;
            attempt.lastPreviousTeam = previous;
        } else {
            // The encounter did not keep this child after all: the membership vanilla wrote for it goes back with it.
            giveBackTeamEntry(level, child, assigned, previous);
        }
        if (attempt.sink.aborted()) attempt.aborted = true;
    }

    /**
     * Capture vanilla's placement event for the child this drive just placed, instead of emitting it now.
     *
     * <p>A child the encounter refused never exists, so its event is dropped; a child that did join has its event
     * arguments kept and replayed by {@link #announcePlacements} only after the batch was really registered and paid
     * for. The latch is consumed here whether or not it qualified, so exactly one event is ever kept for exactly one
     * accepted child. Outside the scope the native call runs untouched.</p>
     */
    public static void recordPlacement(Goal goal, Holder<GameEvent> event, BlockPos position,
                                       GameEvent.Context context, Runnable nativeEvent) {
        Attempt attempt = live(goal);
        if (attempt == null) {
            nativeEvent.run();
            return;
        }
        boolean accepted = attempt.lastAccepted;
        Vex child = attempt.lastChild;
        attempt.lastChild = null;
        attempt.lastAccepted = false;
        attempt.lastTeam = null;
        attempt.lastPreviousTeam = null;
        if (!accepted || child == null) return;
        attempt.placements.add(new Placement(event, position, context, child.getUUID()));
    }

    /**
     * Replay the placement events of exactly the children this batch really committed, once each.
     *
     * <p>Called from the one settlement, after the children are in the roster and the price was really deducted. A
     * child of this release that was refused, abandoned or rolled back is never named by {@code committed}, so no
     * event is ever replayed for a birth the encounter does not own.</p>
     */
    public static void announcePlacements(ServerLevel level, Receipt receipt, Predicate<UUID> committed) {
        if (level == null || receipt == null) return;
        for (Placement placement : receipt.placements()) {
            if (placement.childId() == null || !committed.test(placement.childId())) continue;
            try {
                // Vanilla's own signature: the event, its own block position and its own context.
                level.gameEvent(placement.event(), placement.position(), placement.context());
            } catch (RuntimeException failure) {
                Tactical.LOGGER.error("[Tactical] could not announce the placement of a committed summon {}",
                        placement.childId(), failure);
            }
        }
    }

    /**
     * Give back one native team entry this abandoned batch wrote, and nothing else.
     *
     * <p>Only the membership this exact release really wrote is touched: if the current team of that name is no
     * longer the one this cast joined it to, somebody else changed it afterwards and this encounter leaves it alone.
     * Where the child had a membership before the native write, that one is restored; where it had none, the entry is
     * removed - which is exactly the state vanilla's own release started from.</p>
     */
    public static void giveBackTeamEntry(ServerLevel level, Vex vex, PlayerTeam assignedTeam, PlayerTeam previousTeam) {
        if (level == null || vex == null || assignedTeam == null) return;
        try {
            String name = vex.getScoreboardName();
            if (level.getScoreboard().getPlayersTeam(name) != assignedTeam) return;
            if (previousTeam != null) {
                level.getScoreboard().addPlayerToTeam(name, previousTeam);
            } else {
                level.getScoreboard().removePlayerFromTeam(name, assignedTeam);
            }
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] could not give back the team entry of a summon {}", vex.getUUID(), failure);
        }
    }

    /**
     * Drive the spell-casting pose this encounter borrowed, one server tick.
     *
     * <p>Vanilla counts this down inside {@code SpellcasterIllager.customServerAiStep}, which a {@code NoAI} battle
     * never runs. The encounter therefore owns the countdown, and clears the synched spell id when it reaches zero
     * exactly as vanilla's own casting goal does - so a released or cancelled summon never leaves an arms-raised
     * pose behind on a body that is no longer casting.</p>
     */
    public static void tickCastingPose(Evoker evoker) {
        EvokerFangsBridge.tickCastingPose(evoker);
    }

    /**
     * End the borrowed gesture without touching vanilla's own "next attack" stamp.
     *
     * <p>This is the shape a cast that already released leaves behind: the pose is over and the warmup counter is
     * zero, but the 340 tick native interval the launch stamped stays exactly where vanilla put it.</p>
     */
    public static void clearSpellPose(Evoker evoker) {
        if (evoker == null) return;
        if (evoker instanceof TacticalSpellcasterAccess caster) caster.tactical$clearSpellPose();
        if (evoker instanceof TacticalEvokerAccess access
                && access.tactical$summonGoal() instanceof SpellUseGoalAccess counters) {
            counters.tactical$resetCounters(0, counters.tactical$nextAttackTick());
        }
    }

    /**
     * Give the borrowed summon state back exactly as a body that never cast would hold it.
     *
     * <p>Used at admission (a wild caster may be admitted mid-spell) and at every exit that ends the encounter's
     * control: the pose is cleared and the goal's own warmup counter is returned to zero, so no animation from
     * before the fight keeps running on somebody else's turn. Vanilla's own "next attack" stamp is pushed to that
     * body's current {@code tickCount} instead of to a value this mod invented.</p>
     */
    public static void clearCastState(Evoker evoker) {
        if (evoker == null) return;
        if (evoker instanceof TacticalSpellcasterAccess caster) caster.tactical$clearSpellPose();
        if (evoker instanceof TacticalEvokerAccess access
                && access.tactical$summonGoal() instanceof SpellUseGoalAccess counters) {
            counters.tactical$resetCounters(0, evoker.tickCount);
        }
    }

    /** Whether one of this mod's summon casts is being driven right now, for diagnostics only. */
    public static boolean inScope() {
        Attempt attempt = CURRENT.get();
        return attempt != null && !attempt.closed;
    }
}
