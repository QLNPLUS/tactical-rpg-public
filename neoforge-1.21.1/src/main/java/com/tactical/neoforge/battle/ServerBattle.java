package com.tactical.neoforge.battle;

import com.tactical.core.combat.ApCalculator;
import com.tactical.core.combat.BattlePhase;
import com.tactical.core.combat.BattleRules;
import com.tactical.core.combat.CombatantSnapshot;
import com.tactical.core.combat.Team;
import com.tactical.core.combat.TurnScheduler;
import com.tactical.core.grid.GridMovementRules;
import com.tactical.core.grid.GridNavigator;
import com.tactical.core.grid.GridWorld;
import com.tactical.core.grid.MovementRoutes;
import com.tactical.core.grid.DropTrajectory;
import com.tactical.core.zone.BattleZone;
import com.tactical.neoforge.battle.multi.ActionStamp;
import com.tactical.neoforge.battle.multi.BattleEligibility;
import com.tactical.neoforge.battle.multi.BattleRelationPolicy;
import com.tactical.neoforge.battle.multi.BattleSession;
import com.tactical.neoforge.battle.multi.PlayerParticipant;
import com.tactical.neoforge.battle.multi.SessionIndex;
import com.tactical.neoforge.api.companion.CompanionAbility;
import com.tactical.neoforge.api.companion.CompanionAdapter;
import com.tactical.neoforge.battle.terrain.TerrainFall;
import com.tactical.neoforge.network.MoveChoiceOfferPacket;
import com.tactical.neoforge.registry.companion.CompanionRegistry;
import com.tactical.neoforge.battle.ai.*;
import com.tactical.core.combat.ProjectileAim;
import com.tactical.core.combat.RangedWeapon;
import com.tactical.core.combat.ThrowProfile;
import com.tactical.core.combat.MotionRules;
import com.tactical.core.combat.BreezeRules;
import com.tactical.core.grid.GridPos;
import com.tactical.neoforge.Tactical;
import com.tactical.neoforge.TacticalConfig;
import com.tactical.neoforge.skill.TacticalSkills;
import com.tactical.neoforge.skill.SkillAvailability;
import com.tactical.neoforge.skill.SkillText;
import com.tactical.neoforge.skill.SkillTarget;
import com.tactical.neoforge.network.BattleStatePacket;
import com.tactical.neoforge.network.PlayerStepPacket;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.game.ClientboundContainerClosePacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.Difficulty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.EnderMan;
import net.minecraft.world.entity.monster.Slime;
import net.minecraft.world.entity.monster.Spider;
import net.minecraft.world.entity.monster.Vindicator;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.projectile.ThrownPotion;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.neoforge.common.CommonHooks;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * One turn-based encounter. Server-authoritative: the client only sends intents
 * and renders the snapshot.
 *
 * <p>Multiplayer scope A: still one encounter for the whole server, but every real
 * player keeps its own {@link PlayerParticipant}. The shared ATB queue, enemy roster,
 * zone and log are common; AP, MP, cooldowns, escalation, defence, occupancy and
 * movement animation are per player. Nothing here reads a global "owner" player for
 * authority: intents are resolved from the real connection identity plus an
 * {@link ActionStamp} bound to this session and this turn generation.</p>
 */
public final class ServerBattle {

    public static final int ZONE_RADIUS = BattleRules.ZONE_RADIUS;
    public static final int ZONE_HEIGHT = BattleRules.ZONE_HEIGHT;
    public static final int PARTICIPANT_CAP = BattleRules.PARTICIPANT_CAP;

    private static final int PLAYER_STEP_TICKS = 3;
    /**
     * How far the feet of a newly committed controlled frame may sit from the feet the owning client was last
     * given before that frame costs a corrected position, as a squared distance (one thousandth of a block).
     * A held tick that is already there is an animation update, never a correction.
     */
    private static final double CLIENT_FEET_ALIGNED = 1.0E-6D;
    /**
     * Vanilla's own near gate for the ordinary guardian, in blocks: {@code GuardianAttackGoal} keeps firing only
     * while the target is strictly further than three blocks away, which is the squared distance 9.
     */
    private static final double MIN_FIRE_DISTANCE = Math.sqrt(GuardianMovement.NATIVE_NEAR_GATE_SQR);
    private static final int ENEMY_STEP_TICKS = 3;
    private static final int AI_TURN_DELAY = 6;
    /** The shared no-shield guard price, in AP. One constant for every defending actor. */
    private static final int DEFEND_COST = 25;
    /** Guard multipliers by holder: a shield narrows the hit, a plain stance halves it. */
    private static final double DEFEND_SHIELD_FACTOR = 0.3D;
    private static final double DEFEND_STANCE_FACTOR = 0.5D;
    private static final ResourceLocation REACH_MODIFIER =
            ResourceLocation.fromNamespaceAndPath(Tactical.MOD_ID, "battle_reach");

    /** One live player member: connection identity plus its own resource block. */
    private static final class PlayerMember {
        final ServerPlayer entity;
        final PlayerParticipant state;
        ItemStack lastSyncedWeapon = ItemStack.EMPTY;
        /**
         * The exact feet last handed to this member's own client, or {@code null} when the client is following a
         * trajectory of its own. It exists so one committed frame costs exactly one corrected position instead of
         * a correction on every aligned tick - the client half of the repair owns the physics, so a body that is
         * already there must not be re-corrected.
         */
        Vec3 clientFeet;

        PlayerMember(ServerPlayer entity, PlayerParticipant state) {
            this.entity = entity;
            this.state = state;
            state.entityId(entity.getId());
        }
        UUID id() { return entity.getUUID(); }
        String name() { return entity.getGameProfile().getName(); }
    }

    private final ServerLevel level;
    private final ServerPlayer creator;
    private final GridPos center;
    private final LevelGridWorld world;
    private final GridNavigator navigator;
    private final BattleProjectiles projectiles;
    private final BattleJournal journal;
    private final BattleAiSession ai;
    private final BattleSession session;
    private final Map<UUID, PlayerMember> members = new LinkedHashMap<>();
    private BattleRelationPolicy relations = BattleRelationPolicy.pve();
    private BattleZone zone;
    /**
     * The one blaze salvo this encounter is currently driving, or null.
     *
     * <p>Only the actor whose own turn is running can own it, so a single field is the whole state: the stage
     * arithmetic and its hard deadline live in {@link BlazeVolley}, and every exit path (actor gone, target
     * gone, deadline, encounter end) clears it here.</p>
     */
    private BlazeVolley blazeVolley;
    /**
     * The one guardian beam this encounter is currently driving, or null.
     *
     * <p>Only the actor whose own turn is running can own it, so a single field is the whole state: the frozen price,
     * the native charge length and the hard deadline live in {@link GuardianBeam}, the real charge itself lives in
     * that body's own {@code GuardianAttackGoal}, and every exit path (actor or target gone, water or sight lost,
     * deadline, encounter end, release, death scan) clears it here.</p>
     */
    private GuardianBeam guardianBeam;
    /** Fixture-only diagnostic: how many beams really reached a settlement, so a double hand-back is visible. */
    private int guardianBeamSettlements;
    /**
     * The exact body, goal object and opponent this running beam was launched for.
     *
     * <p>Held as objects, not as ids: every driven tick has to prove the same three things are still true, and a
     * look-alike goal, a replaced one or a retargeted body must stop the beam instead of being driven further.</p>
     */
    private BeamBinding beamBinding;

    private record BeamBinding(net.minecraft.world.entity.monster.Guardian actor,
                                net.minecraft.world.entity.ai.goal.Goal goal,
                                LivingEntity target) { }
    /** Fixture-only diagnostic: how often a native beam stop really threw after its charge was committed. */
    private int guardianBeamStopFailures;
    /**
     * The one native fang cast this encounter is currently driving, or null.
     *
     * <p>Only the actor whose own turn is running can own it, so a single field is the whole state: the frozen price,
     * the native warmup and the two deadlines live in {@link EvokerFangsCast}, the real charge itself lives in that
     * body's own {@code EvokerAttackSpellGoal}, and the fangs the release really placed live in {@link #evokerFangs}.
     * Every exit path (actor or target gone, deadline, failed batch, encounter end, release, death scan) clears it
     * here.</p>
     */
    private EvokerFangsCast evokerCast;
    /**
     * The exact body, goal object and opponent this running cast was launched for.
     *
     * <p>Held as objects, not as ids: every driven tick has to prove the same three things are still true, and a
     * look-alike goal, a replaced one or a retargeted body must stop the cast instead of being driven further.</p>
     */
    private EvokerCastBinding evokerBinding;
    /**
     * The exact fangs this cast's release really placed, in the order the world registered them.
     *
     * <p>Identity, never an entity id: two fangs sharing an id in different ticks are not the same fang. Only a
     * fang in this list may hurt anybody, and every exit removes exactly these entities.</p>
     */
    private final List<net.minecraft.world.entity.projectile.EvokerFangs> evokerFangs = new ArrayList<>();
    /**
     * The exact candidates this cast has just bound an authority to and is still inside the native placement of.
     *
     * <p>NeoForge's {@code ServerLevel.addEntity} registers the entity <em>before</em> it runs
     * {@code onAddedToLevel}, so a listener throwing there leaves a real fang in the world whose call never returned.
     * The candidate is therefore kept here from the moment its authority is bound until the world confirms it, and
     * every failure path withdraws those authorities first and removes those entities second - so no unconfirmed
     * fang is ever left able to hurt anybody.</p>
     */
    private final List<net.minecraft.world.entity.projectile.EvokerFangs> evokerPendingFangs = new ArrayList<>();
    /**
     * True while this cast's frozen launch request is waiting for the selector's own full-update tick.
     *
     * <p>Vanilla starts a goal inside {@code Mob.serverAiStep}'s selector pass and ticks its first frame in that same
     * pass. An AI decision is not that pass, so nothing is started here: the request waits for the next tick where
     * {@code (tickCount + id)} is even, is re-proved there, and is then started and ticked once in that very tick -
     * which is what makes start-to-release exactly the native twenty server ticks instead of nineteen.</p>
     */
    private boolean evokerPendingStart;

    private record EvokerCastBinding(net.minecraft.world.entity.monster.Evoker actor,
                                     net.minecraft.world.entity.ai.goal.Goal goal,
                                     LivingEntity target,
                                     LivingEntity previousTarget) { }

    // ------------------------------------------------------------------
    // evoker summon: the same body's other native spell, one batch of children
    // ------------------------------------------------------------------

    /**
     * The one native vex summon this encounter is currently driving, or null.
     *
     * <p>Both of that body's spells share one busy door: no evoker may charge a summon while a fang cast runs and no
     * evoker may charge fangs while a summon runs, because both are the same gesture, the same warmup arithmetic and
     * the same {@code spellCastingTickCount} pose. The frozen price, the epoch and the one settlement live in
     * {@link EvokerSummonCast}; the children the release really produced are held in the three lists below.</p>
     */
    private EvokerSummonCast evokerSummonCast;
    /**
     * The exact body, goal object and opponent this running summon was launched for.
     *
     * <p>Held as objects, not as ids: every driven tick has to prove the same three things are still true, and a
     * look-alike goal, a replaced one or a retargeted body must stop the summon instead of being driven further.</p>
     */
    private EvokerCastBinding evokerSummonBinding;
    /**
     * The exact children this summon's release really registered as roster units, in the order they joined.
     *
     * <p>Identity, never an entity id: two children sharing an id in different ticks are not the same body. Every
     * exit of an uncommitted batch removes exactly these roster entries and these entities.</p>
     */
    private final List<net.minecraft.world.entity.monster.Vex> evokerSummons = new ArrayList<>();
    /**
     * The roster entries those children were admitted as, kept beside the entities so a rollback can give each unit
     * back exactly what the ordinary admission transaction lent it.
     */
    private final List<EnemyState> evokerSummonUnits = new ArrayList<>();
    /**
     * The exact candidates this summon has marked and is still inside the native placement of.
     *
     * <p>NeoForge's own join can be cancelled and a listener may throw, so the candidate exists in the world for a
     * moment before its acknowledgement returns. Everything here is withdrawn and removed by the same failure path,
     * and nothing in it is ever counted as accepted.</p>
     */
    private final List<net.minecraft.world.entity.monster.Vex> evokerSummonPending = new ArrayList<>();
    /**
     * The scoreboard membership vanilla really wrote for each pending child, so an abandoned batch gives back exactly
     * that entry and restores exactly the membership it replaced.
     */
    private final Map<net.minecraft.world.entity.monster.Vex, net.minecraft.world.scores.PlayerTeam[]> evokerSummonTeams
            = new java.util.IdentityHashMap<>();
    /**
     * True while this summon's frozen launch request is waiting for the selector's own full-update tick, exactly as
     * the fang cast's own request does.
     */
    private boolean evokerSummonPendingStart;
    /**
     * The exact native birth point each pending candidate was created for, kept until that child is placed.
     *
     * <p>Identity-keyed, never id-keyed: the point is the proof that this body was born exactly where vanilla decided,
     * and a replaced entry must not be trusted for another child.</p>
     */
    private final Map<net.minecraft.world.entity.monster.Vex, Vec3> summonBirths = new java.util.IdentityHashMap<>();
    /**
     * True once a candidate of this batch could not be given this encounter's exact mark.
     *
     * <p>A body nobody could prove is never placed, and because the batch itself can no longer be proved as a whole
     * it is abandoned instead of being partly committed.</p>
     */
    private boolean summonMarkFailed;
    /**
     * Every living child this encounter really summoned and committed, for the end-of-encounter cleanup.
     *
     * <p>A committed child is a roster unit of its own and outlives its caster; what it does not outlive is this
     * encounter. Only the exact instances this encounter marked are ever listed here, so a wild vex that wandered into
     * the fight is never touched.</p>
     */
    private final List<net.minecraft.world.entity.monster.Vex> summonedVexes = new ArrayList<>();

    // ------------------------------------------------------------------
    // vex charge: one native flight, driven frame by frame
    // ------------------------------------------------------------------

    /**
     * The one native vex charge this encounter is currently flying, or null.
     *
     * <p>Only the actor whose own turn is running can own it, so a single field is the whole state: the frozen price,
     * the epoch and the one take-off live in {@link VexChargeCast}, the flight itself is that body's own
     * {@code VexChargeAttackGoal} and its own slide controller, and the authoritative feet are kept beside them.</p>
     */
    private VexChargeCast vexCharge;
    /**
     * The exact body, goal object and opponent this running charge was launched for.
     *
     * <p>Held as objects, not as ids: every driven frame has to prove the same three things are still true, and a
     * look-alike goal, a replaced one or a retargeted body must stop the charge instead of being flown further.</p>
     */
    private VexChargeBinding vexChargeBinding;
    /**
     * The last feet of this flight that were proved exclusive of every other body.
     *
     * <p>A charge is allowed to enter its locked opponent's box for the one native contact, and after that contact the
     * body converges back to exactly this point: the last place the whole body was really alone.</p>
     */
    private Vec3 vexChargeLastLegalFeet;
    /**
     * The native velocity the last frame really produced, injected back only by the next frame of this same charge.
     *
     * <p>It lives here and not on the body: outside a driven frame the vex carries no velocity of its own, and the
     * encounter keeps the only command state one flight is allowed to have.</p>
     */
    private Vec3 vexChargeVelocity = Vec3.ZERO;

    private record VexChargeBinding(net.minecraft.world.entity.monster.Vex actor,
                                    net.minecraft.world.entity.ai.goal.Goal goal,
                                    LivingEntity target,
                                    LivingEntity previousTarget,
                                    Vec3 startFeet) { }

    /** Fixture-only diagnostics: how often the spike decision was asked, and how often it let the reaction run. */
    private int thornsAsked;
    private int thornsAllowed;

    private final TurnScheduler queue = new TurnScheduler();
    // Includes both hostile and friendly mobs; side-sensitive rules must use hostileCount().
    private final Map<UUID, EnemyState> enemies = new LinkedHashMap<>();
    private final List<Mob> bystanders = new ArrayList<>();
    /**
     * Companions that already left this encounter for a lifecycle reason. They are remembered so a
     * recruitment scan cannot silently bring the same unit back and hand it a fresh initial AP pool.
     */
    private final java.util.Set<UUID> departedCompanions = new java.util.LinkedHashSet<>();
    private int aggroPulse;
    /** Hostiles the roster cap refuses: evicted from the battlefield and held out while it stays full. */
    private final MobIsolation isolation = new MobIsolation();
    /**
     * The native split this encounter is still owed children by.
     *
     * <p>A dead size-4 body leaves the roster on the tick it dies, but vanilla only produces its children about
     * twenty death ticks later, outside this encounter's tick. Until that has really happened the encounter
     * owes a split: no victory, no deferred turn and no new order may be decided as if the battlefield were
     * empty.</p>
     */
    private final SlimeSplitLifecycle splits = new SlimeSplitLifecycle(this);
    private int ticks;

    private final int zoneHeight;
    private final int participantCap;
    private final int playerCapacity;
    private final int stepTicks;
    private int zoneRadius;

    private BattlePhase phase = BattlePhase.DEPLOYING;
    private int aiDelay;
    private boolean finished;
    private boolean ending;
    /** The coded reason this encounter ended with, when it ended through one of the enumerated paths. */
    private BattleText.End endCode;
    /**
     * A victory both barriers had to hold back.
     *
     * <p>An emptied roster is only an end once the owed split and the forced fall are both clear; until then the
     * decision is remembered instead of being re-derived from counters that a later tick may have changed.</p>
     */
    private boolean victoryDeferred;
    private int actionCount;
    private int stateRevision;
    private final Map<Integer,Float> lastHealth=new java.util.HashMap<>();
    private boolean awaitingShotResolution;
    private UUID pendingEnemyShot;
    private int shotRecoveryTicks;
    /**
     * The breeze whose own native charge timeline really ended while its shot was still in the air.
     *
     * <p>It names the unit the queue still owes one advance to, so the hand-back happens exactly once and only
     * after the shot that turn paid for has really resolved. {@code null} means no breeze is holding it.</p>
     */
    private UUID breezeHandBack;
    /**
     * The one self-drink this encounter is presenting right now, or null.
     *
     * <p>It is a bounded, vanilla-styled hold: the borrowed bottle in the hand, vanilla's own drinking flag and
     * a countdown, held for as many ticks as the potion's own use duration. The turn stays busy for exactly that
     * window and the dose is settled once, at the end of it - never per tick, and never a second time from
     * vanilla's own {@code aiStep}, which is skipped while this encounter controls her.</p>
     */
    private UUID pendingWitchDrink;
    private int pendingWitchDrinkTicks;
    private WitchBrew pendingWitchBrew;
    /** The stack the presentation borrowed from her hand; given back when the pose ends. */
    private ItemStack pendingWitchBorrowed = ItemStack.EMPTY;
    /** The exact bottle this presentation put in her hand, so only that slot is ever written back. */
    private ItemStack pendingWitchBottle = ItemStack.EMPTY;

    /**
     * The real feet each falling body of the slime family keeps, keyed by unit id.
     *
     * <p>The same idea as the spider slot: the cells a fall passes through are only half of the fact, and a
     * body dragged onto the centre of every cell would be put back inside the wall or the ceiling it just lost.
     * </p>
     */
    private final java.util.Map<UUID, Vec3> slimeFallFeet = new java.util.LinkedHashMap<>();
    /**
     * The real feet of a guardian this encounter had to let go of.
     *
     * <p>Kept separately from the slime slot on purpose: the two descents share the deadline, the damage and the
     * release, but a guardian is not a slime and its own bridge never snaps a fractional body onto a cell centre.
     * </p>
     */
    private final java.util.Map<UUID, Vec3> guardianFallFeet = new java.util.LinkedHashMap<>();

    private List<GridPos> enemyPath = List.of();
    private int enemyPathIndex;
    private boolean enemyMoving;
    private boolean enemyStepping;
    private GridPos enemyStepTarget;
    private Vec3 enemyStepFrom;
    private int enemyStepProgress;
    private int enemyDiveAttackIndex=-1;
    private boolean enemyDiveAttacked;
    private int enemyDiveReservedCost;

    public ServerBattle(ServerLevel level, ServerPlayer creator) {
        this.level = level;
        this.creator = creator;
        this.center = new GridPos(creator.getBlockX(), creator.getBlockY(), creator.getBlockZ());
        this.world = new LevelGridWorld(level);
        this.navigator = new GridNavigator(new GridWorld() {
            public GridPos standCell(int x,int z,int y) { return world.standCell(x,z,y); }
            public boolean isPassable(GridPos cell) { return zone.contains(cell); }
        });
        this.projectiles = new BattleProjectiles(level, creator);
        // A projectile this encounter fired may only land on a real opponent of this encounter. The guard is the
        // one place that happens before vanilla applies damage, enchantments and effects.
        this.projectiles.impactGuard(this::guardProjectileImpact);
        this.zoneRadius = intConfig(TacticalConfig.INSTANCE.zoneRadius, BattleRules.ZONE_RADIUS);
        this.zoneHeight = intConfig(TacticalConfig.INSTANCE.zoneHeight, BattleRules.ZONE_HEIGHT);
        this.participantCap = intConfig(TacticalConfig.INSTANCE.participantCap, BattleRules.PARTICIPANT_CAP);
        this.playerCapacity = intConfig(TacticalConfig.INSTANCE.maxBattlePlayers, 4);
        this.stepTicks = intConfig(TacticalConfig.INSTANCE.playerStepTicks, PLAYER_STEP_TICKS);
        String shape;
        try { shape=TacticalConfig.INSTANCE.zoneShape.get(); } catch(Exception ignored) { shape="tactical:cylinder"; }
        try { zone=BattleZones.create(shape,center,zoneRadius,zoneHeight); }
        catch(IllegalArgumentException exception) {
            Tactical.LOGGER.warn("Invalid battle zone factory {}; using cylinder",shape);
            zone=BattleZones.create("tactical:cylinder",center,zoneRadius,zoneHeight);
        }
        this.session = new BattleSession(playerCapacity);
        // The journal and the AI warnings speak with the encounter's own session id; a private id
        // would make legitimate packets look like another encounter's traffic on the client.
        this.journal = new BattleJournal(session.sessionId(), this::recipients);
        this.ai = new BattleAiSession(level, session.sessionId(), () -> !finished && !members.isEmpty(),
                this::broadcast);
    }

    private static int intConfig(net.neoforged.neoforge.common.ModConfigSpec.IntValue value, int fallback) {
        try {
            return value.get();
        } catch (Exception ignored) {
            return fallback;
        }
    }

    // ------------------------------------------------------------------
    // life cycle
    // ------------------------------------------------------------------

    public boolean start() {
        return start(false);
    }

    public boolean start(boolean force) {
        // Ownership is claimed before any entity is touched, so a refused start rolls back by
        // dropping this encounter from the registry alone - no mob keeps a changed AI state.
        if (!BattleManager.claimActor(this, creator.getUUID())) {
            return false;
        }
        Vec3 creatorOriginalPosition = creator.position();
        try {
            // Even the read-only cell query stays inside the transaction: any failure below must
            // leave this encounter with no claim, no unit, no roster and the founder at its spot.
            GridPos creatorCell = world.surfaceCell(creator.getBlockX(), creator.getBlockZ(), creator.getBlockY());
            if (creatorCell == null) {
                Tactical.LOGGER.warn("[Tactical] player has no standable cell");
                BattleManager.releaseActor(this, creator.getUUID());
                return false;
            }
            return deployEncounter(force, creatorCell);
        } catch (RuntimeException failure) {
            // Bounded transaction: everything this call acquired is given back, and nothing that
            // existed before it is touched.
            Tactical.LOGGER.error("[Tactical] battle start failed; rolling this encounter back", failure);
            rollbackStart(creatorOriginalPosition);
            return false;
        }
    }

    private boolean deployEncounter(boolean force, GridPos creatorCell) {
        AABB area = zoneBounds();

        List<Mob> candidates = level.getEntitiesOfClass(Mob.class, area,
                        mob -> mob.isAlive() && !mob.isRemoved() && isHostile(mob)
                                && zone.contains(cellOf(mob)) && (force || mob.getTarget() == creator))
                .stream()
                .sorted(Comparator.comparingDouble(mob -> mob.distanceToSqr(creator)))
                .toList();

        if (candidates.isEmpty()) {
            if (DeveloperTrace.enabled()) {
                Tactical.LOGGER.info("[Tactical] dev-trace deploy no candidates area={} creatorCell={}", area,
                        creatorCell);
            }
            return false;
        }

        for (Mob mob : candidates) {
            if(hostileCount()>=participantCap)break;
            // This family's body is not a cell: the candidate is proved as a whole loaded body inside the
            // battlefield before it is read or admitted, so a wide body is never taken and then found not to fit.
            var safe=deploymentPosition(mob,
                    pos->occupied(new GridPos(pos.getX(),pos.getY(),pos.getZ())),
                    pos->zone.contains(new GridPos(pos.getX(),pos.getY(),pos.getZ())),
                    feet->familyCandidateFits(mob, feet, zone::contains));
            if(safe.isEmpty()) {
                if (DeveloperTrace.enabled()) {
                    Tactical.LOGGER.info("[Tactical] dev-trace deploy no safe position for {} at {}", mob.getUUID(),
                            mob.position());
                }
                continue;
            }
            Vec3 position=safe.get();
            GridPos cell=new GridPos(net.minecraft.util.Mth.floor(position.x),net.minecraft.util.Mth.floor(position.y),net.minecraft.util.Mth.floor(position.z));
            EnemyState admitted = admit(mob, cell, position, BattleSide.HOSTILE);
            if (DeveloperTrace.enabled()) {
                Tactical.LOGGER.info("[Tactical] dev-trace deploy admit {} at {} result={} hostiles={}", mob.getUUID(),
                        cell, admitted != null, hostileCount());
            }
        }

        if (hostileCount() == 0) {
            return false;
        }

        // Cap-refused mobs keep their own AI state (no setNoAi, no removal) but not their
        // relationship with this encounter: MobIsolation moves them out of the battlefield and
        // clears this encounter's members from their target/Brain memories while the roster stays
        // full. The moment a slot frees, suppression ends and ordinary recruitment owns them again.
        // The founder is admitted by a different code path than join(), but the contract is the
        // same: nothing may keep a container or a cursor stack open once the player is authoritative.
        settleOpenContainer(creator);
        PlayerParticipant founder = participantFor(creator, creatorCell);
        session.addMember(founder);
        PlayerMember member = new PlayerMember(creator, founder);
        members.put(creator.getUUID(), member);
        BattleManager.onMemberJoined(this, creator.getUUID());

        snapPlayer(member, creatorCell);
        extendReach(member);

        queue.rebuild(roster());
        refreshTacticalAttributes();
        phase = BattlePhase.DEPLOYING;

        Tactical.LOGGER.info("[Tactical] battle start center={} enemies={} playerInit={} capacity={}",
                center, hostileCount(), founder.initiative(), playerCapacity);
        // The founder enters through the same path as any other member: one authoritative transition,
        // its own full snapshot, the full journal and the full warning snapshot.
        publishActivation(creator, null);
        journal.record("battle", BattleText.translatable(BattleText.KEY_BATTLE_STARTED, hostileCount()));
        beginTurn(queue.advance());
        // Only now is there an acting slot, which is what a companion admission needs.
        recruitCompanions();
        // Fixture-only failure point at the very end of deployment: everything is already acquired.
        fault(FaultPoint.START_AFTER_ADMISSION);
        return true;
    }

    /**
     * Bounded start rollback: give back exactly what this call acquired and restore the units it
     * moved. Nothing outside this encounter is touched, and no other encounter is consulted.
     */
    private void rollbackStart(Vec3 creatorOriginalPosition) {
        // Recipients that may already have received an active snapshot during deployment.
        List<ServerPlayer> reached = memberPlayers();
        for (EnemyState state : List.copyOf(enemies.values())) restoreAdmission(state);
        enemies.clear();
        ai.clear();
        for (String id : List.copyOf(queue.order())) queue.remove(id);
        // Discard the journal while it still has its recipients: the CLEAR has to reach every client
        // that already got START/UPDATE for an encounter that will never exist. Removing the members
        // first would leave the journal without a single recipient.
        try {
            journal.clear();
        } catch (RuntimeException ignored) {
            // A failed publish must not block teardown.
        }
        for (PlayerMember member : List.copyOf(members.values())) {
            members.remove(member.id());
            try {
                restoreReach(member);
            } catch (RuntimeException ignored) {
                // A rollback must not stop halfway on a secondary failure.
            }
            BattleEffects.forget(member.entity);
            BattleManager.releaseActor(this, member.id());
        }
        members.clear();
        session.close();
        finished = true;
        phase = BattlePhase.ENDED;
        if (creator != null && !creator.isRemoved() && creatorOriginalPosition != null) {
            creator.setPos(creatorOriginalPosition.x, creatorOriginalPosition.y, creatorOriginalPosition.z);
            creator.setDeltaMovement(Vec3.ZERO);
        }
        // The founder's own claim is released even when the failure happened before it was added
        // to the roster; releasing an unowned actor is a no-op.
        if (creator != null) BattleManager.releaseActor(this, creator.getUUID());
        // Correct every client that was already told the encounter exists. Each push is guarded, so
        // one broken connection cannot stop the teardown.
        for (ServerPlayer recipient : reached) {
            try {
                // A start that already published an entry is corrected by a higher exit generation,
                // never by pretending the entry never happened.
                compensateExit(recipient);
            } catch (RuntimeException ignored) {
                // Keep correcting the remaining recipients.
            }
        }
        BattleManager.onBattleFinished(this);
    }

    private PlayerParticipant participantFor(ServerPlayer player, GridPos cell) {
        int maxAp = TacticalAttributes.maxAp(player);
        int moveCost = ApCalculator.moveCost(attribute(player, Attributes.MOVEMENT_SPEED));
        int initiative = ApCalculator.initiative(
                attribute(player, Attributes.ATTACK_SPEED),
                attribute(player, Attributes.MOVEMENT_SPEED),
                level.random.nextInt(10));
        return new PlayerParticipant(player.getUUID(), player.getGameProfile().getName(), cell,
                initialAp(maxAp), maxAp, moveCost, initiative);
    }

    private List<CombatantSnapshot> roster() {
        List<CombatantSnapshot> roster = new ArrayList<>();
        for (PlayerMember member : members.values()) {
            PlayerParticipant state = member.state;
            roster.add(new CombatantSnapshot(state.playerId().toString(), member.name(), Team.PLAYER,
                    state.cell(), (int) member.entity.getHealth(), (int) member.entity.getMaxHealth(),
                    state.initiative(), state.ap(), state.maxAp()));
        }
        for (Map.Entry<UUID, EnemyState> entry : enemies.entrySet()) {
            EnemyState state = entry.getValue();
            roster.add(new CombatantSnapshot(entry.getKey().toString(),
                    state.mob.getDisplayName().getString(), state.side == BattleSide.PLAYER ? Team.PLAYER : Team.ENEMY, state.cell,
                    (int) state.mob.getHealth(), (int) state.mob.getMaxHealth(),
                    state.initiative, state.ap, state.maxAp));
        }
        return roster;
    }

    public void tick() {
        ticks++;
        if (finished) {
            return;
        }
        pruneMembers();
        if (finished) return;
        pruneInvalidCompanions();
        if (finished) return;
        if (members.isEmpty()) {
            finish(BattleText.endReason(BattleText.End.NO_PARTICIPANTS));
            return;
        }

        boolean attributesChanged=refreshTacticalAttributes();
        boolean healthChanged=healthChanged();
        boolean weaponChanged=weaponChanged();
        boolean projectileChanged = projectiles.tick();
        removeDeadEnemies();
        if (finished) return;
        // A split this encounter is owed is settled here, on its own tick: the children the world really
        // registered are confirmed and handed over, and the wait is closed once nothing is outstanding. The
        // barrier itself is part of isBusy and of the victory test, so nothing acts on an empty-looking
        // battlefield while a dead parent is still going to split.
        boolean wasWaiting = splits.pending();
        splits.tick();
        if (finished) return;
        if (wasWaiting && !splits.pending()) settleSplitBarrier();
        // A wall removed under a held spider must not stay a phantom hold: the pose is dropped here, before the
        // fall rule asks whether the unit carries itself.
        maintainSpiderSurfaces();
        // A body of this family that is really above the floor it holds is not standing: the descent is a sweep,
        // and it is established here - on the encounter's own tick - instead of being pinned down by the pose
        // seam on the next entity tick.
        maintainSlimeHold();
        // The same question for the water family: a held guardian whose water is gone is not held any more, and
        // nothing else would ever move it because its native travel is switched off.
        maintainGuardianHold();
        // A shell glued to a block that is gone, and a shell whose native peek no longer matches the encounter's
        // own window, are both settled here - on the encounter's own tick - before anything is planned.
        maintainShulker();
        // The breeze family's own native timeline: one inhale, one facing decision, one real charge, one recovery.
        // A charge that really ended hands its own turn back exactly once.
        tickBreezes();
        if (finished) return;
        // One tick of every body this encounter is holding up: the hold keeps its exact height. A change here is
        // authoritative state, so the members are told.
        if (motion.tick()) sendState();
        // The native effect's presence is a live fact, not an own-turn one: the tick it really disappears, the hold
        // ends and the descent rule owns the body from the position it really has.
        maintainLevitationHolds();
        // The blaze salvo owns the turn while it runs: charge first, then its three shots, then hand back.
        tickBlazeVolley();
        if (finished) return;
        // A guardian's own beam owns the turn the same way: one real native goal tick, then either it settled and
        // handed the turn back or it is still charging and nothing else may be planned this tick.
        tickGuardianBeam();
        if (finished) return;
        if (guardianBeamBusy()) {
            if (projectileChanged || attributesChanged || healthChanged || weaponChanged) sendState();
            return;
        }
        // An evoker's own fang cast owns the turn the same way: one real native goal tick on the cadence vanilla
        // uses, then either it settled and handed the turn back or it is still charging and nothing else may be
        // planned this tick. The fangs a release really placed keep the turn until their own timeline is over.
        tickEvokerFangs();
        if (finished) return;
        if (evokerFangsBusy()) {
            if (projectileChanged || attributesChanged || healthChanged || weaponChanged) sendState();
            return;
        }
        // The same body's other native spell owns the turn on exactly the same terms: one real goal tick on vanilla's
        // cadence, then either its settlement handed the turn back or it is still charging and nothing else may be
        // planned. A shared busy door keeps one caster from running both spells at once.
        tickEvokerSummon();
        if (finished) return;
        if (evokerSummonBusy()) {
            if (projectileChanged || attributesChanged || healthChanged || weaponChanged) sendState();
            return;
        }
        // A vex's own charge owns the turn the same way: one real native frame per server tick, then either it
        // settled and handed the turn back or it is still flying and nothing else may be planned.
        tickVexCharge();
        if (finished) return;
        if (vexChargeBusy()) {
            if (projectileChanged || attributesChanged || healthChanged || weaponChanged) sendState();
            return;
        }
        ai.tick();
        // Vanilla gravity still runs with NoAI. Only airborne-policy actors are pinned,
        // and never while their authoritative own-turn trajectory is advancing.
        for(var entry:enemies.entrySet()) {
            // A body this encounter is carrying keeps its own authoritative motion: the pin below would drag it
            // back onto a cell the native push already left, and the driver is the one place that may settle it.
            if (motionOwns(entry.getKey())) continue;
            EnemyState air=entry.getValue();
            if(air.flying&&!(enemyMoving&&entry.getKey().toString().equals(queue.current()))) {
                Vec3 held=AerialMovement.feet(air.cell,air.airOffset);
                if(AerialMovement.isClearAir(level,air.mob,held)) air.mob.setPos(held);
                air.mob.setDeltaMovement(Vec3.ZERO);air.mob.fallDistance=0;
            }
            // A drowned in water has no floor to stand on: fluid physics would sink or push it away from the
            // cell its turn is priced on. It is pinned at its real position for exactly as long as that
            // position is still legal - a drained lake or a closed shore falls through to the ordinary
            // unsupported-unit rule below instead of being held in mid air.
            if(air.amphibious&&!(enemyMoving&&entry.getKey().toString().equals(queue.current()))
                    &&terrainFall.unit(entry.getKey())==null) {
                // The position this cell really holds: fractional in water, the exact support height on land.
                Vec3 held=AmphibiousMovement.holdFeet(level,air.cell,air.airOffset);
                if(AmphibiousMovement.isHoldable(level,air.mob,held)) {
                    air.mob.setPos(held);
                    air.mob.setDeltaMovement(Vec3.ZERO);
                    air.mob.fallDistance=0;
                }
            }
        }
        // A presented drink owns the turn for its bounded window; settle it once it runs out.
        tickWitchDrink();
        if (finished) return;
        if (witchDrinking()) {
            if (projectileChanged || attributesChanged || healthChanged || weaponChanged) sendState();
            return;
        }
        if (awaitingShotResolution && !projectiles.pending()) {
            if (shotRecoveryTicks < 0) shotRecoveryTicks = hasMovingEnemies() ? 4 : 0;
            if (shotRecoveryTicks > 0) {
                shotRecoveryTicks--;
            } else {
                reconcileShotKnockback();
                awaitingShotResolution = false;
                UUID shooter=pendingEnemyShot;
                pendingEnemyShot=null;
                // A settled flight is the only moment a marked trident may be reclaimed: the real hit or the
                // real block impact has already happened, so removing the entity now cannot hide anything.
                if (shooter != null) {
                    DrownedTridents.settle(this, shooter);
                    releaseTridentPose(shooter);
                }
                if(shooter!=null && shooter.toString().equals(queue.current())) {
                    advanceTurn();
                    if(finished) return;
                }
                projectileChanged = true;
            }
        }
        if (projectileChanged || attributesChanged || healthChanged || weaponChanged) {
            sendState();
        }

        pulseAggro();
        // Cap-refused hostiles are held outside the battlefield for as long as the roster stays
        // full. Release happens inside maintain(), on the same tick a hostile slot frees.
        isolation.maintain(this);

        boolean anyMoving = false;
        for (PlayerMember member : List.copyOf(members.values())) {
            if (!member.state.moving()) continue;
            stepPlayer(member);
            anyMoving = true;
        }
        if (anyMoving) return;
        // A forced fall owns the encounter until every affected unit has landed: no pinning, no queue
        // advance and no new command while it runs.
        if (stepTerrainFall()) return;
        for (PlayerMember member : members.values()) pinPlayer(member);
        beginTerrainFallIfNeeded();
        if (terrainFall.busy()) return;
        // Both barriers are clear: a victory one of them was holding is settled here, once.
        settleDeferredVictory();
        if (finished) return;
        if (rangedBusy()) return;

        // A mob's own trajectory advances in both mob phases: an automatic enemy turn and a companion turn
        // that its controller started. Only the automatic phase goes on to plan anything by itself.
        if (enemyMoving && (phase == BattlePhase.ENEMY_TURN || phase == BattlePhase.COMPANION_TURN)) {
            stepEnemy();
            return;
        }
        // A split this encounter is still owed blocks new plans exactly as a fall does: an order already in
        // flight keeps its own tick, but nobody starts anything on a battlefield whose dead parent has not
        // produced its children yet.
        if (splits.pending()) return;
        // A native breeze timeline already owns this turn. Keep its opponent lock and proposal frozen rather
        // than calling planEnemyTurn (and lockOpponent) again on every inhale/recovery tick.
        // Owned jump frames were advanced above; this gate never stalls the active arc.
        if (breezes.busy()) return;
        if (phase == BattlePhase.ENEMY_TURN) {
            if (aiDelay > 0) {
                aiDelay--;
                return;
            }
            planEnemyTurn();
        }
    }

    /** Legacy form: the reason is already text (an operator or fixture token) and stays literal. */
    public void finish(String reason) {
        finish(BattleText.literal(reason));
    }

    /** End this encounter with structure, so every member reads the reason in its own language. */
    public void finish(Component reason) {
        if (finished || ending) {
            return;
        }
        ending = true;
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace battle finishing session={} tick={} end={} reason={}",
                    session.sessionId(), ticks, endCode, reason.getString());
        }
        journal.finish(reason);
        TacticalSkills.onBattleEnd(this);
        finished = true;
        phase = BattlePhase.ENDED;
        abortWitchDrink(null);
        projectiles.clear();
        BattlePotionSplash.clear(this);
        // No salvo and no marked fireball may outlive the encounter: the charge bit and the collision rule both
        // belong to this encounter's control, not to the entity.
        BlazeVolley endingVolley = blazeVolley;
        blazeVolley = null;
        if (endingVolley != null) setBlazeCharged(enemies.get(endingVolley.actorId()), false);
        // No native beam may outlive the encounter either: the goal is stopped and its synched attack target cleared
        // while the roster entry is still here.
        dropGuardianBeamOnExit();
        // No controlled fang may outlive it either: their authority is withdrawn first, then the exact entities this
        // encounter placed are removed, so nothing that survives the teardown can still hurt a member.
        dropEvokerCastOnExit();
        // The same for the body's other spell: an uncommitted batch is removed, and the marks of every committed child
        // stay on their instances until those entities are really gone below.
        dropEvokerSummonOnExit();
        // No owned charge may outlive it either: the goal is stopped and the body's own movement released first.
        dropVexChargeOnExit();
        BlazeFireballs.clearBattle(this);
        // No controlled hold, no native relocation permission, no child window, no reaction scope and no marked
        // shot may outlive the encounter. Every controlled shell gives its borrowed seam back with it, so a
        // released unit is a plain vanilla one with no handler, no window and no permission left behind.
        motion.clear();
        for (EnemyState endingState : List.copyOf(enemies.values())) releaseShulkerState(endingState);
        // Every controlled shell gives its own permission, gate and window back in releaseShulkerState, so this
        // teardown never has to sweep a global: another encounter's in-flight relocation is not this one's to drop.
        shulkers.clear();
        ShulkerBullets.forgetSession(session.sessionId());
        // The same for the breeze family: no charge of this encounter may keep a mark, and no reversed projectile
        // may keep this encounter's relation authority, once the encounter is over.
        for (EnemyState endingBreeze : List.copyOf(enemies.values())) releaseBreezeState(endingBreeze);
        breezes.clear();
        BreezeWindCharges.forgetSession(session.sessionId());
        BreezeDeflections.forgetSession(session.sessionId());
        // No marked trident and no SPEAR pose may outlive the encounter that owns them.
        DrownedTridents.clearBattle(this);
        for (EnemyState state : enemies.values()) releaseTridentPose(state.mob.getUUID());
        ai.clear();
        // Effects belong to the actor, so they are released per unit of THIS encounter. A global
        // clear would also drop another running encounter's effect clocks, burning baselines and
        // food settlement. Capture the roster before the maps are emptied.
        List<LivingEntity> released = new ArrayList<>(members.size() + enemies.size());
        for (PlayerMember member : members.values()) released.add(member.entity);
        for (EnemyState state : enemies.values()) released.add(state.mob);
        awaitingShotResolution = false;
        pendingEnemyShot=null;
        breezeHandBack = null;
        // No fall may outlive the encounter: its state and its reservations. The client interpolation of
        // each member is cancelled by releaseMemberVisuals below, on the same exit snapshot.
        terrainFall.clear();
        authoritativeFeet.clear();
        spiderFallFeet.clear();
        guardianFallFeet.clear();
        pendingTurnAdvance = false;
        // Dead/disconnected players still own a connection and must receive the exit snapshot.
        for (PlayerMember member : List.copyOf(members.values())) {
            releaseMemberVisuals(member, true);
            publishExit(member);
            com.tactical.neoforge.network.ServerPackets.sendUncheckedType(member.entity, inactiveState(member));
        }
        members.clear();
        session.close();
        enemyMoving = false;
        enemyStepping = false;
        enemyPath = List.of();
        for (EnemyState state : List.copyOf(enemies.values())) {
            if (state.companionAdapter != null) {
                // One release path for every exit: the same flags, the same pose, the same claim release.
                releaseCompanion(state, true);
                continue;
            }
            if (state.mob instanceof net.minecraft.world.entity.monster.Vex summoned && isEncounterSummon(summoned)) {
                // A child this encounter summoned is temporary by construction: it ends with the encounter that
                // created it and is never handed back to the world as a plain vex.
                admitResidue(summoned);
                continue;
            }
            state.mob.setNoAi(state.originalNoAi);
            // A unit that was not persistent before admission is not left persistently saved by this encounter:
            // vanilla has no "set false", so the same bidirectional accessor every rollback uses restores the
            // exact original flag in both directions.
            ((com.tactical.neoforge.mixin.BattleMobPersistenceAccess) state.mob)
                    .tactical$persistenceRequired(state.originalPersistenceRequired);
            state.mob.setTarget(null);
            releaseWitchState(state);
            releaseEndermanState(state);
            releaseSpiderState(state);
            releaseSlimeState(state);
            releaseGuardianState(state);
            releaseEvokerState(state);
        }
        enemies.clear();
        summonedVexes.clear();
        evokerSummonTeams.clear();
        for (Mob bystander : bystanders) {
            bystander.setNoAi(false);
            bystander.setTarget(null);
        }
        bystanders.clear();
        // Isolated hostiles were never mutated (no AI/persistence change) and are not teleported
        // back; only this encounter's suppression ends with the encounter.
        isolation.clear();
        // No owed split and no separated child may outlive the encounter: a child this encounter was still
        // holding gets its own flags back and is left to the world, and a late join can never revive this
        // session's wait.
        splits.clear();
        for (LivingEntity actor : released) BattleEffects.forget(actor);
        // Drop this encounter's registry entries and ownership claims; other encounters keep theirs.
        BattleManager.onBattleFinished(this);
        Tactical.LOGGER.info("[Tactical] battle end: {}", reason);
    }

    /** The enumerated reason this encounter ended, or {@code null} while it still runs. */
    @javax.annotation.Nullable
    public String endCodeName() {
        return endCode == null ? null : endCode.name();
    }

    public boolean finished() {
        return finished;
    }

    /** The dimension this encounter owns units in; two encounters there may not share space. */
    public ServerLevel level() {
        return level;
    }

    /** Legacy name kept for self tests: this exact player instance is a live member. */
    public boolean isOwner(ServerPlayer candidate) {
        return isMember(candidate);
    }

    public boolean isMember(ServerPlayer candidate) {
        if (finished || candidate == null) return false;
        PlayerMember member = members.get(candidate.getUUID());
        return member != null && member.entity == candidate;
    }

    public boolean isMember(UUID playerId) {
        return !finished && session.isMember(playerId);
    }

    public boolean isManager(ServerPlayer candidate) {
        PlayerMember member = candidate == null ? null : members.get(candidate.getUUID());
        return member != null && member.entity == candidate && session.isManager(candidate.getUUID());
    }

    public UUID managerId() { return session.managerId(); }

    public UUID sessionId() { return session.sessionId(); }

    public long turnEpoch() { return session.turnEpoch(); }

    /** Current stamp clients must echo; read-only and never trusted as an identity claim. */
    public ActionStamp stamp() { return session.stamp(); }

    public int memberCount() { return members.size(); }

    /** Shared ATB queue size, used by the multiplayer fixture readback. */
    public int turnQueueSize() { return queue.order().size(); }

    public int playerCapacity() { return playerCapacity; }

    public List<PlayerParticipant> participantStates() { return session.members(); }

    /** Legacy single-member read: the manager's live entity, or null once nobody is left. */
    public ServerPlayer player() {
        PlayerMember manager = managerMember();
        return manager == null ? null : manager.entity;
    }

    public BattleSession session() { return session; }

    private PlayerMember managerMember() {
        PlayerMember member = session.managerId() == null ? null : members.get(session.managerId());
        if (member != null) return member;
        return members.isEmpty() ? null : members.values().iterator().next();
    }

    /** The member whose turn it currently is, when that actor is a player. */
    private PlayerMember actingMember() {
        String current = queue.current();
        if (current != null) {
            PlayerMember acting = members.get(UUID.fromString(current));
            if (acting != null) return acting;
        }
        return managerMember();
    }

    private List<ServerPlayer> recipients() {
        List<ServerPlayer> result = new ArrayList<>(members.size());
        // Production only ever addresses a live transport; a fixture that observes publications also
        // wants the attempts for a member whose channel cannot carry them.
        boolean observing = com.tactical.neoforge.network.ServerPackets.isCapturing();
        for (PlayerMember member : members.values()) {
            if (observing || com.tactical.neoforge.network.ServerPackets.canReceive(member.entity)) {
                result.add(member.entity);
            }
        }
        return result;
    }

    /** Live member connections, join order; used by per-recipient skill/telegraph sync. */
    public List<ServerPlayer> memberPlayers() { return recipients(); }

    /** The member entity this encounter holds for one id, or null. Never resolves through PlayerList. */
    public ServerPlayer memberPlayer(UUID playerId) {
        if (playerId == null) return null;
        PlayerMember member = members.get(playerId);
        return member == null ? null : member.entity;
    }

    private void broadcast(CustomPacketPayload packet) {
        for (ServerPlayer recipient : recipients()) {
            com.tactical.neoforge.network.ServerPackets.send(recipient, packet);
        }
    }

    // ------------------------------------------------------------------
    // membership
    // ------------------------------------------------------------------

    private BattleEligibility.Facts factsFor(ServerPlayer candidate) {
        return factsFor(candidate, true);
    }

    private BattleEligibility.Facts factsFor(ServerPlayer candidate, boolean requireConnection) {
        boolean online = requireConnection
                ? candidate.connection != null && !candidate.hasDisconnected()
                // Headless self-test fixtures have no ClientConnection but are really in the level.
                : candidate.isAlive() && !candidate.isRemoved();
        boolean alive = candidate.isAlive() && !candidate.isRemoved();
        boolean sameDimension = candidate.level() == level;
        GridPos cell = cellOf(candidate);
        boolean insideZone = sameDimension && zone.contains(cell)
                && world.surfaceCell(candidate.getBlockX(), candidate.getBlockZ(), candidate.getBlockY()) != null;
        return BattleEligibility.Facts.of(online, alive, candidate.isSpectator(), sameDimension, insideZone,
                session.isMember(candidate.getUUID()), members.size(), playerCapacity,
                finished || ending || session.closed());
    }

    /**
     * Invitation management only: the manager may invite, nobody may act for another player.
     *
     * <p>Permission is decided first, so a real but unprivileged requester - including a player
     * who is not a member at all - is told {@code NOT_MANAGER} instead of an ambiguous
     * "unresolved". {@code UNRESOLVED} is kept for a null/unresolvable argument and for a stale
     * {@code ServerPlayer} instance that shares a member's UUID: that instance must never act on
     * the member's behalf. No invitation path is relaxed by this ordering.</p>
     */
    public BattleEligibility.Denial invite(ServerPlayer requester, ServerPlayer target) {
        if (requester == null || target == null) return BattleEligibility.Denial.UNRESOLVED;
        if (finished || ending || session.closed()) return BattleEligibility.Denial.SESSION_CLOSED;
        PlayerMember member = members.get(requester.getUUID());
        // Same UUID, different live object: a replaced player instance cannot borrow authority.
        if (member != null && member.entity != requester) return BattleEligibility.Denial.UNRESOLVED;
        if (!session.isManager(requester.getUUID())) return BattleEligibility.Denial.NOT_MANAGER;
        BattleSession.InviteResult result = session.invite(requester.getUUID(), target.getUUID(),
                level.getGameTime(), BattleSession.DEFAULT_INVITE_TTL_TICKS, factsFor(target));
        if (result.accepted()) {
            journal.record("battle", BattleText.translatable(BattleText.KEY_BATTLE_INVITE,
                    BattleText.name(member.name()), BattleText.name(target.getGameProfile().getName())));
        }
        return result.denial();
    }

    public BattleEligibility.Denial pendingInvite(UUID invitee) {
        return session.invitation(invitee, level.getGameTime()) == null
                ? BattleEligibility.Denial.NO_INVITE : BattleEligibility.Denial.NONE;
    }

    /** Display name of the encounter's manager, for the nearby list. Empty when unknown. */
    public String managerName() {
        UUID manager = session.managerId();
        return manager == null ? "" : nameOf(manager.toString());
    }

    /**
     * Why a direct opt-in join would be refused right now, or {@code NONE}.
     *
     * <p>Same rules as the invitation path - online, alive, not spectator, same dimension, inside the
     * zone, not already in this roster, capacity, and a safe action boundary - but no invitation is
     * required. The nearby list and the join intent both resolve through this one place, so the
     * summary a player sees cannot promise something the join would refuse for another reason.</p>
     */
    public BattleEligibility.Denial directJoinDenial(ServerPlayer player) {
        if (player == null) return BattleEligibility.Denial.UNRESOLVED;
        if (finished || ending) return BattleEligibility.Denial.SESSION_CLOSED;
        BattleEligibility.Denial denial = BattleEligibility.evaluate(factsFor(player));
        if (denial != BattleEligibility.Denial.NONE) return denial;
        GridPos cell = world.surfaceCell(player.getBlockX(), player.getBlockZ(), player.getBlockY());
        if (cell == null) return BattleEligibility.Denial.UNRESOLVED;
        return BattleEligibility.evaluateJoinBoundary(isBusy(), !reserved(cell));
    }

    /** Direct opt-in join from the nearby list; the invitation path is untouched. */
    public BattleEligibility.Denial joinDirect(ServerPlayer player) {
        return join(player, level.getGameTime(), true, false);
    }

    /**
     * Explicit accept. Eligibility, dimension, zone and capacity are re-validated against
     * live state; the joining player starts from zero ATB charge at its own standable cell.
     */
    public BattleEligibility.Denial join(ServerPlayer player) {
        return join(player, level.getGameTime());
    }

    /** Fixture-only join used by headless server self tests; still re-validates every rule. */
    BattleEligibility.Denial joinHeadless(ServerPlayer player) {
        return join(player, level.getGameTime(), false);
    }

    public BattleEligibility.Denial join(ServerPlayer player, long now) {
        return join(player, now, true, true);
    }

    private BattleEligibility.Denial join(ServerPlayer player, long now, boolean requireConnection) {
        return join(player, now, requireConnection, true);
    }

    /**
     * @param requireInvitation true for the explicit invitation flow; false for a direct opt-in join
     *                          from the nearby list, which must not need anybody's approval.
     */
    private BattleEligibility.Denial join(ServerPlayer player, long now, boolean requireConnection,
                                          boolean requireInvitation) {
        if (finished || ending) return BattleEligibility.Denial.SESSION_CLOSED;
        // Everything from here on runs inside one transaction: the pieces it can acquire are the
        // player's ownership claim, the session member slot, the roster/queue entry, the reach
        // modifiers, the consumed invitation and the player's position.
        Vec3 originalPosition = player.position();
        BattleSession.Invitation pendingInvitation = null;
        SessionIndex.Claim claim = SessionIndex.Claim.UNKNOWN_SESSION;
        PlayerMember member = null;
        try {
            BattleEligibility.Facts facts = factsFor(player, requireConnection);
            GridPos cell = world.surfaceCell(player.getBlockX(), player.getBlockZ(), player.getBlockY());
            PlayerParticipant resolved = facts.insideZone() && cell != null ? participantFor(player, cell) : null;
            // Safe action boundary: never insert a unit into a running animation, an unresolved
            // projectile or an occupied destination. The invitation stays pending so it can be refused
            // and retried instead of disturbing the current action.
            if (resolved != null) {
                // Only a resolvable candidate reaches the boundary check; an ineligible player still
                // gets the precise eligibility denial from the session below.
                BattleEligibility.Denial boundary = BattleEligibility.evaluateJoinBoundary(isBusy(), !reserved(cell));
                if (boundary != BattleEligibility.Denial.NONE) return boundary;
            }
            // Ownership is claimed before the session admits the member. A player who already belongs
            // to another encounter is refused here, not silently moved between battles.
            claim = BattleManager.claimMember(this, player.getUUID());
            if (claim != SessionIndex.Claim.NEW && claim != SessionIndex.Claim.OWNED) {
                return BattleEligibility.Denial.ALREADY_MEMBER;
            }
            pendingInvitation = session.invitation(player.getUUID(), now);
            BattleSession.JoinResult result = requireInvitation
                    ? session.accept(player.getUUID(), now, facts, resolved)
                    : session.acceptDirect(player.getUUID(), now, facts, resolved);
            if (!result.joined()) {
                // A refusal gives back only a claim this very call created; an existing member of
                // this encounter keeps its legitimate binding.
                if (claim == SessionIndex.Claim.NEW) BattleManager.releaseActor(this, player.getUUID());
                return result.denial();
            }
            member = new PlayerMember(player, result.member());
            // Commit order is deliberate. Container settlement comes first and only returns stacks to
            // the inventory, or drops them as item entities: it never deletes an item, so a failure
            // after it leaves the container conserved. Everything after it is this encounter's own
            // bookkeeping and is undone by rollbackJoin.
            settleOpenContainer(player);
            members.put(player.getUUID(), member);
            snapPlayer(member, member.state.cell());
            // Fixture-only failure point: the member exists and the player already moved.
            fault(FaultPoint.JOIN_AFTER_MEMBER);
            extendReach(member);
            queue.add(player.getUUID().toString(), TacticalAttributes.chargeRate(player, member.state.initiative()));
            // Membership is committed: publish the transition, this member's full snapshot, the complete
            // journal history and the complete warning snapshot - in that order - and then tell the
            // remaining members about the new roster.
            publishActivation(player, BattleText.translatable(BattleText.KEY_BATTLE_JOIN,
                    BattleText.name(member.name())));
            sendState();
            // A member that arrives with its companion standing beside it brings that companion along now.
            recruitCompanions();
            // Fixture-only failure point: the join is fully published at this line.
            fault(FaultPoint.JOIN_AFTER_PUBLISH);
            return BattleEligibility.Denial.NONE;
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] join failed for {}; rolling only this admission back",
                    player.getUUID(), failure);
            rollbackJoin(player, member, claim == SessionIndex.Claim.NEW, originalPosition, pendingInvitation);
            return BattleEligibility.Denial.UNRESOLVED;
        }
    }

    /**
     * Give back only this join.
     *
     * <p>Releases the roster and queue entry, the reach modifiers, this member's effect clocks, the
     * session slot, this call's own ownership claim, the consumed invitation and the player's
     * previous position. A claim this encounter already held is never released, and the container
     * settlement is not undone because it conserves items by construction.</p>
     */
    private void rollbackJoin(ServerPlayer player, PlayerMember member, boolean newlyClaimed,
                              Vec3 originalPosition, BattleSession.Invitation pendingInvitation) {
        if (member != null) {
            UUID id = member.id();
            members.remove(id);
            queue.remove(id.toString());
            try {
                restoreReach(member);
            } catch (RuntimeException ignored) {
                // A rollback must not stop halfway on a secondary failure.
            }
            BattleEffects.forget(member.entity);
            try {
                session.leave(id);
            } catch (RuntimeException ignored) {
                // The roster above is authoritative; the session slot is best-effort here.
            }
            if (newlyClaimed) BattleManager.releaseActor(this, id);
        } else if (newlyClaimed && player != null) {
            BattleManager.releaseActor(this, player.getUUID());
        }
        // The player was moved to its grid cell; put it back where the join started.
        if (player != null && !player.isRemoved() && originalPosition != null) {
            player.setPos(originalPosition.x, originalPosition.y, originalPosition.z);
            player.setDeltaMovement(Vec3.ZERO);
        }
        // A consumed invitation must survive a failed join, otherwise the player cannot retry.
        if (pendingInvitation != null) session.restoreInvitation(pendingInvitation);
        // The joining player may already have received an active snapshot for an encounter it is no
        // longer in, and the remaining members may already have seen the enlarged roster.
        if (player != null) {
            try {
                compensateExit(player);
            } catch (RuntimeException ignored) {
                // A failed correction must not block the rest of the rollback.
            }
        }
        try {
            sendState();
        } catch (RuntimeException ignored) {
            // A failed resync must not turn into a second cleanup failure.
        }
    }

    /**
     * Close and settle whatever container the player had open before it becomes authoritative.
     *
     * <p>Vanilla settles a cursor stack in {@link AbstractContainerMenu#removed}: the stack is put
     * back into the inventory (or dropped when the player is gone) and the cursor is cleared. The
     * server only reaches that path through {@code ServerPlayer#doCloseContainer}, which never runs
     * for the always-open own inventory (menu id 0). A cursor stack held over the inventory used to
     * survive the join, and an external menu was merely swapped out by {@code Player#closeContainer}
     * without anybody owning its cursor any more. Both shapes are settled here, and a real client is
     * told to close its screen first so its local copy cannot resurrect the retired menu.</p>
     */
    private void settleOpenContainer(ServerPlayer player) {
        AbstractContainerMenu menu = player.containerMenu;
        if (menu == null) return;
        if (player.connection != null) player.connection.send(new ClientboundContainerClosePacket(menu.containerId));
        if (menu != player.inventoryMenu) {
            // Vanilla close: settle the cursor, fire the close event, then swap to the inventory menu.
            player.doCloseContainer();
            return;
        }
        // The own inventory stays the active menu, so run the same settlement without swapping it,
        // then resync slots and cursor so the client matches the authoritative state.
        menu.removed(player);
        menu.broadcastChanges();
    }

    public BattleEligibility.Denial decline(ServerPlayer player) {
        if (player == null) return BattleEligibility.Denial.UNRESOLVED;
        return session.decline(player.getUUID());
    }

    /**
     * Lifecycle-only: release the member record whose live entity was replaced by a respawn.
     *
     * <p>A respawn creates a new {@code ServerPlayer} with the same UUID, so the stored instance is
     * stale and must never regain authority. This removes only that stale member - other members
     * keep the encounter - and never admits the replacement.</p>
     */
    /** Legacy form: the reason is already text and stays literal. */
    boolean releaseReplacedMember(UUID playerId, ServerPlayer replacement, String reason) {
        return releaseReplacedMember(playerId, replacement,
                reason == null ? null : BattleText.literal(reason));
    }

    boolean releaseReplacedMember(UUID playerId, ServerPlayer replacement, Component reason) {
        PlayerMember member = members.get(playerId);
        if (member == null || member.entity == replacement) return false;
        if (member.entity.isAlive() && !member.entity.isRemoved()) return false;
        removeMember(member, reason);
        return true;
    }

    /** Legacy form: the reason is already text and stays literal. */
    public boolean leave(ServerPlayer player, String reason) {
        return leave(player, BattleText.literal(reason));
    }

    /** Explicit exit of one player; every other member keeps playing. */
    public boolean leave(ServerPlayer player, Component reason) {
        if (player == null || finished) return false;
        PlayerMember member = members.get(player.getUUID());
        if (member == null || member.entity != player) return false;
        removeMember(member, reason);
        return true;
    }

    private void removeMember(PlayerMember member, Component reason) {
        UUID id = member.id();
        // A dead or departing member stops falling with the encounter, not after it. Its client side
        // interpolation is cancelled further down by releaseMemberVisuals, which is the one place that
        // sends the empty trajectory for a member leaving.
        if (terrainFall.unit(id) != null) terrainFall.end(id);
        // A departing member may be a wind charge's locked target or the body that really reversed a shot. Both
        // authorities end with the member - only its own, so another member's shot and another encounter's flight
        // keep theirs - and a shot that lost its guard is removed with it instead of staying harmful.
        BreezeWindCharges.forgetTarget(id);
        BreezeDeflections.forgetDeflector(id);
        boolean acting = id.toString().equals(queue.current());
        boolean wasManager = session.isManager(id);
        members.remove(id);
        queue.remove(id.toString());
        // A controller that can no longer give orders takes its companions with it. They are never handed to
        // another player and never quietly turned back into AI, and one of them may be the acting unit.
        boolean companionWasActing = releaseCompanionsOf(id, false);
        releaseMemberVisuals(member, false);
        BattleSession.LeaveResult result = session.leave(id);
        BattleManager.onMemberLeft(this, id);
        // The exit is a membership transition of its own, so its generation is above the entry's.
        publishExit(member);
        if (!finished) com.tactical.neoforge.network.ServerPackets.sendUncheckedType(member.entity, inactiveState(member));
        MutableComponent row = BattleText.translatable(BattleText.KEY_BATTLE_LEAVE,
                BattleText.name(member.name()), reason);
        if (result.managerChanged() && result.newManager() != null) {
            // Appended structure, not an assembled sentence: the handover segment resolves on its own.
            row = row.append(BattleText.translatable(BattleText.KEY_BATTLE_HANDOVER,
                    BattleText.name(nameOf(result.newManager().toString()))));
        }
        journal.record("battle", row);
        if (finished) return;
        if (result.finished() || members.isEmpty()) {
            finish(BattleText.endReason(BattleText.End.ALL_PLAYERS_LEFT));
            return;
        }
        if (acting) {
            advanceTurn();
            return;
        }
        // The departing controller's companion owned the acting slot: give that slot on exactly once, so no
        // order is ever waited for on behalf of a player the encounter no longer has.
        if (companionWasActing) {
            advanceTurn();
            return;
        }
        sendState();
    }

    /** Individual exit: own animation, own reach modifier, own effects only. */
    private void releaseMemberVisuals(PlayerMember member, boolean battleEnd) {
        member.state.clearMotion();
        // A partial exit drops every controlled hold of that body immediately: a hold that outlived its own
        // participant would keep the encounter answering for a unit it no longer has.
        motion.release(member.id());
        releaseFeet(member.id());
        // A member that leaves stops being the owner or the target of anything: its own marked shots are
        // discarded with their marks, so a still-flying bullet cannot outlive the body it was fired at.
        ShulkerBullets.forgetActor(member.id());
        ShulkerBullets.forgetTarget(member.id());
        restoreReach(member);
        com.tactical.neoforge.network.ServerPackets.sendUncheckedType(member.entity,
                new PlayerStepPacket(member.state.cell(), List.of(), stepTicks, member.entity.getYRot(), false));
        if (member.entity.isAlive() && member.entity.level() == level && !member.entity.hasDisconnected()) {
            if (battleEnd || !BattleManager.isImmune(member.entity)) snapPlayer(member, member.state.cell());
        }
        BattleEffects.forget(member.entity);
    }

    /**
     * Release every control record that is no longer valid, once per tick.
     *
     * <p>Death, removal and a dimension change are already handled by {@link #removeDeadEnemies()}; what this
     * covers is the relationship itself: an adapter that no longer claims the unit, a controller that changed
     * hands, a controller that is no longer a member, or a kind that is no longer eligible. Without it the
     * queue could wait forever on a unit nobody may order, and a live wolf could stay under a stale owner.</p>
     */
    private void pruneInvalidCompanions() {
        if (finished || ending || members.isEmpty()) return;
        boolean releasedActor = false;
        for (EnemyState state : List.copyOf(enemies.values())) {
            if (state.companionAdapter == null) continue;
            Mob mob = state.mob;
            // The liveness cases belong to removeDeadEnemies, which also advances the turn.
            if (!mob.isAlive() || mob.isRemoved() || mob.level() != level) continue;
            CompanionAdapter adapter = state.companionAdapter;
            String why = null;
            try {
                UUID live = adapter.supports(mob) ? adapter.controllerId(mob) : null;
                if (live == null) why = "no controller";
                else if (!live.equals(state.companionOwner)) why = "controller changed";
                else if (!members.containsKey(live)) why = "controller is not a member";
                else if (!adapter.canJoin(level, mob, live)) why = "no longer eligible";
            } catch (RuntimeException failure) {
                // A broken adapter must not keep the record alive, and must not stop the other candidates.
                Tactical.LOGGER.error("[Tactical] companion eligibility check failed for {}; releasing it",
                        mob.getUUID(), failure);
                why = "adapter failure";
            }
            if (why == null) continue;
            if (mob.getUUID().toString().equals(queue.current())) releasedActor = true;
            enemies.remove(mob.getUUID());
            releaseCompanion(state, false);
            Tactical.LOGGER.info("[Tactical] companion {} released: {}", mob.getUUID(), why);
            journal.record("battle", BattleText.translatable(BattleText.KEY_BATTLE_COMPANION_RELEASED,
                    BattleText.name(mob)));
        }
        if (releasedActor && !finished) {
            if (phase == BattlePhase.COMPANION_TURN) advanceTurn();
            else sendState();
        }
    }

    private void pruneMembers() {
        for (PlayerMember member : List.copyOf(members.values())) {
            // A stable code per exit, so the row's wording is decided at the display boundary only.
            BattleText.Exit exit = null;
            if (!member.entity.isAlive()) exit = BattleText.Exit.DEFEATED;
            else if (member.entity.isRemoved()) exit = BattleText.Exit.REMOVED;
            else if (member.entity.connection != null && member.entity.hasDisconnected()) exit = BattleText.Exit.DISCONNECTED;
            else if (member.entity.level() != level) exit = BattleText.Exit.LEVEL_CHANGED;
            if (exit == null) continue;
            Component reason = BattleText.exitReason(exit);
            removeMember(member, reason);
            if (finished) return;
        }
    }

    /**
     * True when this encounter could still take {@code entity} as a reinforcement right now:
     * same level, inside the zone and the roster is not closed. Membership is not required and
     * not implied - admission stays with the explicit recruitment call.
     */
    public boolean acceptsNewcomer(Entity entity) {
        if (finished || ending || entity == null || entity.isRemoved()) return false;
        if (entity.level() != level) return false;
        return zone.contains(cellOf(entity));
    }

    public boolean isParticipant(Entity entity) {
        if (finished) return false;
        if (entity instanceof ServerPlayer p && members.containsKey(p.getUUID())) {
            PlayerMember member = members.get(p.getUUID());
            return member != null && member.entity == p;
        }
        return entity instanceof Mob mob
                && enemies.containsKey(mob.getUUID()) && enemies.get(mob.getUUID()).mob == mob;
    }

    /** Null denotes a nonparticipant; entity identity matters across respawns/replacements. */
    public BattleSide sideOf(LivingEntity actor) {
        if (!isParticipant(actor)) return null;
        return actor instanceof ServerPlayer ? BattleSide.PLAYER : enemies.get(actor.getUUID()).side;
    }

    /**
     * Unified friendly/hostile decision; every target and friendly-fire rule routes here.
     * Real UUIDs are passed so a future faction policy can resolve actual allegiance
     * instead of only this encounter's default side.
     */
    public BattleRelationPolicy.Relation relationOf(LivingEntity first, LivingEntity second) {
        if (first == null || second == null) return BattleRelationPolicy.Relation.UNRELATED;
        return relations.relationOf(refOf(first), refOf(second));
    }

    private BattleRelationPolicy.CombatantRef refOf(LivingEntity actor) {
        return new BattleRelationPolicy.CombatantRef(actor.getUUID(), sideOf(actor));
    }

    public boolean allied(LivingEntity first, LivingEntity second) {
        return relationOf(first, second) == BattleRelationPolicy.Relation.ALLY;
    }

    /**
     * Friendly-fire and target protection cover the player side only.
     *
     * <p>Two enemy-side actors are on the same side but never "protected allies": vanilla collateral
     * between them (a creeper blast catching another hostile, a hostile retargeting another hostile)
     * must keep working. The identity policy still decides, so a future faction rule can split the
     * player side without touching this call site.</p>
     */
    public boolean protectedAllies(LivingEntity first, LivingEntity second) {
        return sideOf(first) == BattleSide.PLAYER && sideOf(second) == BattleSide.PLAYER
                && relations.allied(refOf(first), refOf(second));
    }

    public boolean opposed(LivingEntity first, LivingEntity second) {
        return relationOf(first, second) == BattleRelationPolicy.Relation.OPPOSED;
    }

    public BattleRelationPolicy relationPolicy() { return relations; }

    /** Replacement point reserved for a later faction/PvP rule set; PvE remains the default. */
    public void relationPolicy(BattleRelationPolicy policy) {
        if (policy != null) this.relations = policy;
    }

    /** Immutable snapshot of living participants, join order first. */
    public List<LivingEntity> participants() {
        if (finished) return List.of();
        List<LivingEntity> result = new ArrayList<>();
        for (PlayerMember member : members.values())
            if (member.entity.isAlive() && !member.entity.isRemoved()) result.add(member.entity);
        for (EnemyState state : enemies.values())
            if (state.mob.isAlive() && !state.mob.isRemoved() && state.mob.level() == level) result.add(state.mob);
        return List.copyOf(result);
    }

    public List<Mob> friendlyParticipants() {
        if (finished) return List.of();
        return enemies.values().stream().filter(state -> state.side == BattleSide.PLAYER
                && state.mob.isAlive() && !state.mob.isRemoved() && state.mob.level() == level)
                .map(state -> state.mob).toList();
    }

    /** Safe, explicit recruitment only. Friendly slots never consume the hostile cap. */
    public boolean tryAddFriendly(Mob mob) {
        return addFriendly(mob, true);
    }

    /**
     * The one friendly admission path, also used by a native split child of a friendly parent.
     *
     * <p>The rules are unchanged: one safe deployment of the whole real body inside this battlefield, one
     * admission transaction, one queue entry, one rollback. {@code announce} only decides whether the journal
     * says a friendly unit joined, because a split's own line already names the birth.</p>
     */
    private boolean addFriendly(Mob mob, boolean announce) {
        if (mob == null || finished || ending || queue.current() == null || members.isEmpty()
                || mob.level() != level || !mob.isAlive() || mob.isRemoved()
                || enemies.containsKey(mob.getUUID()) || enemies.values().stream()
                        .filter(state -> state.side == BattleSide.PLAYER).count() >= BattleParticipation.MAX_FRIENDLIES) return false;
        var safe = deploymentPosition(mob,
                pos -> occupied(new GridPos(pos.getX(), pos.getY(), pos.getZ())),
                pos -> zone.contains(new GridPos(pos.getX(), pos.getY(), pos.getZ())),
                feet -> familyCandidateFits(mob, feet, zone::contains));
        if (safe.isEmpty()) return false;
        Vec3 position = safe.get();
        GridPos cell = new GridPos(net.minecraft.util.Mth.floor(position.x), net.minecraft.util.Mth.floor(position.y), net.minecraft.util.Mth.floor(position.z));
        EnemyState state = admit(mob, cell, position, BattleSide.PLAYER);
        if (state == null) return false;
        try {
            queue.add(mob.getUUID().toString(), TacticalAttributes.chargeRate(mob, state.initiative));
            if (announce) {
                journal.record("battle", BattleText.translatable(BattleText.KEY_BATTLE_FRIENDLY, BattleText.name(mob)));
            }
            sendState();
            return true;
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] friendly recruitment failed for {}; rolling it back",
                    mob.getUUID(), failure);
            queue.remove(mob.getUUID().toString());
            enemies.remove(mob.getUUID());
            restoreAdmission(state);
            try {
                sendState();
            } catch (RuntimeException ignored) {
                // A failed correction must not block the rollback that already happened.
            }
            return false;
        }
    }

    /**
     * Admit one mob into this encounter's roster as a bounded transaction.
     *
     * <p>Shared by {@link #start(boolean)}, {@link #tryAddFriendly(Mob)} and
     * {@link #tryAbsorb(Mob)}, so ownership is claimed in exactly one place and always before the
     * first mutation. A unit already owned by another encounter is refused with no side effect.
     * Any failure after the first mutation restores the unit's own AI/persistence/target/position
     * and releases only the claim this call made, so the caller keeps a clean encounter.</p>
     *
     * @return the admitted state, or null when the claim was refused or the admission rolled back.
     */
    private EnemyState admit(Mob mob, GridPos cell, Vec3 position, BattleSide side) {
        return admit(mob, cell, position, side, false);
    }

    private EnemyState admit(Mob mob, GridPos cell, Vec3 position, BattleSide side, boolean summoned) {
        // A child a native split is still separating belongs to exactly one controlled hand-over: no other path
        // may claim it or sample the temporary flags it is being held with. The birth removes that separation
        // immediately before it calls this method, so its own admission is never refused here.
        if (SlimeSplitLifecycle.isSeparated(mob)) return null;
        // A temporary summon of this encounter belongs to exactly one running cast: only that cast's own registration
        // may take it. A recruitment scan, an absorb, a reinforcement or another encounter's start is refused here,
        // so a marked child can never be adopted by a path that does not own its batch.
        if (summoned != isEncounterSummon(mob)) return null;
        if (!BattleManager.claimActor(this, mob.getUUID())) return null;
        boolean originalNoAi = mob.isNoAi();
        boolean originalPersistenceRequired = mob.isPersistenceRequired();
        Vec3 originalPosition = mob.position();
        LivingEntity originalTarget = mob.getTarget();
        float originalFallDistance = mob.fallDistance;
        // This family borrows three native facts and has to be able to give each of them back exactly: the swimming
        // bit, the raw synched attack-target id and the goal's own charge counter. Taking the snapshot here, before
        // any mutation, is what makes a rolled-back admission the same creature it was.
        GuardianNativePose.Snapshot originalGuardianPose = mob instanceof net.minecraft.world.entity.monster.Guardian g
                ? GuardianNativePose.snapshot(g) : null;
        // Declared outside the transaction so a failed admission can still give the blaze its own charge back.
        boolean originalBlazeCharged = false;
        TacticalWitchAccess.WitchDrink witchDrink = null;
        WitchBrew pendingDrink = null;
        try {
            // A witch can already be mid-drink when she is admitted. Taking it out of vanilla belongs to this
            // admission transaction: nothing may settle it for free on wall-clock time, and if the admission
            // fails the claim is released with it. Only a real vanilla drinking action is ever taken, so a
            // witch holding an axe or a spare bottle is left exactly as she is.
            if (mob instanceof Witch witch) {
                witchDrink = witchAccess(witch).tactical$takeDrink();
                if (witchDrink != null) pendingDrink = WitchBrews.brewOf(witchDrink.potion());
            }
            // A blaze can be admitted while vanilla already has it charged. NoAI only stops the goal that would
            // clear that bit, so the encounter takes the transient state out of the entity here: the only charge
            // shown from now on is this session's own 60 ticks.
            originalBlazeCharged = isBlazeActor(mob) && blazeCharged(mob);
            if (isBlazeActor(mob)) setBlazeCharged(mob, false);
            mob.setNoAi(true);
            mob.setPersistenceRequired();
            mob.getNavigation().stop();
            mob.setDeltaMovement(Vec3.ZERO);
            mob.setTarget(side == BattleSide.HOSTILE ? nearestPlayer(mob) : null);
            mob.setPos(position);
            mob.fallDistance = 0;
            // Fixture-only: fail after the unit has been mutated, so the rollback is observable.
            fault(FaultPoint.ADMISSION);
            int maxAp = TacticalAttributes.maxAp(mob);
            int moveCost = ApCalculator.moveCost(attribute(mob, Attributes.MOVEMENT_SPEED));
            int initiative = ApCalculator.initiative(attribute(mob, Attributes.ATTACK_SPEED),
                    attribute(mob, Attributes.MOVEMENT_SPEED), level.random.nextInt(10));
            EnemyState state = new EnemyState(mob, cell, initialAp(maxAp), maxAp, moveCost, initiative, side,
                    originalNoAi, originalPersistenceRequired, originalPosition, originalTarget, originalFallDistance,
                    originalBlazeCharged);
            state.originalGuardianPose = originalGuardianPose;
            state.witchDrink = witchDrink;
            state.pendingDrink = pendingDrink;
            // One cooldown object per unit, so two witches can never advance each other's drink.
            state.drink = new WitchDrinkCooldown(witchDrinkCooldownTurns());
            enemies.put(mob.getUUID(), state);
            ai.add(mob);
            // The one routing seam this unit's native teleports and its water clock answer to. Installed here,
            // after the transaction succeeded, and released by every exit path below.
            installEndermanHandler(state);
            // The same single commit point for a spider's surface: the node it was really admitted on, plus
            // the pose seam its own tick answers. From here until release, this encounter owns that surface.
            installSpiderState(state);
            // The same single commit point for this family: the node the body was really admitted on, plus the
            // pose seam its own tick answers. From here until release, this encounter owns that body.
            installSlimeState(state);
            // The same single commit point for the water family: the real water position the body was admitted on,
            // plus the motion seam its own tick answers.
            installGuardianState(state);
            // The same single commit point for this family: the attachment the body was admitted on, plus the
            // shell/relocation seam its own tick answers. From here until release, this encounter owns that body.
            installShulkerHandler(state);
            // The same single commit point for the breeze family: the pose and friction flag the body really had,
            // plus the deflection seam its own native code answers. From here until release, this encounter owns
            // that body's charge timeline, its one jump and its own route.
            installBreezeState(state);
            // A caster's own borrowed spell state: a wild evoker can be admitted mid-spell, and from here until
            // release this encounter owns that pose and that goal's counters.
            installEvokerState(state);
            // A wild vex may already carry a charge pose and a slide command of its own: from here until release
            // this encounter owns both, so they are taken out of the entity at admission.
            installVexChargeState(state);
            if (DeveloperTrace.enabled()) {
                // Development trace: which exact unit joined which encounter. Needed because a client
                // mirror cannot tell two same-typed mobs apart.
                Tactical.LOGGER.info("[Tactical] dev-trace admit session={} tick={} phase={} uuid={} tags={} at={} hostiles={}",
                        session.sessionId(), ticks, phase, mob.getUUID(), mob.getTags(),
                        mob.blockPosition(), hostileCount());
            }
            return state;
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] admission failed for {}; rolling this unit back",
                    mob.getUUID(), failure);
            EnemyState partial = enemies.remove(mob.getUUID());
            if (partial != null) restoreAdmission(partial);
            else {
                ai.remove(mob);
                try {
                    restoreUnit(mob, originalNoAi, originalPersistenceRequired, originalPosition, originalTarget,
                            originalFallDistance, originalBlazeCharged);
                } finally {
                    // The native pose comes back even if a target listener threw during the restore above.
                    if (originalGuardianPose != null && mob instanceof net.minecraft.world.entity.monster.Guardian g) {
                        GuardianNativePose.restore(g, originalGuardianPose);
                    }
                }
                if (witchDrink != null && mob instanceof Witch witch) {
                    witchAccess(witch).tactical$restoreDrink(witchDrink);
                }
                BattleManager.releaseActor(this, mob.getUUID());
            }
            if (summoned) throw failure;
            return null;
        }
    }

    /** Fixture-only controlled failure points; each injected point fires exactly once. */
    enum FaultPoint {
        /** Inside admission, after the unit was mutated. */
        ADMISSION,
        /** At the very end of deployment: founder, units, queue and reach are already committed. */
        START_AFTER_ADMISSION,
        /** After a join added the member and moved it to its cell. */
        JOIN_AFTER_MEMBER,
        /** After a join published the enlarged roster to every recipient. */
        JOIN_AFTER_PUBLISH,
        /** Inside the entry bootstrap, after the transition snapshot and before the rest. */
        BOOTSTRAP,
        /** After an absorb was admitted and its zone/reach/queue were committed. */
        ABSORB_AFTER_ADMIT
    }

    private static final java.util.Map<FaultPoint, Integer> FAULTS = new java.util.EnumMap<>(FaultPoint.class);

    /** Fixture-only: throw once at {@code point}, so a rollback path can be proven to run. */
    static void injectFault(FaultPoint point) {
        injectFault(point, 1);
    }

    /** Fixture-only: throw {@code times} at {@code point}, so repeated failures can be proven. */
    static void injectFault(FaultPoint point, int times) {
        if (point != null && times > 0) FAULTS.merge(point, times, Integer::sum);
    }

    /** Fixture-only: how many injected faults are still pending (0 proves they were all consumed). */
    static int pendingFaults() {
        int pending = 0;
        for (int count : FAULTS.values()) pending += count;
        return pending;
    }

    private static void fault(FaultPoint point) {
        Integer remaining = FAULTS.get(point);
        if (remaining == null || remaining <= 0) return;
        if (remaining == 1) FAULTS.remove(point); else FAULTS.put(point, remaining - 1);
        throw new IllegalStateException("injected " + point + " fault");
    }

    /**
     * Give back one admitted unit: its own AI/persistence/target/position, its roster slot, its
     * effect clocks and its ownership claim. Used for admission/start rollbacks only.
     */
    private void restoreAdmission(EnemyState state) {
        if (state == null || state.mob == null) return;
        ai.remove(state.mob);
        releaseEndermanState(state);
        releaseSpiderState(state);
        releaseSlimeState(state);
        releaseGuardianState(state);
        // A caster's cast belongs to this encounter's control: a rolled-back admission gives the wild spell state
        // back exactly as it found it.
        releaseEvokerState(state);
        // The same for a body whose own charge this encounter took: a rolled-back admission leaves no charge flag,
        // no wanted point and no velocity of this encounter's behind.
        releaseVexChargeState(state);
        // A shell gives back its own native pose as well: the attach face and the raw peek this encounter wrote
        // are exactly what makes a rolled-back admission the same creature it was.
        shulkers.restore(state);
        // A breeze gives back the pose and the friction flag it was admitted with, and never a position this
        // encounter never wrote.
        releaseBreezeState(state);
        motion.release(state.mob.getUUID());
        ShulkerBullets.forgetActor(state.mob.getUUID());
        try {
            restoreUnit(state.mob, state.originalNoAi, state.originalPersistenceRequired,
                    state.originalPosition, state.originalTarget, state.originalFallDistance,
                    state.originalBlazeCharged);
        } finally {
            // Exactly the saved values: a moving bit that was true stays true, and the raw attack-target id is written
            // from the accessor instead of being guessed from the mob's target.
            if (state.originalGuardianPose != null
                    && state.mob instanceof net.minecraft.world.entity.monster.Guardian guardian) {
                GuardianNativePose.restore(guardian, state.originalGuardianPose);
            }
        }
        // A rolled-back admission never charged for the drink it froze, so the unit gets it back untouched.
        if (state.witchDrink != null && state.mob instanceof Witch witch) {
            witchAccess(witch).tactical$restoreDrink(state.witchDrink);
        }
        state.witchDrink = null;
        state.pendingDrink = null;
        BattleManager.releaseActor(this, state.mob.getUUID());
    }

    /** Put one unit's own state back; touches nothing else in the world. */
    private void restoreUnit(Mob mob, boolean originalNoAi, boolean originalPersistenceRequired,
                             Vec3 originalPosition, LivingEntity originalTarget, float originalFallDistance,
                             boolean originalBlazeCharged) {
        BattleEffects.forget(mob);
        mob.getNavigation().stop();
        // A failed admission gives the entity back its own transient charge bit, because this encounter never
        // owned it long enough to keep it.
        if (isBlazeActor(mob)) setBlazeCharged(mob, originalBlazeCharged);
        mob.setNoAi(originalNoAi);
        // Vanilla has no "set false"; the accessor restores the exact original flag in both
        // directions, so a rolled-back unit is not left permanently persistent.
        ((com.tactical.neoforge.mixin.BattleMobPersistenceAccess) mob)
                .tactical$persistenceRequired(originalPersistenceRequired);
        mob.setTarget(originalTarget);
        mob.setDeltaMovement(Vec3.ZERO);
        mob.fallDistance = originalFallDistance;
        if (originalPosition != null) mob.setPos(originalPosition.x, originalPosition.y, originalPosition.z);
    }

    int hostileCount() {
        return (int) enemies.values().stream().filter(state -> state.side == BattleSide.HOSTILE
                && state.mob.isAlive() && !state.mob.isRemoved() && state.mob.level() == level).count();
    }

    /** Hostile roster limit for this encounter; the only threshold isolation and refill share. */
    int hostileCapacity() {
        return participantCap;
    }

    /** True while a further hostile would be refused; used by the contact-push guard. */
    boolean hostileAtCap() {
        return hostileCount() >= participantCap;
    }

    /** True when this encounter is currently holding {@code mob} outside the battlefield. */
    boolean holdsOutside(Mob mob) {
        return isolation.suppresses(mob);
    }

    /** How many units this encounter is currently holding out; diagnostics and tests only. */
    int heldCount() {
        return isolation.size();
    }

    /** The split lifecycle this encounter owns; the native hooks find it through this. */
    SlimeSplitLifecycle splits() {
        return splits;
    }

    /** The roster entry that really holds this exact body, or null. Never a same-UUID stranger. */
    EnemyState stateOf(Mob mob) {
        if (mob == null) return null;
        EnemyState state = enemies.get(mob.getUUID());
        return state != null && state.mob == mob ? state : null;
    }

    /** True when this encounter already holds this exact body as a participant. */
    boolean ownsChild(Mob mob) {
        return stateOf(mob) != null;
    }

    /** True while a native split this encounter is owed has not been settled yet. */
    boolean splitPending() {
        return splits.pending();
    }

    /** True while this encounter is closing; no admission, no split hand-over and no wait may start. */
    boolean ending() {
        return ending;
    }

    /**
     * True when this encounter must keep {@code mob} off its members by physical contact.
     *
     * <p>Hostility is deliberately <em>not</em> part of this test. A refused attacker is usually an
     * {@code Enemy}, but a neutral or plain mob can displace a participant just as well by collision,
     * so the collision rule covers every unowned mob while the roster is full. Callers
     * ({@link BattleContactGuard#isolationFor}) already exclude participants, players and any unit
     * another encounter owns.</p>
     *
     * <p>A split child this encounter refused is the one other case: there the roster may well have room and
     * still no legal place for that body, so the exclusion itself - not the fullness - is what keeps it away
     * from the members until it can be taken.</p>
     */
    boolean protectsFromContact(Mob mob) {
        if (finished || ending || mob == null) return false;
        if (isolation.holdsSplitChild(mob)) return true;
        // Fullness is the only other switch. A stale exclusion entry must never outlive the fullness
        // that created it: the instant a slot frees, ordinary contact and recruitment resume.
        return IsolationPolicy.holdsWhileFull(hostileCount(), participantCap);
    }

    /**
     * Exit path for an attack that admission had to refuse. Never evicts while a slot is free:
     * then the ordinary absorb/refill rules own the mob.
     */
    public void isolateIntruder(Mob mob) {
        if (finished || ending || mob == null) return;
        if (hostileCount() < participantCap) return;
        isolation.offer(this, mob);
    }

    int tickCount() {
        return ticks;
    }

    public boolean isActorTurn(LivingEntity actor) {
        return !ending && actor != null && isParticipant(actor) && actor.isAlive() && !actor.isRemoved()
                && actor.level() == level && actor.getUUID().toString().equals(queue.current());
    }

    public boolean isBusy() {
        return anyPlayerMoving() || enemyMoving || rangedBusy() || witchDrinking() || terrainFall.busy()
                || splits.pending() || guardianBeamBusy() || evokerFangsBusy() || evokerSummonBusy()
                || vexChargeBusy() || motion.busy() || breezes.busy();
    }

    /**
     * Whether this member may change its own growth profile right now.
     *
     * <p>Being a participant no longer forbids it: what forbids it is not being able to act. The condition is
     * the same one every other command of this encounter uses - this player is the acting member of a player
     * turn and nothing is in flight (no movement, no projectile, no fall, no enemy action). A waiting member, an
     * enemy turn and an action already underway are all refused; viewing the page is never affected.</p>
     *
     * <p>It is a query, not a transaction: nothing here spends a point, opens a turn or moves the queue. The
     * growth transaction itself stays in {@code ProgressionService}, which asks this question once.</p>
     */
    public boolean allowsCharacterMutation(ServerPlayer player) {
        if (finished || ending || player == null) return false;
        PlayerMember member = members.get(player.getUUID());
        if (member == null || member.entity != player) return false;
        if (!player.isAlive() || player.isRemoved() || player.level() != level) return false;
        if (phase != BattlePhase.PLAYER_TURN) return false;
        if (!isActorTurn(player)) return false;
        return !isBusy();
    }

    /**
     * Republishes what a committed allocation changed, without starting a turn.
     *
     * <p>A point of endurance moves this member's real max AP and charge rate, and a point of vigor or mind
     * moves the max health or MP every participant can already see. The caps, the clamp and the queue rate are
     * therefore re-read through the same refresh the turn flow uses, and the encounter publishes its normal
     * snapshot. Nothing is granted: AP is never raised to a new maximum (only clamped down to a lowered one),
     * no recovery is applied, no turn is started and no other member's resources are touched.</p>
     */
    public void refreshGrowth(ServerPlayer player) {
        if (finished || player == null) return;
        PlayerMember member = members.get(player.getUUID());
        if (member == null || member.entity != player) return;
        refreshTacticalAttributes();
        sendState();
    }

    private boolean anyPlayerMoving() {
        for (PlayerMember member : members.values()) if (member.state.moving()) return true;
        return false;
    }

    public int actorAp(LivingEntity actor) {
        if (sideOf(actor) == null) return 0;
        return actor instanceof ServerPlayer p ? memberState(p).ap() : enemies.get(actor.getUUID()).ap;
    }

    /** How many successful paid actions that actor has taken this own turn: the surcharge clock, read-only. */
    public int actorPaidActions(LivingEntity actor) {
        if (sideOf(actor) == null) return 0;
        return actor instanceof ServerPlayer p ? memberState(p).paidActions()
                : enemies.get(actor.getUUID()).paidActions;
    }

    /** The height this encounter is holding that body at, or {@code null} when it owns no hold of it. */
    @javax.annotation.Nullable
    public Double heldHeight(LivingEntity body) {
        return body == null ? null : motion.heldY(body.getUUID());
    }

    /** Whether that actor really holds a slot in this encounter's own turn track. */
    public boolean hasTurnSlot(LivingEntity actor) {
        return actor != null && queue.order().contains(actor.getUUID().toString());
    }

    public int quoteActorActionCost(LivingEntity actor, int base, boolean ramp) {
        if (base < 0 || sideOf(actor) == null) return Integer.MAX_VALUE;
        int paid = actor instanceof ServerPlayer p ? memberState(p).paidActions() : enemies.get(actor.getUUID()).paidActions;
        return ramp ? quote(base, paid) : base;
    }

    /** Called once by a successful authoritative action; quoting has no side effects. */
    public boolean spendActorAction(LivingEntity actor, int quotedCost, boolean countPaid) {
        if (!isActorTurn(actor) || isBusy() || quotedCost < 0 || actorAp(actor) < quotedCost) return false;
        if (actor instanceof ServerPlayer p) {
            PlayerParticipant state = memberState(p);
            if (countPaid) state.commitPaidAction(quotedCost);
            else state.ap(state.ap() - quotedCost);
        } else {
            EnemyState state = enemies.get(actor.getUUID());
            state.ap -= quotedCost;
            if (countPaid) state.paidActions++;
        }
        return true;
    }

    /** Roll back one reserved action after a cancelled native effect; never refill above cap. */
    public void refundActorAction(LivingEntity actor, int amount, boolean countedPaid) {
        if (finished || sideOf(actor) == null || amount < 0) return;
        if (actor instanceof ServerPlayer p) {
            memberState(p).refund(amount, countedPaid);
        } else {
            EnemyState state = enemies.get(actor.getUUID());
            state.ap = (int) Math.min(state.maxAp, (long) state.ap + amount);
            if (countedPaid) state.paidActions = Math.max(0, state.paidActions - 1);
        }
    }

    /** Reconcile committed external effects without automatically ending the acting player's turn. */
    public void resolveExternalAction(LivingEntity actor) {
        if (finished || !isParticipant(actor)) return;
        actionCount++;
        removeDeadEnemies();
        if (!finished) sendState();
    }

    /**
     * Nearest legal opposing actor; ties break on UUID so multi-target choice is deterministic.
     * Legality is the identity-bearing relation strategy, never a hard-coded side comparison.
     */
    public LivingEntity primaryOpponent(Mob actor) {
        BattleSide side = sideOf(actor);
        if (side == null) return null;
        // Historical target pools are part of the frozen behaviour: an enemy-side actor hunts real
        // players and must never chase a friendly NPC, while an allied NPC hunts enemy-side mobs and
        // never a player. Legality inside the pool still comes from the identity-bearing policy, so a
        // replaced relation policy does apply to target selection.
        if (side == BattleSide.HOSTILE) return nearestOpposedPlayer(actor);
        return nearestOpposedEnemy(actor);
    }

    private LivingEntity nearestOpposedPlayer(Mob actor) {
        LivingEntity best = null;
        double bestDistance = Double.MAX_VALUE;
        String bestId = null;
        for (PlayerMember member : members.values()) {
            ServerPlayer p = member.entity;
            if (!p.isAlive() || p.isRemoved() || p.level() != level) continue;
            PlayerParticipant state = memberState(p);
            if (state == null || !zone.contains(state.cell())) continue;
            if (!opposed(actor, p)) continue;
            double distance = p.distanceToSqr(actor);
            String id = p.getUUID().toString();
            if (distance < bestDistance || (distance == bestDistance && (bestId == null || id.compareTo(bestId) < 0))) {
                best = p;
                bestDistance = distance;
                bestId = id;
            }
        }
        // Controlled companions are legal targets too, otherwise a companion's guard would never be used.
        // The older automatic friendly mobs are not in this pool, so their behaviour is unchanged.
        for (EnemyState state : enemies.values()) {
            Mob mob = state.mob;
            if (state.companionAdapter == null || mob == actor) continue;
            if (!mob.isAlive() || mob.isRemoved() || mob.level() != level) continue;
            if (!zone.contains(state.cell)) continue;
            if (!opposed(actor, mob)) continue;
            double distance = mob.distanceToSqr(actor);
            String id = mob.getUUID().toString();
            if (distance < bestDistance || (distance == bestDistance && (bestId == null || id.compareTo(bestId) < 0))) {
                best = mob;
                bestDistance = distance;
                bestId = id;
            }
        }
        return best;
    }

    private LivingEntity nearestOpposedEnemy(Mob actor) {
        return enemies.values().stream()
                .map(state -> state.mob)
                .filter(mob -> mob != actor && mob.isAlive() && !mob.isRemoved() && mob.level() == level)
                .filter(mob -> opposed(actor, mob))
                .min(Comparator.comparingDouble((Mob mob) -> mob.distanceToSqr(actor))
                        .thenComparing(mob -> mob.getUUID().toString()))
                .orElse(null);
    }

    /** Closest living member inside the zone; equal distances resolve by UUID, never by iteration order. */
    private ServerPlayer nearestPlayer(Mob actor) {
        return members.values().stream()
                .map(member -> member.entity)
                .filter(p -> p.isAlive() && !p.isRemoved() && p.level() == level)
                .filter(p -> {
                    PlayerParticipant state = memberState(p);
                    return state != null && zone.contains(state.cell());
                })
                .min(Comparator.comparingDouble((ServerPlayer p) -> p.distanceToSqr(actor))
                        .thenComparing(p -> p.getUUID().toString()))
                .orElse(null);
    }

    /** UUID of the actor the turn track currently points at; null when the queue is empty. */
    public UUID currentActorId() {
        String current = queue.current();
        return current == null ? null : UUID.fromString(current);
    }

    /** Authoritative tactical feet cell; null for entities outside this encounter. */
    public GridPos currentActorCell(LivingEntity actor) {
        return sideOf(actor) == null ? null : participantCell(actor);
    }

    /** Face a validated native action and synchronize that actor's rendered frame. */
    public void faceActorTowards(LivingEntity caster, GridPos target) {
        if (target == null || !isParticipant(caster)) return;
        faceDirection(caster, target);
        if (caster instanceof ServerPlayer p) sendPlayerMotion(member(p), List.of());
    }

    private GridPos participantCell(LivingEntity actor) {
        if (actor instanceof ServerPlayer p) {
            PlayerParticipant state = memberState(p);
            return state == null ? null : state.cell();
        }
        EnemyState state = actor == null ? null : enemies.get(actor.getUUID());
        return state != null && state.mob == actor ? state.cell : null;
    }

    private PlayerParticipant memberState(ServerPlayer player) {
        PlayerMember member = player == null ? null : members.get(player.getUUID());
        return member != null && member.entity == player ? member.state : null;
    }

    private PlayerMember member(ServerPlayer player) {
        PlayerMember member = player == null ? null : members.get(player.getUUID());
        return member != null && member.entity == player ? member : null;
    }

    /**
     * Pull an outside attacker into the battle: expand the zone to cover it and
     * add it to the turn queue. Only hostile mobs can be absorbed.
     */
    public boolean tryAbsorb(Mob mob) {
        return absorbHostile(mob, true);
    }

    /**
     * Take one native split child into this encounter as a reinforcement.
     *
     * <p>Nothing about the admission rules changes - the body is proved on a legal deployment, the battlefield
     * grows over its whole body and never over another encounter, the transaction rolls back cleanly and the
     * queue gets exactly one entry. Only two things are different from an outside attacker: the faction comes
     * from the parent (a friendly parent's child is never turned into an enemy), and the child does not have to
     * be hunting a member, because it was born into this fight rather than walking into it.</p>
     *
     * <p>{@code false} is a refusal, not a failure: the caller keeps the child in the world and hands it to the
     * exclusion, which is where the existing "no legal place" answer already lives. Nothing here inherits the
     * parent's AP, initiative, skill, equipment or controller - a newborn unit is a new unit.</p>
     */
    boolean tryAdmitSplitChild(Mob child, BattleSide side) {
        if (child == null || finished || ending || members.isEmpty()) return false;
        if (child.level() != level || !child.isAlive() || child.isRemoved()) return false;
        if (enemies.containsKey(child.getUUID()) || BattleManager.ownerOf(child.getUUID()) != null) return false;
        if (side == BattleSide.PLAYER) return addFriendly(child, false);
        if (!isHostile(child)) return false;
        return absorbHostile(child, false);
    }

    /**
     * Keep a split child this encounter cannot take out of its members' way.
     *
     * <p>The child itself is never deleted, never moved to an illegal cell, never re-timed and never left with
     * a borrowed flag: the exclusion only clears the relationship with this encounter's members and, when the
     * terrain allows it, places the body outside every battlefield. A free roster slot with no legal foot
     * surface is exactly the case the old cap-only hand-off could not express, which is why the child is
     * handed over with its own reason instead of pretending the roster is full.</p>
     */
    void handOffSplitChild(Mob child, BattleSide side) {
        if (child == null || finished || ending) return;
        isolation.holdSplitChild(this, child, side);
    }

    /**
     * Retry an excluded split child once it legally fits the battlefield it was born into.
     *
     * <p>Deliberately the same transaction without a growing battlefield: a child the exclusion had to place
     * outside is not allowed to pull the players' battlefield after it. If it cannot fit where the encounter
     * already is, it stays held and is released when the encounter ends.</p>
     */
    boolean retrySplitChild(Mob child, BattleSide side) {
        if (child == null || finished || ending || members.isEmpty()) return false;
        if (child.level() != level || !child.isAlive() || child.isRemoved()) return false;
        if (enemies.containsKey(child.getUUID()) || BattleManager.ownerOf(child.getUUID()) != null) return false;
        boolean taken = side == BattleSide.PLAYER ? addFriendly(child, false)
                : admitHostile(child, false, false);
        if (taken) splits.noteRetake(child);
        return taken;
    }

    private boolean absorbHostile(Mob mob, boolean requireHostile) {
        return admitHostile(mob, requireHostile, true);
    }

    /**
     * The one hostile admission transaction, with or without a battlefield that grows to cover the body.
     *
     * <p>An outside attacker is judged against the battlefield it would really get: the zone grows over its own
     * whole body and never over another live encounter's space. A split child's second attempt is the same
     * transaction without that growth, because a body the exclusion had to place outside the battlefield must
     * not drag the battlefield thirty blocks after it - it joins when it legally fits the one it was born into,
     * and otherwise stays held until this encounter ends.</p>
     */
    private boolean admitHostile(Mob mob, boolean requireHostile, boolean growZone) {
        if (mob == null || finished || ending || members.isEmpty() || !hasUnprotectedMember()
                || mob.level()!=level
                || !mob.isAlive() || mob.isRemoved() || hostileCount()>=participantCap
                || enemies.containsKey(mob.getUUID()) || (requireHostile && !isHostile(mob))) {
            return false;
        }
        // The candidate is judged against the battlefield it would really get: a wide body is only taken when
        // its whole self fits the grown zone, and the zone is never grown beyond the body's own feet cell just
        // to swallow whatever stands next to it.
        var safe = growZone
                ? deploymentPosition(mob,
                        pos->occupied(new GridPos(pos.getX(),pos.getY(),pos.getZ())),pos->true,
                        feet->familyCandidateFits(mob, feet, grownZone(mob, feet)))
                : deploymentPosition(mob,
                        pos->occupied(new GridPos(pos.getX(),pos.getY(),pos.getZ())),
                        pos->zone.contains(new GridPos(pos.getX(),pos.getY(),pos.getZ())),
                        feet->familyCandidateFits(mob, feet, zone::contains));
        if(safe.isEmpty()) return false;
        Vec3 position=safe.get();
        GridPos cell=new GridPos(net.minecraft.util.Mth.floor(position.x),net.minecraft.util.Mth.floor(position.y),net.minecraft.util.Mth.floor(position.z));
        // Growing this battlefield must cover the whole body it is about to grant - a wide body is not its feet
        // cell - and it must never swallow another live encounter's space. The whole check runs on the would-be
        // zone, before anything changes.
        BattleZone expanded = !growZone ? zone
                : SlimeGround.supports(mob) || GuardianMovement.supports(mob)
                        ? grownToBody(mob, position, zone.including(cell))
                        : zone.including(cell);
        // The feet cell is never proof that a wide body is inside the battlefield it was granted; the whole body
        // is asked against the battlefield that would be committed.
        if (!familyCandidateFits(mob, position, expanded::contains)) return false;
        if (BattleManager.zoneConflicts(this, expanded)) return false;

        // Admission is the only step that can still refuse (a unit already owned elsewhere, or a
        // rolled-back admission). It runs before the zone, reach and queue change, so a refusal
        // leaves this encounter exactly as it was.
        EnemyState state = admit(mob, cell, position, BattleSide.HOSTILE);
        if (state == null) return false;
        // Everything after the admission is committed together, so a failure here gives back the
        // grown battlefield, the extended reach, the queue entry and the admitted unit itself.
        BattleZone previousZone = zone;
        int previousRadius = zoneRadius;
        try {
            zone = expanded;
            zoneRadius = zone.radius();
            extendReachAll();
            queue.add(mob.getUUID().toString(), TacticalAttributes.chargeRate(mob, state.initiative));
            message(BattleText.translatable(BattleText.KEY_ENEMY_JOINED, BattleText.name(mob)));
            sendState();
            // Fixture-only failure point: the absorb is fully committed at this line.
            fault(FaultPoint.ABSORB_AFTER_ADMIT);
            return true;
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] absorb failed for {}; rolling this absorb back",
                    mob.getUUID(), failure);
            queue.remove(mob.getUUID().toString());
            enemies.remove(mob.getUUID());
            zone = previousZone;
            zoneRadius = previousRadius;
            try {
                extendReachAll();
            } catch (RuntimeException ignored) {
                // A rollback must not stop halfway on a secondary failure.
            }
            restoreAdmission(state);
            try {
                journal.record("battle", BattleText.translatable(BattleText.KEY_ENEMY_JOIN_ROLLED_BACK));
            } catch (RuntimeException ignored) {
                // Journal delivery is best-effort here.
            }
            // The clients may already have seen the grown battlefield and the extra unit; the
            // corrective snapshot is the last thing they are told, after the state is authoritative.
            try {
                sendState();
            } catch (RuntimeException ignored) {
                // A failed correction must not block the rollback that already happened.
            }
            return false;
        }
    }

    /** Flee grace: while every living member is protected no new hostile may be absorbed. */
    private boolean hasUnprotectedMember() {
        for (PlayerMember member : members.values()) {
            if (member.entity.isAlive() && !BattleManager.isImmune(member.entity)) return true;
        }
        return false;
    }

    /** Vanilla pick range is ~4.5 blocks; the grid needs to be clickable much further out. */
    private void extendReachAll() {
        for (PlayerMember member : members.values()) extendReach(member);
    }

    private void extendReach(PlayerMember member) {
        extend(member.entity, Attributes.BLOCK_INTERACTION_RANGE, zoneRadius + 16.0D);
        extend(member.entity, Attributes.ENTITY_INTERACTION_RANGE, zoneRadius + 8.0D);
    }

    private void extend(ServerPlayer player,
                        net.minecraft.core.Holder<net.minecraft.world.entity.ai.attributes.Attribute> attribute,
                        double amount) {
        var instance = player.getAttribute(attribute);
        if (instance == null) {
            return;
        }
        instance.removeModifier(REACH_MODIFIER);
        instance.addTransientModifier(new AttributeModifier(
                REACH_MODIFIER, amount, AttributeModifier.Operation.ADD_VALUE));
    }

    private void restoreReach(PlayerMember member) {
        for (var attribute : List.of(Attributes.BLOCK_INTERACTION_RANGE, Attributes.ENTITY_INTERACTION_RANGE)) {
            var instance = member.entity.getAttribute(attribute);
            if (instance != null) {
                instance.removeModifier(REACH_MODIFIER);
            }
        }
    }

    // ------------------------------------------------------------------
    // stamped player intents
    // ------------------------------------------------------------------

    /**
     * Resolve the real connection identity and the frozen session/turn stamp.
     *
     * <p>Nothing in a payload can name an actor: the {@code ServerPlayer} comes from the
     * connection context, must be this exact member instance, and its request must belong
     * to the live session and the live turn generation. Rejections mutate no state.</p>
     */
    private PlayerMember authorize(ServerPlayer actor, ActionStamp stamp) {
        if (finished || ending || actor == null || stamp == null) return null;
        if (!session.accepts(stamp)) return null;
        PlayerMember member = members.get(actor.getUUID());
        if (member == null || member.entity != actor) return null;
        if (!actor.isAlive() || actor.isRemoved() || actor.level() != level) return null;
        return member;
    }

    private boolean canAct(PlayerMember member) {
        return !finished && phase == BattlePhase.PLAYER_TURN && !member.state.moving()
                && isActorTurn(member.entity) && !isBusy();
    }

    private PlayerMember authorizeActing(ServerPlayer actor, ActionStamp stamp) {
        PlayerMember member = authorize(actor, stamp);
        return member != null && canAct(member) ? member : null;
    }

    /**
     * The companion the connected player is allowed to command right now, or null.
     *
     * <p>Nothing in a payload names the actor: the requester comes from the connection, must be this exact
     * member instance, and the acting slot must be a companion that resolves to this requester - first from
     * the control record made at recruitment, then again from the adapter's live controller answer, so a
     * companion that changed hands mid-battle stops answering to its previous owner. Every other gate the
     * player's own orders pass (live session stamp, turn epoch, alive, this level, nothing in flight) is
     * re-applied here, so a companion order can never be cheaper than an own-body order.</p>
     */
    private EnemyState authorizeCompanion(ServerPlayer requester, ActionStamp stamp) {
        if (finished || ending || requester == null || stamp == null) return null;
        if (!session.accepts(stamp)) return null;
        PlayerMember member = members.get(requester.getUUID());
        if (member == null || member.entity != requester) return null;
        if (!requester.isAlive() || requester.isRemoved() || requester.level() != level) return null;
        if (phase != BattlePhase.COMPANION_TURN) return null;
        EnemyState state = actingCompanion();
        if (state == null || !requester.getUUID().equals(state.companionOwner)) return null;
        // Liveness is checked here, not left to the next battle tick: a dead, removed or dimension-changed
        // companion must refuse this order instead of charging for it.
        Mob pet = state.mob;
        if (!pet.isAlive() || pet.isRemoved() || pet.level() != level) return null;
        if (isBusy()) return null;
        // live re-resolution: the adapter owns "who controls this mob", the battle only holds the record
        CompanionAdapter adapter = state.companionAdapter;
        if (adapter == null || !adapter.supports(state.mob)) return null;
        return requester.getUUID().equals(adapter.controllerId(state.mob)) ? state : null;
    }

    /** The companion that owns the acting slot, or null while the slot belongs to a player or a hostile. */
    private EnemyState actingCompanion() {
        String current = queue.current();
        if (current == null) return null;
        EnemyState state = enemies.get(UUID.fromString(current));
        if (state == null || state.companionAdapter == null || state.side != BattleSide.PLAYER) return null;
        // The projection and every order resolve through this: a stale record for a dead or unloaded unit
        // must never become "the actor this player commands".
        Mob pet = state.mob;
        if (!pet.isAlive() || pet.isRemoved() || pet.level() != level) return null;
        return state;
    }

    public boolean tryMove(ServerPlayer actor, ActionStamp stamp, GridPos target) {
        PlayerMember member = authorizeActing(actor, stamp);
        if (member != null) return tryMove(member, target);
        EnemyState companion = authorizeCompanion(actor, stamp);
        return companion != null && companionMove(companion, target);
    }

    private boolean tryMove(PlayerMember member, GridPos target) {
        PlayerParticipant state = member.state;
        if (!zone.contains(target) || occupied(target) || !LevelGridWorld.isStandable(level,target.x(),target.y(),target.z())) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_MOVE_TARGET)); return false;
        }
        MovementRoutes.Options options = movementOptions(member, target);
        if (options.choice()) {
            PlayerParticipant.PendingMove offer = new PlayerParticipant.PendingMove(UUID.randomUUID(), state.cell(),
                    target, level.getGameTime()+1200, options.walk().size()*state.moveCost());
            state.pendingMove(offer);
            journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_OFFER,
                    offer.walkCost(), state.moveCost()));
            com.tactical.neoforge.network.ServerPackets.sendUncheckedType(member.entity,
                    new MoveChoiceOfferPacket(offer.token(),target,
                        offer.walkCost(),state.moveCost(),state.cell().y()-target.y()));
            return true;
        }
        if (!options.walk().isEmpty()) return startPlayerMove(member, options.walk(),false);
        if (!options.drop().isEmpty()) return startPlayerMove(member, options.drop(),true);
        reject(BattleText.translatable(BattleText.KEY_REJECT_NO_ROUTE));
        return false;
    }

    private MovementRoutes.Options movementOptions(PlayerMember member, GridPos target) {
        PlayerParticipant state = member.state;
        int budget=state.moveCost()<=0?0:state.ap()/state.moveCost();
        return MovementRoutes.plan(navigator,state.cell(),target,this::passable,
                (from,to)->DropClearance.canDrop(level,member.entity,from,to,
                        intConfig(TacticalConfig.INSTANCE.maxDropHeight,8),zone::contains),budget,
                (from,to)->DropClearance.canStep(level,member.entity,from,to,zone::contains));
    }

    /** Fixture entry point: only the acting member of this encounter can move. */
    public boolean tryMove(GridPos target) {
        PlayerMember acting = actingMember();
        return acting != null && canAct(acting) && tryMove(acting, target);
    }

    public MovementRoutes.Options movementOptions(GridPos target) {
        PlayerMember acting = actingMember();
        return acting == null ? null : movementOptions(acting, target);
    }

    public void chooseMove(ServerPlayer actor, ActionStamp stamp, UUID token, int mode) {
        PlayerMember member = authorize(actor, stamp);
        if (member == null) return;
        PlayerParticipant state = member.state;
        PlayerParticipant.PendingMove offer = state.pendingMove();
        if (offer==null || !offer.token().equals(token)) { reject(BattleText.translatable(BattleText.KEY_REJECT_PENDING_MOVE)); return; }
        state.pendingMove(null);
        if(mode==-1) { journal.record("move",BattleText.translatable(BattleText.KEY_MOVE_CANCELLED)); return; }
        if(!canAct(member) || !offer.from().equals(state.cell()) || level.getGameTime()>offer.expires()
                || (mode!=0 && mode!=1)) { reject(BattleText.translatable(BattleText.KEY_REJECT_MOVE_STALE)); return; }
        // Terrain, occupied cells, AP and zone may all change while the choice is visible.
        MovementRoutes.Options current=movementOptions(member,offer.target());
        List<GridPos> path=mode==1?current.drop():current.walk();
        if(path.isEmpty()) { reject(BattleText.translatable(BattleText.KEY_REJECT_ROUTE_GONE)); return; }
        if(mode==0 && path.size()*state.moveCost()!=offer.walkCost()) { reject(BattleText.translatable(BattleText.KEY_REJECT_ROUTE_COST)); return; }
        startPlayerMove(member,path,mode==1);
    }

    /** Legacy single-member entry point for internal fixtures; network paths must use the stamped form. */
    public void chooseMove(UUID token,int mode) {
        PlayerMember acting = actingMember();
        if (acting == null) return;
        PlayerParticipant.PendingMove offer = acting.state.pendingMove();
        if (offer == null || !offer.token().equals(token)) { reject(BattleText.translatable(BattleText.KEY_REJECT_PENDING_MOVE)); return; }
        acting.state.pendingMove(null);
        if (mode == -1) { journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_CANCELLED)); return; }
        if (!canAct(acting) || !offer.from().equals(acting.state.cell()) || level.getGameTime() > offer.expires()
                || (mode != 0 && mode != 1)) { reject(BattleText.translatable(BattleText.KEY_REJECT_MOVE_STALE)); return; }
        MovementRoutes.Options current = movementOptions(acting, offer.target());
        List<GridPos> path = mode == 1 ? current.drop() : current.walk();
        if (path.isEmpty()) { reject(BattleText.translatable(BattleText.KEY_REJECT_ROUTE_GONE)); return; }
        if (mode == 0 && path.size() * acting.state.moveCost() != offer.walkCost()) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_ROUTE_COST)); return;
        }
        startPlayerMove(acting, path, mode == 1);
    }

    private boolean startPlayerMove(PlayerMember member, List<GridPos> path, boolean drop) {
        PlayerParticipant state = member.state;
        int unit = state.moveCost();
        int cost = path.size() * unit;
        if(path.isEmpty()||cost>state.ap()) { reject(BattleText.translatable(BattleText.KEY_AP_NOT_ENOUGH)); return false; }
        state.pendingMove(null);
        int dropTicks = Math.max(8,(state.cell().y()-path.get(0).y())*3);
        state.ap(state.ap()-cost);
        state.beginMove(path, drop, stepTicks, dropTicks);
        actionCount++;
        journal.record("move", BattleText.translatable(
                drop ? BattleText.KEY_MOVE_DROP : BattleText.KEY_MOVE_WALK,
                BattleText.name(member.name()),
                // Grid coordinates are data, not wording: they stay literal and identical in both languages.
                BattleText.literal(state.cell().toString()),
                BattleText.literal(path.get(path.size()-1).toString()), cost));
        sendState(); sendPlayerMotion(member, path);
        return true;
    }

    public void tryAttack(ServerPlayer actor, ActionStamp stamp, UUID targetId) {
        PlayerMember member = authorizeActing(actor, stamp);
        if (member != null) {
            tryAttack(member, targetId);
            return;
        }
        EnemyState companion = authorizeCompanion(actor, stamp);
        if (companion != null) companionAttack(companion, targetId);
    }

    private void tryAttack(PlayerMember member, UUID targetId) {
        if (finished || member.state.moving() || rangedBusy()) return;
        EnemyState enemy = enemies.get(targetId);
        if (enemy == null || !enemy.mob.isAlive() || !opposed(member.entity, enemy.mob)) {
            return;
        }
        int kind = weaponKind(member.entity);
        if (kind == 0) {
            tryMeleeAttack(member, enemy);
        } else {
            tryRangedAttack(member, enemy, kind);
        }
    }

    /** Legacy single-member entry point for internal fixtures. */
    public void tryAttack(UUID targetId) {
        PlayerMember acting = actingMember();
        if (acting == null || !canAct(acting)) return;
        tryAttack(acting, targetId);
    }

    private void tryMeleeAttack(PlayerMember member, EnemyState enemy) {
        PlayerParticipant state = member.state;
        if (!inMeleeRange(state.cell(), enemy.cell) && !targetBodyAdjacent(state.cell(), enemy.mob)) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_MELEE_RANGE));
            return;
        }
        int cost = currentMeleeCost(member);
        if (state.ap() < cost) {
            reject(BattleText.translatable(BattleText.KEY_AP_NOT_ENOUGH));
            return;
        }
        if (!meleeLineOfSight(member.entity, state.cell(), enemy)) { reject(BattleText.translatable(BattleText.KEY_REJECT_BLOCKED)); return; }
        faceDirection(member.entity, enemy.cell);
        sendPlayerMotion(member, List.of());
        journal.record("attack", BattleText.translatable(BattleText.KEY_ATTACK_MELEE,
                BattleText.name(member.name()), BattleText.name(enemy.mob)));
        member.entity.swing(InteractionHand.MAIN_HAND, true);
        if (!NativeAttackReceipt.run(member.entity, enemy.mob, () -> member.entity.attack(enemy.mob))) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_MELEE_NO_EFFECT)); return;
        }
        state.commitPaidAction(cost);
        actionCount++;
        removeDeadEnemies();
        if (!finished) sendState();
    }

    private void tryRangedAttack(PlayerMember member, EnemyState enemy, int kind) {
        ServerPlayer player = member.entity;
        PlayerParticipant state = member.state;
        int range = weaponRange(state.cell(), enemy.cell, kind);
        double distance = Math.hypot(state.cell().x() - enemy.cell.x(), state.cell().z() - enemy.cell.z());
        if (distance > range + 0.001D) {
            // The distance is formatted on the argument side, so the template carries no conversion.
            reject(BattleText.translatable(BattleText.KEY_REJECT_OUT_OF_RANGE,
                    BattleText.whole(distance), range));
            return;
        }
        // Facing never gates a ranged intent. Collision is checked along its ballistic arc below.
        int cost = switch (kind) { case 2 -> currentCrossbowCost(member); default -> currentBowCost(member); };
        if (state.ap() < cost) {
            reject(BattleText.translatable(BattleText.KEY_AP_NOT_ENOUGH));
            return;
        }
        ItemStack weapon = player.getMainHandItem();
        boolean loaded = kind == 2 && CrossbowItem.isCharged(weapon);
        if (!loaded && player.getProjectile(weapon).isEmpty()) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_NO_AMMO));
            return;
        }
        faceDirection(player, enemy.cell);
        ChargedProjectiles charged=weapon.getOrDefault(DataComponents.CHARGED_PROJECTILES,ChargedProjectiles.EMPTY);
        boolean rocket=kind==2 && (loaded?charged.contains(Items.FIREWORK_ROCKET):player.getProjectile(weapon).is(Items.FIREWORK_ROCKET));
        float speed=kind==2?(rocket?1.6F:3.15F):3.0F;
        int pierce=kind==2?net.minecraft.world.item.enchantment.EnchantmentHelper.getItemEnchantmentLevel(
                level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT)
                        .getOrThrow(net.minecraft.world.item.enchantment.Enchantments.PIERCING),weapon):0;
        BallisticShot.Plan plan=BallisticShot.plan(level,player,state.cell(),enemy.mob,speed,!rocket,pierce);
        if(plan==null) {
            sendPlayerMotion(member, List.of());
            reject(BattleText.translatable(BattleText.KEY_REJECT_NO_BALLISTIC));
            sendState();return;
        }
        int count = projectiles.capture(player,plan,() -> fireRanged(member, enemy, weapon, kind,plan));
        if (count <= 0) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_SHOT_NOT_FIRED));
            return;
        }
        journal.record("attack", BattleText.translatable(BattleText.KEY_ATTACK_RANGED,
                BattleText.name(member.name()),
                BattleText.translatable(kind == 2 ? BattleText.KEY_WEAPON_CROSSBOW : BattleText.KEY_WEAPON_BOW),
                BattleText.name(enemy.mob)));
        state.commitPaidAction(cost);
        awaitingShotResolution = true;
        shotRecoveryTicks = -1;
        player.swing(InteractionHand.MAIN_HAND, true);
        sendPlayerMotion(member, List.of());
        actionCount++;
        sendState();
    }

    private void fireRanged(PlayerMember member, EnemyState enemy, ItemStack weapon, int kind, BallisticShot.Plan plan) {
        ServerPlayer player = member.entity;
        player.setYRot(plan.yaw());
        player.setYHeadRot(plan.yaw());
        player.setYBodyRot(plan.yaw());
        player.setXRot(plan.pitch());
        player.xRotO=plan.pitch();
        if (kind == 2 && weapon.getItem() instanceof CrossbowItem crossbow) {
            // AP abstracts charge time, not ammo: vanilla draw handles Multishot,
            // consumption and existing charged stacks (including the last arrow).
            if (!CrossbowItem.isCharged(weapon)) crossbow.releaseUsing(weapon, level, player, 0);
            ChargedProjectiles charged = weapon.getOrDefault(DataComponents.CHARGED_PROJECTILES, ChargedProjectiles.EMPTY);
            float speed = charged.contains(Items.FIREWORK_ROCKET) ? 1.6F : 3.15F;
            crossbow.performShooting(level, player, InteractionHand.MAIN_HAND, weapon, speed, 1.0F, null);
        } else if (weapon.getItem() instanceof BowItem bow) {
            // Invoke release directly: startUsingItem is intentionally prohibited
            // by BattleItemLock. Vanilla still owns loose hooks, Infinity, Power,
            // Flame, Punch, tipped/spectral arrows, durability and stats.
            bow.releaseUsing(weapon, level, player, bow.getUseDuration(weapon, player) - BowItem.MAX_DRAW_DURATION);
        }
        player.inventoryMenu.broadcastChanges();
    }

    /** Raise a guard until the next own turn and end that player's turn. */
    public void tryDefend(ServerPlayer actor, ActionStamp stamp) {
        EnemyState companion = authorizeCompanion(actor, stamp);
        if (companion != null) {
            companionDefend(companion, Math.round(companion.mob.getYRot()));
            return;
        }
        tryDefendFacing(actor, stamp, Math.round(actor == null ? 0F : actor.getYRot()));
    }

    public void tryDefendFacing(ServerPlayer actor, ActionStamp stamp, int yaw) {
        PlayerMember member = authorizeActing(actor, stamp);
        if (member != null) {
            tryDefendFacing(member, yaw);
            return;
        }
        EnemyState companion = authorizeCompanion(actor, stamp);
        if (companion != null) companionDefend(companion, yaw);
    }

    private void tryDefendFacing(PlayerMember member, int yaw) {
        PlayerParticipant state = member.state;
        if (state.ap()<DEFEND_COST){reject(BattleText.translatable(BattleText.KEY_REJECT_DEFEND_AP, DEFEND_COST));sendState();return;}
        if(yaw!=0&&yaw!=90&&yaw!=180&&yaw!=270){reject(BattleText.translatable(BattleText.KEY_REJECT_DEFEND_FACING));return;}
        ServerPlayer player = member.entity;
        setActorFacing(player, yaw);
        state.ap(state.ap()-DEFEND_COST);state.defending(true);actionCount++;sendPlayerMotion(member, List.of());
        journal.record("block", BattleText.translatable(BattleText.KEY_BLOCK,
                BattleText.translatable(hasShield(member) ? BattleText.KEY_BLOCK_SHIELD : BattleText.KEY_BLOCK_STANCE),
                DEFEND_COST, BattleText.literal(Integer.toString(yaw))));
        advanceTurn();
    }

    /** Write one absolute facing onto any actor, including its interpolation origins. */
    private static void setActorFacing(LivingEntity actor, int yaw) {
        actor.setYRot(yaw);
        actor.setYHeadRot(yaw);
        actor.setYBodyRot(yaw);
        actor.yRotO = actor.yHeadRotO = actor.yBodyRotO = yaw;
    }



    /** Fixture entry point: raises guard for whoever is acting now. */
    public void tryDefend() {
        PlayerMember acting = actingMember();
        if (acting != null && canAct(acting)) tryDefendFacing(acting, Math.round(acting.entity.getYRot()));
    }

    /** Legacy fixture entry point bound to the acting player. */
    public void tryDefendFacing(int yaw) {
        PlayerMember acting = actingMember();
        if (acting == null || !canAct(acting)) return;
        tryDefendFacing(acting, yaw);
    }

    public boolean isDefending() {
        PlayerMember acting = actingMember();
        return acting != null && acting.state.defending();
    }

    public boolean isDefending(ServerPlayer player) {
        PlayerParticipant state = memberState(player);
        return state != null && state.defending();
    }

    /** The guard of any actor, so one participant's stance never protects another. */
    public boolean isDefending(LivingEntity actor) {
        if (actor == null || finished) return false;
        if (actor instanceof ServerPlayer player) return isDefending(player);
        EnemyState state = enemies.get(actor.getUUID());
        return state != null && state.mob == actor && state.defending;
    }

    /** Narrower guard factor for a shield holder, wider for a plain stance. */
    public static double guardFactor(boolean shield, boolean guarding) {
        if (!guarding) return 1.0D;
        return shield ? DEFEND_SHIELD_FACTOR : DEFEND_STANCE_FACTOR;
    }

    public boolean isPlayerTurnNow() {
        PlayerMember acting = actingMember();
        return acting != null && !finished && phase == BattlePhase.PLAYER_TURN
                && !acting.state.moving() && !rangedBusy();
    }

    public boolean isPlayerTurnNow(ServerPlayer player) {
        PlayerMember member = member(player);
        return member != null && !finished && phase == BattlePhase.PLAYER_TURN
                && !member.state.moving() && !rangedBusy() && isActorTurn(player);
    }

    public void swapSlots(ServerPlayer actor, ActionStamp stamp, int first, int second) {
        PlayerMember member = authorizeActing(actor, stamp);
        if (member != null) swapSlots(member, first, second);
    }

    private void swapSlots(PlayerMember member, int first, int second) {
        var inventory = member.entity.getInventory();
        if (first < 0 || first >= 36 || second < 0 || second >= 36 || first == second) {
            return;
        }
        var stack = inventory.getItem(first);
        inventory.setItem(first, inventory.getItem(second));
        inventory.setItem(second, stack);
        member.entity.inventoryMenu.broadcastChanges();
    }

    public void dropSlot(ServerPlayer actor, ActionStamp stamp, int slot) {
        PlayerMember member = authorizeActing(actor, stamp);
        if (member == null) return;
        dropSlot(member, slot);
    }

    private void dropSlot(PlayerMember member, int slot) {
        var inventory = member.entity.getInventory();
        var stack = inventory.getItem(slot);
        if (stack.isEmpty()) {
            return;
        }
        member.entity.drop(stack.copy(), false);
        inventory.setItem(slot, ItemStack.EMPTY);
        member.entity.inventoryMenu.broadcastChanges();
    }

    public void swapHand(ServerPlayer actor, ActionStamp stamp, int slot, boolean offhand) {
        PlayerMember member = authorizeActing(actor, stamp);
        if (member == null) return;
        swapHand(member, slot, offhand);
    }

    private void swapHand(PlayerMember member, int slot, boolean offhand) {
        var inventory = member.entity.getInventory();
        if (slot < 0 || slot >= 36) {
            return;
        }
        if (offhand) {
            var stack = inventory.getItem(slot);
            inventory.setItem(slot, inventory.offhand.get(0));
            inventory.offhand.set(0, stack);
        } else {
            int selected = inventory.selected;
            var stack = inventory.getItem(slot);
            inventory.setItem(slot, inventory.getItem(selected));
            inventory.setItem(selected, stack);
        }
        member.entity.inventoryMenu.broadcastChanges();
    }

    public boolean hasShield() {
        PlayerMember acting = actingMember();
        return acting != null && hasShield(acting);
    }

    /** True when this actor holds a shield in its off hand; a companion's own off hand counts too. */
    public boolean hasShield(LivingEntity actor) {
        if (actor == null) return false;
        if (actor instanceof ServerPlayer player) {
            PlayerMember member = member(player);
            return member != null && hasShield(member);
        }
        return isCompanion(actor)
                && actor.getOffhandItem().getItem() instanceof net.minecraft.world.item.ShieldItem;
    }

    private boolean hasShield(PlayerMember member) {
        return member.entity.getOffhandItem().getItem() instanceof net.minecraft.world.item.ShieldItem;
    }

    /** Place one block from the chosen inventory slot at the clicked position. */
    public void placeBlock(ServerPlayer actor, ActionStamp stamp, int slot, BlockPos pos, Direction face, Vec3 hitLocation) {
        PlayerMember member = authorizeActing(actor, stamp);
        if (member != null) placeBlock(member, slot, pos, face, hitLocation);
    }

    /**
     * Place one block through the target version's own placement chain.
     *
     * <p>{@code ItemStack.useOn} is the same entry the vanilla server uses: it runs the placement through
     * {@code CommonHooks.onPlaceItemIntoWorld}, which asks whether this player may build here, captures
     * the block snapshot, fires the place event and rolls the world back when a listener cancels it.
     * Calling {@code BlockItem.place} directly - what this method used to do - skipped all of that, so a
     * protected position was not protected for placement while it was for breaking.</p>
     *
     * <p>Every gate the click used to have is still checked here, in the same order, and the extra ones a
     * block action needs are added: the world border and the build height. Nothing is charged unless the
     * world really changed.</p>
     */
    private void placeBlock(PlayerMember member, int slot, BlockPos pos, Direction face, Vec3 hitLocation) {
        ServerPlayer player = member.entity;
        PlayerParticipant state = member.state;
        int cost = currentPlaceCost(member);
        if (state.ap() < cost) {
            message(BattleText.translatable(BattleText.KEY_AP_NOT_ENOUGH));
            return;
        }
        if(slot<0||slot>8||slot!=player.getInventory().selected) { reject(BattleText.translatable(BattleText.KEY_REJECT_HELD_ITEM_CHANGED));return; }
        ItemStack stack = player.getMainHandItem();
        if (!(stack.getItem() instanceof BlockItem blockItem)) {
            message(BattleText.translatable(BattleText.KEY_INFO_NOT_A_BLOCK));
            return;
        }
        // The hit the client reports builds the placement context, so it is input: a finite point that
        // really lies on the face it names.
        if (!legalHit(hitLocation, pos, face)) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_PLACE_HIT));
            return;
        }
        if (player.distanceToSqr(pos.getX() + 0.5D, pos.getY() + 0.5D, pos.getZ() + 0.5D) > BLOCK_REACH_SQR) {
            message(BattleText.translatable(BattleText.KEY_INFO_TOO_FAR));
            return;
        }
        if(!zone.contains(new GridPos(pos.getX(),pos.getY(),pos.getZ()))) {reject(BattleText.translatable(BattleText.KEY_REJECT_PLACE_OUTSIDE));return;}
        if (!legalBuildTarget(player, pos)) { reject(BattleText.translatable(BattleText.KEY_REJECT_BUILD_LIMIT)); return; }
        if (!blockSight(state.cell(), pos, hitLocation, player)) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_BREAK_SIGHT));
            return;
        }
        BlockPlaceContext context = new BlockPlaceContext(player, InteractionHand.MAIN_HAND, stack,
                new BlockHitResult(hitLocation, face, pos, false));
        // The anchor is not the destination: a replaceable clicked block is placed into, anything else is
        // placed against, and an item may move the context again. The cell the block will really occupy is
        // the one the battle rules must accept - an anchor inside the zone with the block landing outside
        // it is exactly what this refuses.
        BlockPlaceContext resolved;
        try {
            resolved = blockItem.updatePlacementContext(context);
        } catch (RuntimeException unsupported) {
            resolved = null;
        }
        if (resolved == null || !legalPlacementCell(player, pos, resolved.getClickedPos())) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_PLACE_DEST));
            return;
        }
        // A single context is checked above; anything the item does beyond it - a second snapshot of a
        // bed or a door, a chained context update - is checked inside the native place event, whose
        // cancellation rolls the world and the item back instead of deleting blocks afterwards.
        InteractionResult placement = BattleToolUse.run(player,
                () -> BlockPlaceGuard.run(position -> legalPlacementCell(player, pos, position),
                        () -> stack.useOn(context)));
        if (placement.consumesAction()) {
            player.swing(InteractionHand.MAIN_HAND, true);
            state.commitPaidAction(cost);
            actionCount++;
            level.playSound(null, pos, blockItem.getBlock().defaultBlockState().getSoundType().getPlaceSound(),
                    SoundSource.PLAYERS, 1.0F, 1.0F);
            beginTerrainFallIfNeeded();
            sendState();
        } else {
            message(BattleText.translatable(BattleText.KEY_INFO_CANNOT_PLACE));
        }
    }

    /** Legacy fixture entry point bound to the acting player. */
    public void placeBlock(int slot, BlockPos pos, Direction face, Vec3 hitLocation) {
        PlayerMember acting = actingMember();
        if (acting == null || !canAct(acting)) return;
        placeBlock(acting, slot, pos, face, hitLocation);
    }

    // ------------------------------------------------------------------
    // breaking one block
    // ------------------------------------------------------------------

    /**
     * Break the block the actor points at, with whatever the main hand holds.
     *
     * <p>The native {@code ServerPlayerGameMode.destroyBlock} does the destruction itself: it fires the
     * break event, refuses protected and restricted positions, applies the tool's durability and the
     * tool-destroyed event, and lets the block drop its own loot through {@code playerDestroy}. Nothing
     * here copies loot or guesses durability - what the vanilla call does not check is added as an
     * explicit gate in front of it (reach, build limits, world border, spawn protection, line of sight,
     * difficulty of the block, tool suitability), and nothing is charged unless the world really
     * changed.</p>
     */
    public void breakBlock(ServerPlayer actor, ActionStamp stamp, int slot, BlockPos pos) {
        PlayerMember member = authorizeActing(actor, stamp);
        if (member != null) breakBlock(member, slot, pos);
    }

    private void breakBlock(PlayerMember member, int slot, BlockPos pos) {
        ServerPlayer player = member.entity;
        PlayerParticipant state = member.state;
        int cost = currentBreakCost(member);
        if (state.ap() < cost) {
            message(BattleText.translatable(BattleText.KEY_AP_NOT_ENOUGH));
            return;
        }
        // The client's claimed hotbar slot must still be the real one: the price, the tool and the
        // durability all belong to whatever is really held when the server handles the intent.
        if (slot < 0 || slot > 8 || slot != player.getInventory().selected) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_HELD_ITEM_CHANGED));
            return;
        }
        // The block command places while a block is held. A break intent that arrives with a block in
        // the same slot is a stale mode, and the server - not the client's per-frame refresh - is what
        // refuses it: otherwise the old mode would become a second, unpriced way to break.
        if (player.getMainHandItem().getItem() instanceof BlockItem) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_BREAK_HELD_BLOCK));
            return;
        }
        if (player.distanceToSqr(pos.getX() + 0.5D, pos.getY() + 0.5D, pos.getZ() + 0.5D) > BLOCK_REACH_SQR) {
            message(BattleText.translatable(BattleText.KEY_INFO_TOO_FAR));
            return;
        }
        GridPos cell = new GridPos(pos.getX(), pos.getY(), pos.getZ());
        if (!zone.contains(cell)) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_BREAK_OUTSIDE));
            return;
        }
        if (!legalBuildTarget(player, pos)) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_BUILD_LIMIT));
            return;
        }
        BlockState target = level.getBlockState(pos);
        if (target.isAir() || target.liquid()) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_BREAK_TARGET));
            return;
        }
        if (target.getDestroySpeed(level, pos) < 0.0F) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_BREAK_UNBREAKABLE));
            return;
        }
        // "A block that needs the right tool" is a property of the block, not of the drop: a block that
        // can be collected bare-handed stays collectable bare-handed, and one that cannot refuses the
        // attempt instead of breaking silently without its drop.
        ItemStack tool = player.getMainHandItem();
        if (target.requiresCorrectToolForDrops() && !tool.isCorrectToolForDrops(target)) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_BREAK_TOOL));
            return;
        }
        if (!blockSight(state.cell(), pos, nearestVisiblePoint(state.cell(), pos), player)) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_BREAK_SIGHT));
            return;
        }
        // Spawn protection and every other may-interact rule are not part of destroyBlock, so they are
        // asked here; a refusal costs nothing.
        if (!level.mayInteract(player, pos)) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_BREAK_PROTECTED));
            return;
        }
        // Everything that stands on this block must have somewhere legal to land inside this zone
        // before the block goes away; otherwise the unit would be dropped out of the battle.
        if (!precheckLosingSupport(pos)) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_BREAK_NO_LANDING));
            return;
        }
        boolean destroyed = BattleToolUse.run(player, () -> player.gameMode.destroyBlock(pos));
        // destroyBlock reports true even when the block itself refused to go (onDestroyedByPlayer), so
        // the world is the authority: if the state at that position is still the same one, nothing was
        // broken and nothing may be charged.
        if (!destroyed || level.getBlockState(pos) == target) {
            message(BattleText.translatable(BattleText.KEY_INFO_CANNOT_BREAK));
            return;
        }
        player.swing(InteractionHand.MAIN_HAND, true);
        state.commitPaidAction(cost);
        actionCount++;
        beginTerrainFallIfNeeded();
        sendState();
    }

    /** Legacy fixture entry point bound to the acting player. */
    public void breakBlock(int slot, BlockPos pos) {
        PlayerMember acting = actingMember();
        if (acting == null || !canAct(acting)) return;
        breakBlock(acting, slot, pos);
    }

    /** Both block commands use one tactical reach, measured from the actor to the block's centre. */
    private static final double BLOCK_REACH_SQR = 256.0D;

    /**
     * The gates the native placement and break paths do not apply themselves: the world border, the
     * build height and the may-interact rules of this level (spawn protection).
     */
    private boolean legalBuildTarget(ServerPlayer player, BlockPos pos) {
        if (pos.getY() < level.getMinBuildHeight() || pos.getY() >= level.getMaxBuildHeight()) return false;
        if (!level.getWorldBorder().isWithinBounds(pos)) return false;
        return level.mayInteract(player, pos);
    }

    /**
     * Whether this battle allows a placed block to occupy exactly this cell.
     *
     * <p>It is asked of the destination - the cell the block will really fill - and again from the native
     * place event for every snapshot of a multi-block placement, so a rule cannot be satisfied by the
     * clicked block while the block itself lands somewhere else.</p>
     */
    private boolean legalPlacementCell(ServerPlayer player, BlockPos anchor, BlockPos destination) {
        if (destination == null || anchor == null) return false;
        // A placement may only touch the clicked block's own neighbourhood: an item that wants to write
        // somewhere else in the world is not this command's business.
        if (destination.distManhattan(anchor) > 1) return false;
        if (!zone.contains(new GridPos(destination.getX(), destination.getY(), destination.getZ()))) return false;
        if (player.distanceToSqr(destination.getX() + 0.5D, destination.getY() + 0.5D,
                destination.getZ() + 0.5D) > BLOCK_REACH_SQR) return false;
        return legalBuildTarget(player, destination);
    }

    /**
     * The reported hit point must be finite and lie on the target's real outline surface.
     *
     * <p>Vanilla builds the placement context from it, so a point far away, NaN or off the block would
     * let the client choose a cell other than the one it highlighted. The surface is the state's own
     * shape - the same outline the client's pick uses - and never an assumed unit cube: a slab's top is
     * half a block up, a stair's tread lives inside the cell, and soil heights differ per block.</p>
     *
     * <p>The reported face only has to be one face of that shape at that point. It is the isometric
     * camera's pick, not the actor's eye ray, so requiring the two to name the same face would refuse
     * legal side and high placements; the independent check is {@link #blockSight}, which asks whether a
     * block is the first thing the actor's eye meets.</p>
     */
    private boolean legalHit(Vec3 hit, BlockPos pos, Direction face) {
        if (hit == null || face == null || pos == null) return false;
        if (!Double.isFinite(hit.x) || !Double.isFinite(hit.y) || !Double.isFinite(hit.z)) return false;
        // A state's shape is written in its own block space, so it is moved into the world before the hit
        // point - which is a world position - is compared with it. Comparing the two spaces directly made
        // every placement of a full cube fail: the top face is 1.0 locally and 80.0 for a block at y=79.
        VoxelShape shape = level.getBlockState(pos).getShape(level, pos)
                .move(pos.getX(), pos.getY(), pos.getZ());
        if (shape.isEmpty()) return false;
        // The camera's ray lands on a shape surface, so the tolerance only absorbs float rounding.
        double tolerance = 0.02D;
        for (AABB box : shape.toAabbs()) {
            if (!box.inflate(tolerance).contains(hit)) continue;
            double plane = switch (face) {
                case UP -> box.maxY;
                case DOWN -> box.minY;
                case EAST -> box.maxX;
                case WEST -> box.minX;
                case SOUTH -> box.maxZ;
                case NORTH -> box.minZ;
            };
            double value = switch (face) {
                case UP, DOWN -> hit.y;
                case EAST, WEST -> hit.x;
                case SOUTH, NORTH -> hit.z;
            };
            if (Math.abs(value - plane) <= tolerance) return true;
        }
        return false;
    }

    /**
     * Whether a block is the first thing the actor's eye meets.
     *
     * <p>It is the block commands' sight test, and deliberately its own: the entity sight test aims at a
     * one-block-high end point, which refuses a block the actor can plainly see from the side and accepts a
     * ray that ends early. Here the ray runs to the block's centre and the first collision must be the
     * target itself - the same block the client highlighted - so a side or high face is visible while
     * anything standing in front of it is not. The attack and AI sight tests are untouched.</p>
     */
    private boolean blockSight(GridPos from, BlockPos target, Vec3 aim, LivingEntity viewer) {
        Vec3 start = eyeOf(from);
        // The aim point lies on the target's own surface, so it is nudged just inside before the ray runs:
        // a ray that stops exactly on a face can be reported as the neighbouring block on a shared edge.
        Vec3 inside = aim.add(Vec3.atCenterOf(target).subtract(aim).scale(1.0E-3D));
        BlockHitResult hit = level.clip(new ClipContext(start, inside, ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE, viewer));
        return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(target);
    }

    /** Where the actor's eyes are for a block sight test. */
    private static Vec3 eyeOf(GridPos from) {
        return new Vec3(from.x() + 0.5D, from.y() + 1.5D, from.z() + 0.5D);
    }

    /**
     * The part of the target nearest the actor's eyes, i.e. the piece of it that is actually visible.
     *
     * <p>Aiming at the block's centre is too strict for a block set into a floor or a wall: the ray to the
     * centre of a floor block two cells away grazes the neighbouring block's top edge and the target looks
     * hidden. Any visible part counts, so the aim is clamped onto the shape's own box; when the eyes are
     * already inside that box there is nothing to aim at but the centre.</p>
     */
    private Vec3 nearestVisiblePoint(GridPos from, BlockPos target) {
        Vec3 eye = eyeOf(from);
        VoxelShape shape = level.getBlockState(target).getShape(level, target)
                .move(target.getX(), target.getY(), target.getZ());
        if (shape.isEmpty()) return Vec3.atCenterOf(target);
        AABB box = shape.bounds();
        Vec3 clamped = new Vec3(Mth.clamp(eye.x, box.minX, box.maxX), Mth.clamp(eye.y, box.minY, box.maxY),
                Mth.clamp(eye.z, box.minZ, box.maxZ));
        return clamped.distanceToSqr(eye) < 1.0E-6D ? Vec3.atCenterOf(target) : clamped;
    }

    /** Use one inventory item (food, potions, or the item's own use action). */
    public void useItem(ServerPlayer actor, ActionStamp stamp, int slot) {
        useItem(actor, stamp, slot, null);
    }

    /**
     * Use one inventory item, either on the actor itself (no target) or on one entity.
     *
     * <p>The entity path is a separate branch, not a rewrite of the self use: it runs the native
     * {@code Player.interactOn} inside the already authorized item scope, so the item's own
     * {@code interactLivingEntity} decides whether it supports an entity at all. There is no path from
     * here to "give the target anything": a PASS, a cancelled event or a gone target spends nothing.</p>
     */
    public void useItem(ServerPlayer actor, ActionStamp stamp, int slot, java.util.UUID target) {
        PlayerMember member = authorizeActing(actor, stamp);
        if (member == null) return;
        if (target == null) useItem(member, slot);
        else useItemOn(member, slot, target);
    }

    /** Padding the vanilla interact packet uses when it measures the reach of an entity interaction. */
    private static final double ENTITY_INTERACT_PADDING = 1.0D;

    /**
     * The entity reach this player has <em>without</em> the encounter's own extension.
     *
     * <p>An encounter widens {@code ENTITY_INTERACTION_RANGE} so grid cells can be clicked far away.
     * That number says nothing about how far an item can be handed to someone, so the item branch
     * subtracts the encounter's own modifier and keeps the native range (3, or 5 in creative) plus the
     * one block padding the vanilla interact packet allows.</p>
     */
    private static boolean withinItemReach(ServerPlayer player, Entity target) {
        var instance = player.getAttribute(net.minecraft.world.entity.ai.attributes.Attributes.ENTITY_INTERACTION_RANGE);
        if (instance == null) return false;
        double reach = instance.getValue();
        for (var modifier : instance.getModifiers()) {
            if (REACH_MODIFIER.equals(modifier.id())
                    && modifier.operation() == AttributeModifier.Operation.ADD_VALUE) {
                reach -= modifier.amount();
            }
        }
        double allowed = Math.max(0.0D, reach) + ENTITY_INTERACT_PADDING;
        return target.getBoundingBox().distanceToSqr(player.getEyePosition()) < allowed * allowed;
    }

    private void useItemOn(PlayerMember member, int slot, java.util.UUID targetId) {
        ServerPlayer player = member.entity;
        PlayerParticipant state = member.state;
        int cost = currentItemCost(member);
        if (state.ap() < cost) {
            message(BattleText.translatable(BattleText.KEY_AP_NOT_ENOUGH));
            return;
        }
        if(slot<0||slot>8||slot!=player.getInventory().selected) {reject(BattleText.translatable(BattleText.KEY_REJECT_HELD_ITEM_CHANGED));return;}
        ItemStack stack=player.getMainHandItem();
        if(stack.isEmpty()) {reject(BattleText.translatable(BattleText.KEY_REJECT_NO_ITEM));return;}
        if(stack.getItem() instanceof BowItem||stack.getItem() instanceof CrossbowItem||stack.getItem() instanceof net.minecraft.world.item.ShieldItem) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_WEAPON_NOT_ITEM));return;
        }
        if(stack.getItem() instanceof BlockItem) {
            // Placing is the block command's job; the item entry must not remain a second, unpriced path
            // to the same world change.
            reject(BattleText.translatable(BattleText.KEY_REJECT_ITEM_IS_BLOCK));return;
        }
        Entity target = targetId == null ? null : level.getEntity(targetId);
        if (target == null) { reject(BattleText.translatable(BattleText.KEY_REJECT_TARGET_GONE));return; }
        ServerBattle owner = BattleManager.containing(target);
        boolean sameLevel = target.level() == level;
        // Only this encounter's own participants: a bystander inside the zone, a unit of another fight or
        // a unit that already left is not an item target.
        boolean inThisBattle = owner == this;
        ItemTargetRule.Denial refusal = ItemTargetRule.refusal(sameLevel, target.isAlive(), target.isRemoved(), target == player,
                owner != null && owner != this,
                !inThisBattle,
                target instanceof ServerPlayer other && !isMember(other),
                // The reach of an item hand-over is the native entity interaction range, never the
                // battle's extended pick range and never the weapon's range.
                sameLevel && withinItemReach(player, target),
                sameLevel && player.hasLineOfSight(target));
        // The rule layer answers with a stable code; the wording is created here, at the display boundary.
        if (refusal != ItemTargetRule.Denial.NONE) { reject(BattleText.itemRefusal(refusal));return; }
        if (player.getMainHandItem().getItem() instanceof BlockItem) {
            // The item command no longer places blocks, so a block can never be a use-on-entity target
            // either: this is the server-side half of the entry split, not a client courtesy.
            reject(BattleText.translatable(BattleText.KEY_REJECT_ITEM_IS_BLOCK));return;
        }
        net.minecraft.world.inventory.AbstractContainerMenu menuBefore = player.containerMenu;
        NativeEntityUseReceipt.Outcome outcome = NativeEntityUseReceipt.run(player, target, InteractionHand.MAIN_HAND,
                () -> BattleToolUse.run(player, () -> player.interactOn(target, InteractionHand.MAIN_HAND)));
        // A native entity interaction may try to open its own menu. Battle permissions never covered a
        // trade or storage screen, so one that appeared is closed again and the action is refused: the
        // item scope is not a way to escape into vanilla menus. The close goes through the server's own
        // path (removed() + transferState + close packet), never by swapping the menu field by hand.
        if (player.containerMenu != menuBefore) {
            // ServerPlayer.closeContainer() also tells the client; a headless fixture player has no real
            // connection and uses the same close without the packet.
            if (player.connection != null) player.closeContainer();
            else player.doCloseContainer();
            player.inventoryMenu.broadcastChanges();
            reject(BattleText.translatable(BattleText.KEY_REJECT_MENU_ESCAPE));return;
        }
        if (outcome.cancelled()) { reject(BattleText.translatable(BattleText.KEY_REJECT_ITEM_CANCELLED));return; }
        if (!outcome.committed()) { reject(BattleText.translatable(BattleText.KEY_REJECT_ITEM_UNSUPPORTED));return; }
        player.getInventory().setChanged();
        player.inventoryMenu.broadcastChanges();
        player.swing(InteractionHand.MAIN_HAND, true);
        state.commitPaidAction(cost);actionCount++;
        journal.record("inventory", BattleText.translatable(BattleText.KEY_ITEM_ON_TARGET,
                BattleText.name(member.name()), BattleText.name(target), cost));
        sendState();
    }

    private void useItem(PlayerMember member, int slot) {
        ServerPlayer player = member.entity;
        PlayerParticipant state = member.state;
        int cost = currentItemCost(member);
        if (state.ap() < cost) {
            message(BattleText.translatable(BattleText.KEY_AP_NOT_ENOUGH));
            return;
        }
        if(slot<0||slot>8||slot!=player.getInventory().selected) {reject(BattleText.translatable(BattleText.KEY_REJECT_HELD_ITEM_CHANGED));return;}
        ItemStack stack=player.getMainHandItem();
        if(stack.isEmpty()) {reject(BattleText.translatable(BattleText.KEY_REJECT_NO_ITEM));return;}
        if(stack.getItem() instanceof BowItem||stack.getItem() instanceof CrossbowItem||stack.getItem() instanceof net.minecraft.world.item.ShieldItem) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_WEAPON_NOT_ITEM));return;
        }
        var result=BattleToolUse.run(player,()->stack.use(level,player,InteractionHand.MAIN_HAND));
        if(!result.getResult().consumesAction()) {reject(BattleText.translatable(BattleText.KEY_REJECT_ITEM_CANNOT_USE));return;}
        ItemStack next=result.getObject();
        if (stack.getUseDuration(player) > 0) {
            // A cancelled native Start event can still leave Item.use returning CONSUME.
            // It has not committed an item use and must not consume AP or escalation.
            if (!player.isUsingItem() || player.getUseItem() != stack) {
                reject(BattleText.translatable(BattleText.KEY_REJECT_ITEM_CANCELLED)); return;
            }
            ItemStack before = stack.copy();
            int remaining = player.getUseItemRemainingTicks();
            next=BattleToolUse.run(player,()->net.neoforged.neoforge.event.EventHooks.onItemUseFinish(
                    player, before, remaining, stack.finishUsingItem(level,player)));
            player.stopUsingItem();
        }
        player.getInventory().setItem(slot,next);
        player.inventoryMenu.broadcastChanges();
        player.swing(InteractionHand.MAIN_HAND,true);
        state.commitPaidAction(cost);actionCount++;
        journal.record("inventory", BattleText.translatable(BattleText.KEY_ITEM_SELF,
                BattleText.name(member.name()), cost));
        sendState();
    }

    /** Legacy fixture entry point bound to the acting player. */
    public void useItem(int slot) {
        PlayerMember acting = actingMember();
        if (acting == null || !canAct(acting)) return;
        useItem(acting, slot);
    }

    public void endPlayerTurn(ServerPlayer actor, ActionStamp stamp) {
        PlayerMember member = authorizeActing(actor, stamp);
        if (member != null) {
            advanceTurn();
            return;
        }
        EnemyState companion = authorizeCompanion(actor, stamp);
        if (companion != null) companionEndTurn(companion, null);
    }

    /** Face the chosen direction before handing the turn over. */
    public void endPlayerTurnFacing(ServerPlayer actor, ActionStamp stamp, int yaw) {
        PlayerMember member = authorizeActing(actor, stamp);
        if (member != null) {
            endPlayerTurnFacing(member, yaw);
            return;
        }
        EnemyState companion = authorizeCompanion(actor, stamp);
        if (companion != null) companionEndTurn(companion, yaw);
    }

    private void endPlayerTurnFacing(PlayerMember member, int yaw) {
        ServerPlayer player = member.entity;
        player.setYRot(yaw);
        player.setYHeadRot(yaw);
        player.setYBodyRot(yaw);
        player.yRotO = player.yHeadRotO = player.yBodyRotO = yaw;
        sendPlayerMotion(member, List.of());
        advanceTurn();
    }

    /** Legacy fixture entry point bound to the acting player. */
    public void endPlayerTurn() {
        PlayerMember acting = actingMember();
        if (acting == null || !canAct(acting)) return;
        advanceTurn();
    }

    /** Spend AP for a flee attempt; success removes only this player from the encounter. */
    public boolean tryFlee(ServerPlayer actor, ActionStamp stamp) {
        PlayerMember member = authorizeActing(actor, stamp);
        if (member == null) return false;
        return tryFlee(member);
    }

    private boolean tryFlee(PlayerMember member) {
        PlayerParticipant state = member.state;
        if (state.ap() < BattleRules.FLEE_COST) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_FLEE_AP));
            return false;
        }
        state.ap(state.ap()-BattleRules.FLEE_COST);
        double speed = attribute(member.entity, Attributes.MOVEMENT_SPEED);
        double chance = BattleRules.FLEE_BASE_CHANCE
                + (speed - 0.1D) * BattleRules.FLEE_SPEED_BONUS
                - hostileCount() * BattleRules.FLEE_PER_ENEMY_PENALTY;
        chance = net.minecraft.util.Mth.clamp(chance, 0.1D, 0.9D);
        if (level.random.nextDouble() < chance) {
            BattleManager.grantFleeImmunity(member.entity);
            removeMember(member, BattleText.exitReason(BattleText.Exit.FLED));
            return true;
        }
        state.ap(0);
        message(BattleText.translatable(BattleText.KEY_INFO_FLEE_FAILED, Math.round(chance * 100.0D)));
        advanceTurn();
        return false;
    }

    /** Legacy fixture entry point bound to the acting player. */
    public boolean tryFlee() {
        PlayerMember acting = actingMember();
        if (acting == null || !canAct(acting)) return false;
        return tryFlee(acting);
    }

    // ------------------------------------------------------------------
    // movement animation
    // ------------------------------------------------------------------

    private void stepPlayer(PlayerMember member) {
        PlayerParticipant state = member.state;
        ServerPlayer player = member.entity;
        if (!state.stepping()) {
            if (state.pathIndex() >= state.path().size()) {
                state.moving(false);
                state.beginMove(List.of(), false, stepTicks, stepTicks);
                snapPlayer(member, state.cell());
                sendPlayerMotion(member, List.of());
                sendState();
                return;
            }
            List<GridPos> path = state.path();
            state.stepTarget(path.get(state.pathIndex()));
            state.pathIndex(state.pathIndex() + 1);
            faceDirection(player, state.stepTarget());
            state.stepProgress(0);
            state.stepping(true);
        }
        state.stepProgress(state.stepProgress() + 1);
        int motion = Math.max(1, state.motionTicks());
        double progress = Math.min(1.0D, state.stepProgress() / (double) motion);
        var point=state.dropping()?DropTrajectory.sample(state.cell(),state.stepTarget(),progress):
                com.tactical.core.grid.GridTrajectory.sampleStep(state.cell(),state.stepTarget(),progress);
        Vec3 position=new Vec3(point.x(),point.y(),point.z());
        double previousProgress=Math.max(0,(state.stepProgress()-1)/(double)motion);
        if(!DropClearance.clearTrajectorySegment(level,player,state.cell(),state.stepTarget(),previousProgress,progress,state.dropping())) {
            int remaining = state.path().size() - state.pathIndex() + 1;
            state.ap(state.ap() + remaining * state.moveCost());
            state.moving(false);
            state.beginMove(List.of(), false, stepTicks, stepTicks);
            if(DropClearance.clearSegment(level,player,centerOf(state.cell()),centerOf(state.cell()))) snapPlayer(member, state.cell());
            else { finish(BattleText.endReason(BattleText.End.PATH_BLOCKED)); return; }
            journal.record("reject",BattleText.translatable(BattleText.KEY_REJECT_PATH_BLOCKED));
            sendPlayerMotion(member, List.of());sendState();return;
        }
        setPlayerPosition(member, position);
        if (progress >= 1.0D) {
            int fallen=state.dropping()?state.cell().y()-state.stepTarget().y():0;
            state.cell(state.stepTarget());
            if(fallen>3) player.causeFallDamage(fallen,1.0F,player.damageSources().fall());
            state.stepping(false);
            sendState();
        }
    }

    private java.util.Optional<Vec3> deploymentPosition(Mob mob,java.util.function.Predicate<BlockPos> occupied,java.util.function.Predicate<BlockPos> allowed) {
        return deploymentPosition(mob, occupied, allowed, null);
    }

    /**
     * The same bounded candidate search, plus the one narrow gate this family needs.
     *
     * <p>Only the exact slime family is gated here, and the gate is asked about a candidate feet position
     * before anything is read or changed: the whole real body has to be in already-loaded columns and inside
     * the battlefield that would be committed. A caller that knows a different would-be battlefield (an
     * absorbing expansion) passes its own gate; every other caller gets this encounter's live zone. Nothing
     * about another family, another encounter or another body's rule changes.</p>
     */
    private java.util.Optional<Vec3> deploymentPosition(Mob mob,java.util.function.Predicate<BlockPos> occupied,
                                                        java.util.function.Predicate<BlockPos> allowed,
                                                        java.util.function.Predicate<Vec3> ready) {
        // A shell is not a body standing on a floor: it is glued to one of the six faces of its own block, and the
        // pose it already holds is the first candidate. Asking the ordinary ground question here would move a wall
        // or ceiling shell onto a floor row - or refuse a body that is already perfectly placed.
        if (ShulkerController.isActor(mob) && mob instanceof net.minecraft.world.entity.monster.Shulker shell) {
            java.util.Optional<Vec3> found = ShulkerPlacement.find(level, shell,
                    cell -> occupied.test(new BlockPos(cell.x(), cell.y(), cell.z())),
                    cell -> allowed.test(new BlockPos(cell.x(), cell.y(), cell.z())),
                    ready == null ? zone::contains : cell -> true);
            if (found.isEmpty()) return found;
            // A caller with its own would-be battlefield (an absorbing expansion) answers for the whole body
            // itself; a candidate it refuses is simply not this shell's place.
            if (ready != null && !ready.test(found.get())) return java.util.Optional.empty();
            return found;
        }
        boolean family = SlimeGround.supports(mob) || GuardianMovement.supports(mob);
        java.util.function.Predicate<Vec3> gate = family
                ? (ready != null ? ready : feet -> familyCandidateFits(mob, feet, zone::contains))
                : ready;
        // A drowned is the one unit that may be placed in water or on a shore; the guardian family is water only,
        // and every other actor keeps the ground/aerial rule.
        if (AmphibiousMovement.supports(mob)) return AmphibiousMovement.findNearestHold(level, mob, occupied, allowed);
        if (GuardianMovement.supports(mob)) {
            return GuardianMovement.findNearestHold(level, mob, occupied,
                    grid -> allowed.test(new BlockPos(grid.x(), grid.y(), grid.z())), gate);
        }
        if (AerialMovement.supports(mob)) return AerialMovement.findNearestClearAir(level, mob, occupied, allowed);
        return BattleDeployment.findNearestStandable(level, mob, occupied, allowed, gate);
    }

    /**
     * The one narrow gate the two wide-body families share: does the whole real body fit there, in a world already
     * read?
     *
     * <p>Dispatched here instead of being duplicated at each call site, so a body whose footprint is not one cell
     * is always judged as a body. Every other type keeps its own rule and answers true.</p>
     */
    private boolean familyCandidateFits(LivingEntity mob, Vec3 feet, java.util.function.Predicate<GridPos> wouldBeZone) {
        if (mob == null) return false;
        // The shell's whole full-open box is the body, not its base cell: a closed shell is a smaller box than
        // the one it opens into, so the base cell alone would let it be granted a battlefield it sticks out of.
        if (mob instanceof Mob shellMob && ShulkerController.isActor(shellMob)
                && shellMob instanceof net.minecraft.world.entity.monster.Shulker shell) {
            return ShulkerPlacement.candidateFits(level, shell, feet,
                    cell -> occupiedByOthers(cell, shell.getUUID()), wouldBeZone);
        }
        if (SlimeGround.supports(mob)) return slimeCandidateFits(mob, feet, wouldBeZone);
        if (GuardianMovement.supports(mob)) return guardianCandidateFits(mob, feet, wouldBeZone);
        return true;
    }

    /**
     * The water family's half of that gate.
     *
     * <p>Three facts, asked before any block is read: every column the real body and its real eye would occupy is
     * already loaded (nothing is force-loaded to make a candidate work), the whole body - not its feet cell - is
     * inside the battlefield that would be committed, and the candidate really is a legal water position. A
     * guardian is never deployed onto land, so a candidate with no water is refused here rather than admitted and
     * found not to fit.</p>
     */
    private boolean guardianCandidateFits(LivingEntity mob, Vec3 feet,
                                          java.util.function.Predicate<GridPos> wouldBeZone) {
        if (mob == null) return false;
        if (!GuardianMovement.supports(mob)) return true;
        if (feet == null) return false;
        if (!GuardianMovement.bodyLoaded(level, mob, feet)) return false;
        AABB box = BodyGeometry.bodyAt(mob, feet);
        if (box == null) return false;
        if (!BodyGeometry.boxInsideZone(box, wouldBeZone)) return false;
        return GuardianMovement.legal(level, mob, new GuardianMovement.Node(GuardianMovement.cellOf(feet), feet));
    }

    /**
     * The shared narrow gate of the slime family: does the whole real body fit there, in a world already read?
     *
     * <p>Three facts, asked together and before any block is read: every column the real body would occupy is
     * loaded (nothing is force-loaded to make a candidate work), and the whole body - not its feet cell - is
     * inside the battlefield that would be committed. Anything else keeps its own rule and answers true here.
     * </p>
     */
    private boolean slimeCandidateFits(LivingEntity mob, Vec3 feet, java.util.function.Predicate<GridPos> wouldBeZone) {
        if (mob == null) return false;
        if (!SlimeGround.supports(mob)) return true;
        if (feet == null) return false;
        AABB box = BodyGeometry.bodyAt(mob, feet);
        if (box == null || !BodyGeometry.loaded(level, box)) return false;
        return BodyGeometry.boxInsideZone(box, wouldBeZone);
    }

    /** The battlefield that would be committed if a body at those feet were taken: the zone grown to its body. */
    private java.util.function.Predicate<GridPos> grownZone(LivingEntity mob, Vec3 feet) {
        return grownToBody(mob, feet, zone)::contains;
    }

    /**
     * The same battlefield, folded over every cell the real body of this unit would occupy.
     *
     * <p>A unit is not its feet cell: a wide body reaches into the neighbouring cells, so a zone grown only to
     * where it stands would grant it cells it does not cover. Folding over the body's own cells is what makes
     * "the whole body is inside the battlefield it was granted" true by construction; the caller still checks
     * the conflicts of that larger zone with every other encounter before anything is committed.</p>
     */
    private BattleZone grownToBody(LivingEntity mob, Vec3 feet, BattleZone baseline) {
        BattleZone grown = baseline == null ? zone : baseline;
        AABB box = BodyGeometry.bodyAt(mob, feet);
        if (box == null) return grown;
        for (int x = BodyGeometry.floor(box.minX); x <= BodyGeometry.floor(box.maxX); x++) {
            for (int y = BodyGeometry.floor(box.minY); y <= BodyGeometry.floor(box.maxY); y++) {
                for (int z = BodyGeometry.floor(box.minZ); z <= BodyGeometry.floor(box.maxZ); z++) {
                    grown = grown.including(new GridPos(x, y, z));
                }
            }
        }
        return grown;
    }

    private void stepEnemy() {
        EnemyState enemy = enemies.get(UUID.fromString(queue.current()));
        if (enemy == null) {
            enemyMoving = false;
            advanceTurn();
            return;
        }
        // A water edge in flight owns the turn its own segment: the guardian family has no walk and no hop, so
        // its own bounded control is the only thing that moves that body.
        if (enemy.swim != null) {
            stepGuardianSwim(enemy);
            return;
        }
        // A native long jump owns the turn its own arc: the encounter's own frame step is the only thing that
        // moves that body until it lands or stops being real.
        if (breezes.jumping(enemy.mob.getUUID())) {
            stepBreezeJump(enemy);
            return;
        }
        // A hop edge in flight owns the turn its own arc, exactly like a walked edge owns its segment. It is
        // asked first because a hop is ordinary movement while a leap is one main action.
        if (enemy.hop != null) {
            stepSlimeHop(enemy);
            return;
        }
        // A leap in flight owns the turn its own arc, exactly like a walked edge owns its segment.
        if (enemy.leap != null) {
            stepSpiderLeap(enemy);
            return;
        }
        // A spider walks surfaces, not cells: its own bounded control is the only thing that moves that body.
        if (enemy.spider != null) {
            stepSpider(enemy);
            return;
        }
        if (!enemyStepping) {
            if (enemyPathIndex >= enemyPath.size()) {
                enemyMoving = false;
                enemyPath = List.of();
                enemyStepping = false;
                if(enemy.flying){enemy.mob.setPos(AerialMovement.feet(enemy.cell,enemy.airOffset));enemy.mob.setDeltaMovement(Vec3.ZERO);}
                else if(enemy.amphibious){enemy.mob.setPos(AmphibiousMovement.holdFeet(level,enemy.cell,enemy.airOffset));enemy.mob.setDeltaMovement(Vec3.ZERO);}
                // A commanded companion never continues on its own: the controller decides whether to attack,
                // step again or hand the turn over. No AI follow-up and no automatic turn advance here.
                if (enemy.companionAdapter != null) {
                    enemyDiveAttackIndex = -1;
                    enemyDiveAttacked = false;
                    enemyDiveReservedCost = 0;
                    sendState();
                    return;
                }
                if(enemyDiveAttackIndex>=0){enemyDiveAttackIndex=-1;advanceTurn();}
                else if (!targetLost(enemy)) resolveAiAction(enemy,ai.afterMovement(aiContext(enemy)));
                else if (!replanAfterLostTarget(enemy)) advanceTurn();
                return;
            }
            GridPos stepTarget = enemyPath.get(enemyPathIndex);
            // The terrain this route was planned through may have changed under it: somebody closed the door
            // again, a block went up, a unit stepped in. Only a door-aware actor rechecks its ground steps here,
            // so no other ground AI changes; the steps it will not walk are given back and the turn ends
            // instead of walking through a solid cell.
            DoorRouteTerrain stepTerrain = doorTerrain(enemy);
            if (stepTerrain != null && !stepTerrain.canEnter(enemy.cell, stepTarget)) {
                int unused = enemyPath.size() - enemyPathIndex;
                enemy.ap = Math.min(enemy.maxAp, enemy.ap + unused * enemy.moveCost + enemyDiveReservedCost);
                enemyDiveReservedCost = 0;
                enemyMoving = false;
                enemyStepping = false;
                enemyPath = List.of();
                enemyDiveAttackIndex = -1;
                journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_ROUTE_BLOCKED,
                        BattleText.name(enemy.mob)));
                sendState();
                advanceTurn();
                return;
            }
            enemyStepTarget = stepTarget;
            enemyPathIndex++;
            enemyStepFrom = enemy.mob.position();
            faceDirection(enemy.mob, enemyStepTarget);
            enemyStepProgress = 0;
            enemyStepping = true;
        }
        enemyStepProgress++;
        double progress = Math.min(1.0D, enemyStepProgress / (double) Math.max(1, stepTicks));
        Vec3 target=enemy.flying?AerialMovement.feet(enemyStepTarget,enemy.airOffset)
                :enemy.amphibious?AmphibiousMovement.holdFeet(level,enemyStepTarget,enemy.airOffset)
                :centerOf(enemyStepTarget);
        Vec3 next=enemyStepFrom.lerp(target,progress);
        if(enemy.flying&&!AerialMovement.isSegmentClear(level,enemy.mob,enemy.mob.position(),next)) {
            int unused=enemyPath.size()-enemyPathIndex+1;
            enemy.ap=Math.min(enemy.maxAp,enemy.ap+unused*enemy.moveCost+enemyDiveReservedCost);
            enemyDiveReservedCost=0;
            enemyMoving=false;enemyStepping=false;enemyPath=List.of();enemyDiveAttackIndex=-1;
            journal.record("enemy",BattleText.translatable(BattleText.KEY_ENEMY_FLIGHT_BLOCKED,
                    BattleText.name(enemy.mob)));
            advanceTurn();return;
        }
        // The water it planned through may be gone: a drained cell, a closed shore or a body that stepped into
        // the route stops it here. The whole remaining route is re-checked against the live world before a single
        // tick of it is walked, so the actor never crosses a stale water route through dry air; the steps it will
        // not walk are given back and the turn ends.
        if(enemy.amphibious&&!enemyAmphibiousRouteHolds(enemy)) {
            int unused=enemyPath.size()-enemyPathIndex+1;
            enemy.ap=Math.min(enemy.maxAp,enemy.ap+unused*enemy.moveCost+enemyDiveReservedCost);
            enemyDiveReservedCost=0;
            enemyMoving=false;enemyStepping=false;enemyPath=List.of();enemyDiveAttackIndex=-1;
            journal.record("enemy",BattleText.translatable(BattleText.KEY_ENEMY_SWIM_BLOCKED,
                    BattleText.name(enemy.mob)));
            sendState();
            advanceTurn();return;
        }
        // The step itself is the real route: a step up rises and then moves across, a step down moves across and
        // then drops, and the position is the point of that path at this progress - exactly the legs the rule
        // above proved clear.
        if(enemy.amphibious) next=amphibiousStepPoint(enemyStepFrom,target,progress);
        enemy.mob.setPos(next);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        if (progress >= 1.0D) {
            enemy.cell = enemyStepTarget;
            enemy.mob.setPos(target);
            enemyStepping = false;
            if(enemyDiveAttackIndex==enemyPathIndex-1&&!enemyDiveAttacked) {
                enemyDiveAttacked=true;
                int reserved = enemyDiveReservedCost;
                enemyDiveReservedCost = 0;
                AiContext strikeContext = aiContext(enemy);
                if(strikeContext.target() != null && strikeContext.inMeleeRange(enemy.cell,strikeContext.targetCell())
                        && strikeContext.hasLineOfSight(enemy.cell,strikeContext.targetCell())) {
                    if (performMelee(enemy, strikeContext.target())) enemy.paidActions++;
                    else enemy.ap=Math.min(enemy.maxAp,enemy.ap+reserved);
                } else {
                    enemy.ap=Math.min(enemy.maxAp,enemy.ap+reserved);
                    journal.record("enemy",BattleText.translatable(BattleText.KEY_ENEMY_DIVE_MISSED));
                }
                sendState();
            }
        }
    }

    /**
     * One surface step of a spider: the same animation budget, the same re-check before every edge and the same
     * bounded hand-back as an ordinary move, only along real surface nodes instead of plain cells.
     *
     * <p>Each edge is re-proved against the live world before a single tick of it is walked - a wall broken in
     * the meantime stops the body where it really is, gives back the edges it will not walk and ends the turn
     * instead of walking through the hole. The route's end and the follow-up melee are the same single
     * {@code afterMovement} call every adapter gets, so a spider can never plan a second route in one turn.</p>
     */
    private void stepSpider(EnemyState enemy) {
        SpiderTraversal walk = enemy.spider;
        if (!walk.walking()) {
            enemyMoving = false;
            enemyStepping = false;
            if (enemy.companionAdapter != null) {
                enemyDiveAttackIndex = -1;
                enemyDiveAttacked = false;
                enemyDiveReservedCost = 0;
                sendState();
                return;
            }
            if (!targetLost(enemy)) resolveAiAction(enemy, ai.afterMovement(aiContext(enemy)));
            else if (!replanAfterLostTarget(enemy)) advanceTurn();
            return;
        }
        if (!enemyStepping) {
            SpiderSurface.Node from = walk.node();
            SpiderSurface.Node to = walk.stepTarget();
            boolean hold = from != null && spiderHoldStillHolds(enemy, from);
            boolean edge = hold && to != null && spiderEdgeStillHolds(enemy, from, to);
            if (!hold || !edge) {
                if (DeveloperTrace.enabled()) {
                    Tactical.LOGGER.info("[Tactical] dev-trace spider edge refused session={} tick={} uuid={} "
                                    + "hold={} edge={} from={} to={}",
                            session.sessionId(), ticks, enemy.mob.getUUID(), hold, edge, from, to);
                }
                stopSpiderSurface(enemy);
                return;
            }
            enemyStepFrom = enemy.mob.position();
            faceDirection(enemy.mob, to.cell());
            enemyStepProgress = 0;
            enemyStepping = true;
            walk.motion(enemyStepFrom);
        }
        SpiderSurface.Node target = walk.stepTarget();
        if (target == null) {
            stopSpiderSurface(enemy);
            return;
        }
        // The leg the body is really on is re-proved on every animation tick: a wall taken out mid-edge, a
        // block placed in front of it, a body stepping into the sweep or the battlefield shrinking stop the
        // body where it really is instead of letting it finish a segment that no longer exists.
        int frames = SpiderSurface.stepFrames(stepTicks, enemyStepFrom, target.feet());
        double progress = Math.min(1.0D, (enemyStepProgress + 1) / (double) frames);
        Vec3 point = SpiderSurface.stepPoint(enemyStepFrom, target.feet(), progress);
        if (!spiderLegStillHolds(enemy, enemy.mob.position(), point, target)) {
            stopSpiderSurface(enemy);
            return;
        }
        enemyStepProgress++;
        enemy.mob.setPos(point);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        walk.motion(point);
        if (progress >= 1.0D) {
            walk.landed();
            SpiderSurface.Node arrived = walk.node();
            enemy.cell = arrived.cell();
            enemy.mob.setPos(arrived.feet());
            enemy.mob.setDeltaMovement(Vec3.ZERO);
            enemyStepping = false;
        }
    }

    /**
     * One frame of a short leap: the same bounded, re-proved animation every other movement here uses, along the
     * one arc that was proposed for this own turn.
     *
     * <p>Before the body is displaced at all, the leg it is about to fly is re-proved as a full-body sweep - a
     * block placed in the arc, a pool, another body, an unloaded chunk or a shrunken battlefield stops it - and
     * so is the landing. If nothing has moved yet the whole leap is refused for free and the body keeps the node
     * it stands on. Once the body really left the floor the leap is not refunded: it is stopped exactly where it
     * really is, the hold is dropped and the existing fall rule owns the rest of the descent. The body is never
     * pulled back to its take-off point and the encounter is never left busy.</p>
     */
    private void stepSpiderLeap(EnemyState enemy) {
        LeapRun run = enemy.leap;
        if (run == null) {
            enemyMoving = false;
            advanceTurn();
            return;
        }
        if (finished || ending) {
            // The encounter is over: no turn is advanced and no fall is started from here.
            enemy.leap = null;
            enemyMoving = false;
            enemyStepping = false;
            return;
        }
        if (enemy.spider == null || run.epoch != turnEpoch() || !isActorTurn(enemy.mob)) {
            abandonLeap(enemy, !run.paid);
            return;
        }
        Vec3 real = enemy.mob.position();
        Vec3 point = run.point(run.frames + 1);
        boolean untouched = run.frames == 0 && !run.paid;
        if (untouched && !spiderLeapLaunchHolds(enemy, run)) {
            // Nothing has moved and nothing is owed: the launch conditions themselves are gone.
            abandonLeap(enemy, true);
            return;
        }
        if (!SpiderLeap.sliceClear(level, enemy.mob, real, point, zone::contains)
                || !SpiderLeap.footPathClear(real, point, cell -> occupiedByOthers(enemy, cell))
                || !spiderLeapLandingHolds(enemy, run)) {
            abandonLeap(enemy, untouched);
            return;
        }
        enemy.mob.setPos(point);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        enemy.spider.motion(point);
        run.frames++;
        if (!run.paid) {
            // The first real displacement is the moment the leap is bought: the frozen quote, one paid action
            // and the single leap this own turn may take, all at this one point. The untouched gate above
            // already proved this pool really covers that exact frozen price, so it is subtracted exactly and
            // never clamped to hide a shortfall.
            run.paid = true;
            enemy.ap -= run.cost;
            enemy.paidActions++;
            enemy.spiderLeapsUsed++;
            if (DeveloperTrace.enabled()) {
                Tactical.LOGGER.info("[Tactical] dev-trace spider leap paid session={} tick={} uuid={} from={} "
                                + "to={} cost={} ap={} frames={}",
                        session.sessionId(), ticks, enemy.mob.getUUID(), run.start, point, run.cost, enemy.ap,
                        run.frames);
            }
            sendState();
        }
        if (run.frames >= run.ticks()) landLeap(enemy, run);
    }

    /**
     * Stop a leap that can no longer be flown and give the body back cleanly.
     *
     * <p>{@code free} is the untouched case: the body never left its node, so nothing was charged, no success
     * was counted and the hold it stands on is kept. Otherwise the leap really happened, its price stays with
     * the actor, and the body stops at the position it really reached - the hold is dropped so the existing
     * fall rule takes over, exactly as any other unsupported unit.</p>
     */
    private void abandonLeap(EnemyState enemy, boolean free) {
        LeapRun run = enemy.leap;
        enemy.leap = null;
        enemyMoving = false;
        enemyStepping = false;
        enemyPath = List.of();
        enemyPathIndex = 0;
        enemyDiveAttackIndex = -1;
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        SpiderTraversal walk = enemy.spider;
        if (walk != null) walk.motion(null);
        if (free && run != null && !run.paid) {
            // Nothing moved, so nothing is owed: the body keeps the node it stands on, but only while the live
            // world still carries that node - otherwise the fall rule must own it, never a phantom hold.
            if (walk != null) walk.heldValid(SpiderSurface.isLegal(level, enemy.mob, walk.node()));
            if (DeveloperTrace.enabled()) {
                Tactical.LOGGER.info("[Tactical] dev-trace spider leap refused free session={} tick={} uuid={} "
                                + "at={} proposal={}", session.sessionId(), ticks, enemy.mob.getUUID(),
                        enemy.mob.position(), run.proposal);
            }
            endSpiderMotionTurn(enemy);
            return;
        }
        stopLeapAtRealPosition(enemy);
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_ROUTE_BLOCKED,
                BattleText.name(enemy.mob)));
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace spider leap stopped session={} tick={} uuid={} real={} "
                            + "paid={} ap={} cell={}", session.sessionId(), ticks, enemy.mob.getUUID(),
                    enemy.mob.position(), run != null && run.paid, enemy.ap, enemy.cell);
        }
        endSpiderMotionTurn(enemy);
    }

    /**
     * Stop an interrupted leap exactly where the body really is and give the pose back.
     *
     * <p>Shared by the executor's own stop and by a turn that moved for any other reason while a body was in the
     * air: the hold is re-read from the real position, a hold the world no longer carries is dropped so the
     * existing fall rule owns the descent, and the body is never moved back to its take-off point.</p>
     */
    private void stopLeapAtRealPosition(EnemyState enemy) {
        SpiderTraversal walk = enemy.spider;
        if (walk != null) walk.motion(null);
        Vec3 real = enemy.mob.position();
        GridPos realCell = new GridPos(Mth.floor(real.x), Mth.floor(real.y + 1.0E-7D), Mth.floor(real.z));
        SpiderSurface.Node node = walk == null ? null : SpiderSurface.nodeAt(level, enemy.mob, realCell, real);
        boolean holds = node != null && SpiderSurface.isLegal(level, enemy.mob, node);
        if (walk != null && node != null) walk.settle(node);
        if (walk != null) walk.heldValid(holds);
        enemy.cell = node == null ? realCell : node.cell();
        if (!holds && enemy.mob instanceof Spider spider) spider.setClimbing(false);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
    }

    /**
     * Set the body down on the landing it really reached and hand the turn over.
     *
     * <p>The landing is re-proved from the real body, then the context is asked exactly once for a follow-up,
     * and only a melee is accepted: no second walk, no second leap and no fresh plan inside this own turn. A
     * landing that finds its opponent gone simply ends the turn - the leap is never refunded and nothing is
     * invented to hit.</p>
     */
    private void landLeap(EnemyState enemy, LeapRun run) {
        SpiderSurface.Node landing = run.proposal.landing();
        enemy.leap = null;
        enemyMoving = false;
        enemyStepping = false;
        enemyPath = List.of();
        enemyPathIndex = 0;
        enemyDiveAttackIndex = -1;
        enemy.mob.setPos(landing.feet());
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        SpiderTraversal walk = enemy.spider;
        boolean holds = SpiderSurface.isLegal(level, enemy.mob, landing);
        if (walk != null) {
            walk.motion(null);
            walk.settle(landing);
            walk.heldValid(holds);
        }
        enemy.cell = landing.cell();
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace spider leap landed session={} tick={} uuid={} at={} "
                            + "holds={} ap={} paid={}", session.sessionId(), ticks, enemy.mob.getUUID(),
                    landing.feet(), holds, enemy.ap, enemy.paidActions);
        }
        if (targetLost(enemy)) {
            sendState();
            advanceTurn();
            return;
        }
        AiAction followUp = ai.afterMovement(aiContext(enemy));
        if (followUp.kind() == AiAction.Kind.MELEE) {
            resolveAiAction(enemy, followUp);
            return;
        }
        sendState();
        advanceTurn();
    }

    /** One edge, re-proved: both nodes legal now, the leg swept, nobody standing on it, inside the zone. */
    private boolean spiderEdgeStillHolds(EnemyState enemy, SpiderSurface.Node from, SpiderSurface.Node to) {
        if (to == null) return false;
        if (occupiedByOthers(enemy, to.cell()) || !zone.contains(to.cell())) return false;
        if (!SpiderSurface.bodyInsideZone(enemy.mob, to, zone::contains)) return false;
        return SpiderSurface.canStep(level, enemy.mob, from, to, zone::contains);
    }

    /** The node the body is standing on still carries it: the wall is really there, or the floor is. */
    private boolean spiderHoldStillHolds(EnemyState enemy, SpiderSurface.Node node) {
        if (node == null) return false;
        if (!zone.contains(node.cell()) || occupiedByOthers(enemy, node.cell())) return false;
        if (!SpiderSurface.bodyInsideZone(enemy.mob, node, zone::contains)) return false;
        return SpiderSurface.isLegal(level, enemy.mob, node);
    }

    /** The part of the edge the body is really about to walk, re-proved before it is displaced any further. */
    private boolean spiderLegStillHolds(EnemyState enemy, Vec3 from, Vec3 to, SpiderSurface.Node target) {
        if (!SpiderSurface.sweptInsideZone(enemy.mob, from, to, zone::contains)) return false;
        if (!spiderLegClear(enemy, from, to)) return false;
        if (occupiedByOthers(enemy, target.cell())) return false;
        return SpiderSurface.isLegal(level, enemy.mob, target);
    }

    /** No solid block and no liquid at all in the swept body of one leg, exactly as a planned edge required. */
    private boolean spiderLegClear(EnemyState enemy, Vec3 from, Vec3 to) {
        AABB swept = SpiderSurface.swept(enemy.mob, from, to);
        return level.noCollision(enemy.mob, swept)
                && !AmphibiousMovement.overlapsBody(level, enemy.mob, swept)
                && !AmphibiousMovement.hazardous(level, swept)
                && !level.containsAnyLiquid(swept);
    }

    /**
     * Stop a spider where it really is and give back exactly the edges it will not walk.
     *
     * <p>No success is counted and nothing is charged again. The body is never pulled back to a node it already
     * left: the encounter re-reads the surface from the real position, keeps the price of every edge that
     * really moved it, and gives back only the edges in front of it. When no legal hold exists where the body
     * really is, the hold is dropped so the existing fall rule - which no longer sees a climbing body - owns it
     * from there.</p>
     */
    private void stopSpiderSurface(EnemyState enemy) {
        SpiderTraversal walk = enemy.spider;
        if (walk == null) {
            advanceTurn();
            return;
        }
        int unused = walk.refundable().size();
        int spent = walk.spentEdges();
        walk.abandonRoute();
        enemy.ap = Math.min(enemy.maxAp, enemy.ap + unused * enemy.moveCost + enemyDiveReservedCost);
        enemyDiveReservedCost = 0;
        enemyPath = List.of();
        enemyPathIndex = 0;
        enemyMoving = false;
        enemyStepping = false;
        enemyDiveAttackIndex = -1;
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        Vec3 real = enemy.mob.position();
        GridPos realCell = new GridPos(net.minecraft.util.Mth.floor(real.x), net.minecraft.util.Mth.floor(real.y),
                net.minecraft.util.Mth.floor(real.z));
        SpiderSurface.Node node = SpiderSurface.nodeAt(level, enemy.mob, realCell, real);
        boolean holds = node != null && SpiderSurface.isLegal(level, enemy.mob, node);
        if (node != null) walk.settle(node);
        walk.heldValid(holds);
        enemy.cell = node == null ? realCell : node.cell();
        if (!holds && enemy.mob instanceof Spider spider) spider.setClimbing(false);
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_ROUTE_BLOCKED,
                BattleText.name(enemy.mob)));
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace spider stop session={} tick={} uuid={} real={} holds={} "
                            + "edgesSpent={} edgesRefunded={} ap={}",
                    session.sessionId(), ticks, enemy.mob.getUUID(), real, holds, spent, unused, enemy.ap);
        }
        endSpiderMotionTurn(enemy);
    }

    /** Publish the fall barrier before handing off an interrupted spider's own turn. */
    private void endSpiderMotionTurn(EnemyState enemy) {
        // Starting the fall next tick leaves a command/recovery window while this unsupported body is in air.
        // Establish it now; advanceTurn then defers through the existing pendingTurnAdvance barrier.
        startFallIfUnsupported(enemy.mob.getUUID(), false, enemy.cell, enemy.mob);
        sendState();
        advanceTurn();
    }

    /** The real point of one amphibious step at this progress, on the leg that step really takes. */
    private static Vec3 amphibiousStepPoint(Vec3 from, Vec3 to, double progress) {
        Vec3 middle = AmphibiousMovement.via(from, to);
        if (middle == null) return from.lerp(to, progress);
        double half = 0.5D;
        return progress <= half
                ? from.lerp(middle, progress / half)
                : middle.lerp(to, (progress - half) / half);
    }

    /**
     * Whether every remaining step of this route is still legal against the live world.
     *
     * <p>Each edge is re-proved from the position the previous edge ends at, including the destination cell
     * itself: a pool that was drained, a shore that was closed or a body that stepped into the route refuses the
     * edge instead of letting the actor finish a route that no longer exists.</p>
     */
    private boolean enemyAmphibiousRouteHolds(EnemyState enemy) {
        if (enemyPath.isEmpty()) return true;
        Vec3 from = enemyStepping ? enemyStepFrom : AmphibiousMovement.holdFeet(level, enemy.cell, enemy.airOffset);
        int start = enemyStepping ? enemyPathIndex - 1 : enemyPathIndex;
        for (int index = Math.max(0, start); index < enemyPath.size(); index++) {
            GridPos step = enemyPath.get(index);
            if (!zone.contains(step) || occupiedByOtherOnly(step)) return false;
            Vec3 to = AmphibiousMovement.holdFeet(level, step, enemy.airOffset);
            if (!AmphibiousMovement.canStep(level, enemy.mob, from, to)) return false;
            from = to;
        }
        return true;
    }

    private static void faceDirection(LivingEntity mob, GridPos target) {
        double dx = target.x() + 0.5D - mob.getX();
        double dz = target.z() + 0.5D - mob.getZ();
        if (dx * dx + dz * dz < 1.0E-4D) {
            return;
        }
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        mob.setYRot(yaw);
        mob.setYHeadRot(yaw);
        mob.setYBodyRot(yaw);
        mob.yRotO = mob.yHeadRotO = mob.yBodyRotO = yaw;
    }

    /**
     * The entity this actor's action must hit: the planned lock while one exists, the legacy current opponent
     * when the turn never locked one.
     *
     * <p>A lock that was established and then lost answers {@code null} instead of quietly picking a new
     * victim, which is what keeps planning and execution on one UUID.</p>
     */
    private LivingEntity actionOpponent(EnemyState state) {
        LivingEntity locked = lockedOpponent(state);
        return locked == null && state.lockedTarget == null ? primaryOpponent(state.mob) : locked;
    }

    /** True when this turn really locked an opponent and that opponent is no longer usable. */
    private boolean targetLost(EnemyState state) {
        return state.lockedTarget != null && lockedOpponent(state) == null;
    }

    /**
     * The opponent this own turn was planned against, re-validated against the live world.
     *
     * <p>Planning and execution have to name the same entity: a plan that says "shoot A" may never resolve
     * into a fresh nearest-target lookup that shoots B. Anything that makes the locked entity illegal (death,
     * a removed participant, leaving the field or zone, no longer opposed) yields {@code null}, and the caller
     * may replan exactly once before the turn ends.</p>
     */
    private LivingEntity lockedOpponent(EnemyState state) {
        if (state.lockedTarget == null) return null;
        LivingEntity entity = participantEntity(state.lockedTarget);
        if (entity == null || entity == state.mob || !entity.isAlive() || entity.isRemoved()
                || entity.level() != level || !opposed(state.mob, entity)) return null;
        GridPos cell = participantCell(entity);
        return cell != null && zone.contains(cell) ? entity : null;
    }

    /**
     * Establish this own turn's opponent lock; false when the actor has no legal opponent at all.
     *
     * <p>The lock is one UUID for the whole turn: planning, the walk and the real strike all name it, and a
     * lost lock allows exactly one bounded replan.</p>
     */
    private boolean lockOpponent(EnemyState state) {
        LivingEntity next = reachableOpponentFirst(state);
        state.lockedTarget = next == null ? null : next.getUUID();
        return next != null;
    }

    /**
     * One bounded replan when the opponent a turn was planned against is gone.
     *
     * @return true when a new plan was already dispatched, so the caller must not also end the turn
     */
    private boolean replanAfterLostTarget(EnemyState state) {
        if (state.targetReplans >= 1 || finished) return false;
        LivingEntity next = reachableOpponentFirst(state);
        if (next == null) return false;
        state.targetReplans++;
        state.lockedTarget = next.getUUID();
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_RETARGET,
                BattleText.name(state.mob), BattleText.name(next)));
        resolveAiAction(state, ai.planTurn(aiContext(state)));
        return true;
    }

    /** A main action that must hit the locked opponent, so losing that opponent cannot be silently re-aimed. */
    private static boolean targetedAction(AiAction.Kind kind) {
        return kind == AiAction.Kind.MELEE || kind == AiAction.Kind.RANGED || kind == AiAction.Kind.SKILL
                || kind == AiAction.Kind.THROW_POTION || kind == AiAction.Kind.FIREBALL_VOLLEY
                || kind == AiAction.Kind.THROW_TRIDENT;
    }

    /**
     * The ranged loadout this actor's own adapter fires, resolved against the adapter's declared weapon type.
     *
     * <p>An AI actor is only armed with the weapon its adapter can actually fire, in the hand the native
     * firing code will use. A caster without a registered adapter has nothing declared, so it falls back to the
     * item-driven rule the preview path always used and never gains a new ability here.</p>
     */
    private MobRangedLoadout mobLoadout(Mob actor) {
        if (actor == null) return null;
        TacticalMobAi adapter = ai.adapter(actor);
        RangedWeapon declared = adapter == null ? null : adapter.rangedWeapon();
        return declared == null ? MobRangedLoadout.of(actor) : MobRangedLoadout.of(declared, actor);
    }
    /**
     * Authoritative legality of this actor's real shot from a hypothetical feet cell.
     *
     * <p>The numbers come from the weapon that would fire it, so a crossbow is never validated on bow
     * parameters. Whether the loaded ammunition is supported is decided at the shot itself, where the refusal
     * can be recorded and the real charge kept: refusing here would let the actor wander around its own
     * unsupported rocket with no explanation.</p>
     */
    private boolean canShootFrom(EnemyState state, LivingEntity opponent, GridPos from) {
        if (opponent == null || from == null) return false;
        MobRangedLoadout loadout = mobLoadout(state.mob);
        if (loadout == null || !(state.mob instanceof net.minecraft.world.entity.monster.RangedAttackMob)) return false;
        if (loadout.weapon() == RangedWeapon.CROSSBOW
                && !(state.mob instanceof net.minecraft.world.entity.monster.CrossbowAttackMob)) return false;
        GridPos target = participantCell(opponent);
        if (target == null) return false;
        ItemStack weapon = loadout.stack(state.mob);
        ItemStack ammo = ammoFor(state.mob, loadout, weapon);
        return Math.hypot(from.x()-target.x(), from.z()-target.z()) <= 16.001
                && BallisticShot.plan(level, state.mob, from, opponent, loadout.weapon(),
                        piercingOf(weapon, ammo)) != null;
    }

    /**
     * One native mob melee against an explicitly chosen target.
     *
     * <p>The automatic AI passes its own primary opponent, a commanded companion passes the participant its
     * controller picked; the damage exit, the sound, the swing, the journal row and the attribution are the
     * same vanilla ones either way. Returns false when nothing was hurt, so the caller can refuse the action
     * instead of charging for it.</p>
     */
    private boolean performMelee(EnemyState enemy, LivingEntity target) {
        if (target == null || !opposed(enemy.mob, target)
                || target.level() != level || !target.isAlive() || target.isRemoved()
                || enemy.mob.getAttribute(Attributes.ATTACK_DAMAGE)==null) return false;
        // The charge decision asked the context; the real hit asks the body. A drowned whose held position cannot
        // touch the target must not damage it, and must therefore not pay either.
        if ((enemy.amphibious || isEndermanActor(enemy.mob))
                && !amphibiousMeleeReach(enemy, enemy.cell, target)) return false;
        // A spider is short: its own box decides, never the grid's one-block tolerance.
        if (enemy.spider != null && !spiderMeleeReach(enemy, enemy.spider.node(), target)) return false;
        GridPos targetCell = participantCell(target);
        if (targetCell != null) faceDirection(enemy.mob, targetCell);
        journal.record("attack", BattleText.translatable(BattleText.KEY_ATTACK_ENEMY_MELEE,
                BattleText.name(enemy.mob), BattleText.name(target)));
        enemy.mob.swing(InteractionHand.MAIN_HAND);
        enemy.mob.setTarget(target);
        return enemy.mob.doHurtTarget(target);
    }

    /**
     * The shared real-body melee gate for the drowned and enderman, keeping tactical grid adjacency.
     *
     * <p>Vanilla decides a melee hit by intersecting {@code Mob#getAttackBoundingBox} - the body box widened by the
     * attack reach - with the target's own hitbox. Grid adjacency says nothing about that, and for a swimmer the
     * vertical part matters: two cells can be adjacent while the bodies are a whole block apart. The box is
     * therefore moved to the position this cell really holds before the intersection is asked for.</p>
     */
    private boolean amphibiousMeleeReach(EnemyState state, GridPos from, LivingEntity target) {
        if (target == null || from == null) return false;
        Vec3 feet = feetAtCell(state, from);
        AABB attackBox = state.mob.getBoundingBox().move(feet.subtract(state.mob.position()))
                .inflate(MELEE_ATTACK_REACH, 0.0D, MELEE_ATTACK_REACH);
        if (!attackBox.intersects(target.getHitbox())) return false;
        return inMeleeRange(from, participantCell(target));
    }

    /** Vanilla's own melee reach widening ({@code Mob.DEFAULT_ATTACK_REACH}); never a per-mob guess. */
    private static final double MELEE_ATTACK_REACH = Math.sqrt(2.04F) - 0.6F;

    // ------------------------------------------------------------------
    // spiders: the surface policy, its price and its real attack box
    // ------------------------------------------------------------------

    /**
     * The feet position one surface node really holds.
     *
     * <p>For the node the body occupies right now the real position is the answer - a body mid-animation or a
     * body displaced by a knockback must be judged where it really is, not where a plan wished it. Every other
     * node answers with the geometry it was resolved from.</p>
     */
    private Vec3 surfaceFeet(EnemyState state, SpiderSurface.Node node) {
        if (node == null) return state.mob.position();
        if (state.spider != null && node.equals(state.spider.node())) return state.mob.position();
        return node.feet();
    }

    /**
     * The shared melee gate for the two vanilla spider types: the real attack box, the encounter's own
     * four-way adjacency, and the real eye position.
     *
     * <p>The box is vanilla's - the body widened horizontally only - so an integer-foot short body does not
     * reach a whole block up merely because the cell is adjacent, while a fractional height is decided by the
     * real intersection instead of a rule about integers. The line of sight starts at the actor's own eye height
     * rather than a fixed one, so a 0.45 tall cave spider is not credited with a 1.5 tall view.</p>
     */
    private boolean spiderMeleeReach(EnemyState state, SpiderSurface.Node node, LivingEntity target) {
        if (target == null || node == null) return false;
        GridPos targetCell = participantCell(target);
        if (targetCell == null || !inMeleeRange(node.cell(), targetCell)) return false;
        Vec3 feet = surfaceFeet(state, node);
        if (!SpiderSurface.attackBoxAt(state.mob, feet).intersects(target.getHitbox())) return false;
        return realEyeLineOfSight(feet, state.mob, target);
    }

    /** A line of sight asked from the real eye, not from a fixed height that flatters a short body. */
    private boolean realEyeLineOfSight(Vec3 feet, LivingEntity viewer, LivingEntity target) {
        Vec3 start = new Vec3(feet.x, feet.y + viewer.getEyeHeight(), feet.z);
        Vec3 end = target.getEyePosition();
        BlockHitResult hit = level.clip(new ClipContext(start, end,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, viewer));
        if (hit.getType() == HitResult.Type.MISS) return true;
        return hit.getLocation().distanceToSqr(start) >= end.distanceToSqr(start) - 0.05D;
    }

    /** How many surface edges this actor can still pay for while keeping one melee affordable. */
    private int spiderEdgeBudget(EnemyState state) {
        if (state == null || state.spider == null) return 0;
        int move = Math.max(1, state.moveCost);
        int reserve = mobMeleeCost(state);
        return Math.max(0, Math.min(SpiderSurface.MAX_SEARCH_NODES, (state.ap - reserve) / move));
    }

    /**
     * Every gate a surface route has to pass, asked once against the live world.
     *
     * <p>Legality of every node, the swept legs between them, the roster and the whole body inside the zone. A
     * refused route charges nothing and is never walked halfway.</p>
     */
    private boolean spiderRouteHolds(EnemyState state, SpiderSurface.Node start, List<SpiderSurface.Node> route) {
        if (state == null || state.spider == null || start == null || route == null || route.isEmpty()) return false;
        if (route.size() > SpiderSurface.MAX_SEARCH_NODES) return false;
        if (!SpiderSurface.routeHolds(level, state.mob, route, start, zone::contains)) return false;
        SpiderSurface.Node previous = start;
        for (SpiderSurface.Node node : route) {
            if (occupiedByOthers(state, node.cell()) || !zone.contains(node.cell())) return false;
            if (!SpiderSurface.bodyInsideZone(state.mob, node, zone::contains)) return false;
            if (!SpiderSurface.canStep(level, state.mob, previous, node, zone::contains)) return false;
            previous = node;
        }
        return true;
    }

    // ------------------------------------------------------------------
    // spiders: the short leap - one bounded proposal, one fixed arc, one price
    // ------------------------------------------------------------------

    /** Quoted price of one short leap this own turn; zero for an actor that cannot leap at all. */
    private int spiderLeapCost(EnemyState state) {
        if (state == null || state.spider == null) return 0;
        return quote(intConfig(TacticalConfig.INSTANCE.spiderLeapApCost, BattleRules.SPIDER_LEAP_COST),
                state.paidActions);
    }

    /**
     * The one bounded leap proposal of this own turn, resolved once and then only re-checked.
     *
     * <p>The cache is keyed on the authoritative turn epoch and this actor's own turn count, so the answer is
     * stable for as long as planning, validation and the commit of that same turn can ask it, and a new own
     * turn - or a new turn generation - resolves a fresh one. The body itself is only asked about the cached
     * landing again, which is what keeps "is a leap available" from turning into a world scan on every getter.</p>
     */
    private SpiderLeap.Proposal spiderLeapProposal(EnemyState state) {
        if (state == null || state.spider == null || finished) return null;
        long epoch = turnEpoch();
        if (state.leapProposalDone && state.leapProposalEpoch == epoch
                && state.leapProposalTurn == state.ownTurns) return state.leapProposal;
        state.leapProposalDone = true;
        state.leapProposalEpoch = epoch;
        state.leapProposalTurn = state.ownTurns;
        state.leapProposal = resolveSpiderLeap(state);
        return state.leapProposal;
    }

    /**
     * Resolve that one proposal against the live world.
     *
     * <p>A leap is only worth having when it really forms an approach: the locked opponent is alive and at a
     * real distance of two to four blocks, the body is not already able to bite it, this own turn has not
     * leaped yet, and one of at most sixteen real landing positions is a legal floor from which the shared
     * native attack gate reaches that opponent with a clear arc on top.</p>
     */
    private SpiderLeap.Proposal resolveSpiderLeap(EnemyState state) {
        SpiderTraversal walk = state.spider;
        if (walk == null || walk.walking() || state.leap != null || state.spiderLeapsUsed > 0) return null;
        if (!SpiderSurface.controllable(state.mob)) return null;
        LivingEntity target = actionOpponent(state);
        if (target == null || !opposed(state.mob, target)) return null;
        SpiderSurface.Node here = walk.node();
        if (here == null || here.onWall()) return null;
        if (spiderMeleeReach(state, here, target)) return null;
        if (spiderLeapCost(state) <= 0) return null;
        java.util.Optional<SpiderLeap.Proposal> found = SpiderLeap.propose(level, state.mob, here, target,
                cell -> occupiedByOthers(state, cell), zone::contains,
                node -> spiderMeleeReach(state, node, target));
        if (DeveloperTrace.enabled() && found.isEmpty()) {
            Tactical.LOGGER.info("[Tactical] dev-trace spider leap declined session={} tick={} uuid={} here={} "
                            + "target={} feet={} targetFeet={} range={}", session.sessionId(), ticks,
                    state.mob.getUUID(), here, participantCell(target), state.mob.position(), target.position(),
                    SpiderLeap.rangeTo(state.mob, target));
        }
        return found.orElse(null);
    }

    /**
     * Whether this actor may spend this own turn on the leap right now, from the same state the commit uses.
     *
     * <p>The price, the unused quota and the cached proposal are the whole answer: nothing here moves, charges
     * or searches for a second landing.</p>
     */
    private boolean spiderCanLeap(EnemyState state) {
        if (state == null || state.spider == null || finished || ending) return false;
        if (state.leap != null || state.spiderLeapsUsed > 0 || state.spider.walking()) return false;
        if (!isActorTurn(state.mob) || isBusy()) {
            if (DeveloperTrace.enabled()) {
                Tactical.LOGGER.info("[Tactical] dev-trace spider leap not now session={} tick={} uuid={} "
                                + "actorTurn={} busy={} fall={}", session.sessionId(), ticks, state.mob.getUUID(),
                        isActorTurn(state.mob), isBusy(), terrainFall.busy());
            }
            return false;
        }
        int cost = spiderLeapCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        return spiderLeapProposal(state) != null;
    }

    /**
     * Whether the landing this leap is already flying towards is still a real place to come down.
     *
     * <p>Only terrain, the roster and the battlefield are re-proved here. The opponent is deliberately not
     * part of it: once the body has left the floor a vanished target changes what happens after the landing,
     * never whether the leap itself may finish - a leap is not refunded and never becomes a fall because the
     * victim stepped away.</p>
     */
    private boolean spiderLeapLandingHolds(EnemyState state, LeapRun run) {
        if (state == null || run == null) return false;
        SpiderSurface.Node landing = run.proposal.landing();
        if (!zone.contains(landing.cell()) || occupiedByOthers(state, landing.cell())) return false;
        if (!SpiderSurface.bodyInsideZone(state.mob, landing, zone::contains)) return false;
        return SpiderSurface.isLegal(level, state.mob, landing);
    }

    /** Every gate the commit needs, asked once against the cached proposal and the live world. */
    private boolean spiderLeapStillHolds(EnemyState state, SpiderLeap.Proposal proposal) {
        if (state == null || state.spider == null || proposal == null) return false;
        if (state.spiderLeapsUsed > 0 || state.spider.walking()) return false;
        LivingEntity target = actionOpponent(state);
        if (target == null || !opposed(state.mob, target)) return false;
        if (!proposal.from().equals(state.spider.node())) return false;
        if (!SpiderSurface.isLegal(level, state.mob, proposal.from())) return false;
        if (spiderMeleeReach(state, proposal.from(), target)) return false;
        Vec3 start = state.mob.position();
        if (!SpiderLeap.inRange(state.mob, target)) return false;
        if (!zone.contains(proposal.landing().cell())
                || occupiedByOthers(state, proposal.landing().cell())) return false;
        if (!SpiderSurface.bodyInsideZone(state.mob, proposal.landing(), zone::contains)) return false;
        if (!spiderMeleeReach(state, proposal.landing(), target)) return false;
        return SpiderLeap.arcHolds(level, state.mob, start, proposal,
                cell -> occupiedByOthers(state, cell), zone::contains);
    }

    /**
     * Every gate the launch itself has to pass again at the first frame of the arc.
     *
     * <p>The commit and the first real displacement are different ticks, and anything may happen between them:
     * the floor under the take-off can be taken away, the rest of the arc can be sealed, the opponent can leave
     * the terms the leap was priced under, or the pool can be spent elsewhere. Until the body has really moved
     * nothing has been charged, so a failure here is refused for free - and it is proved against the same cached
     * proposal: no second search, no refreshed price, no widened budget.</p>
     */
    private boolean spiderLeapLaunchHolds(EnemyState state, LeapRun run) {
        if (state == null || run == null || state.spider == null) return false;
        if (finished || ending) return false;
        if (run.epoch != turnEpoch() || !isActorTurn(state.mob)) return false;
        if (!state.mob.isAlive() || state.mob.isRemoved() || state.mob.level() != level) return false;
        // The frozen price has to still fit the pool exactly; a shortfall is never masked by a clamp.
        if (state.ap < run.cost) return false;
        if (state.spiderLeapsUsed > 0) return false;
        if (!run.proposal.from().equals(state.spider.node())) return false;
        // The floor it stands on is still a real floor, and the opponent is still one it cannot already bite.
        if (!SpiderSurface.isLegal(level, state.mob, run.proposal.from())) return false;
        LivingEntity target = lockedOpponent(state);
        if (target == null) return false;
        if (spiderMeleeReach(state, run.proposal.from(), target)) return false;
        if (!SpiderLeap.inRange(state.mob, target)) return false;
        // The whole arc is proved again, on the same proposal, with the same roster and zone gates.
        return SpiderLeap.arcHolds(level, state.mob, state.mob.position(), run.proposal,
                cell -> occupiedByOthers(state, cell), zone::contains)
                && spiderLeapLandingHolds(state, run);
    }

    /** Resolve one spider's held surface again from where its body really is, dropping any stale route. */
    private void resyncSpiderSurface(EnemyState state, GridPos cell) {
        if (state == null || state.spider == null || cell == null) return;
        if (!(state.mob instanceof Spider spider)) return;
        state.spider.abandonRoute();
        SpiderSurface.Node node = SpiderSurface.nodeAt(level, spider, cell, spider.position());
        if (node != null) state.spider.settle(node);
        // The hold is only as good as the live world says it is; the native movement gate answers from this.
        state.spider.heldValid(node != null && SpiderSurface.isLegal(level, spider, node));
        enemyStepping = false;
    }

    /**
     * Whether the surface state of every spider still holds, once per encounter tick.
     *
     * <p>A wall that is gone must not remain a phantom hold: the native climbing bit is cleared first and the
     * hold is dropped, so the existing fall rule then sees an unsupported body instead of a unit carrying
     * itself, and the encounter's own descent settles the landing. Nothing about the surface is fabricated to
     * keep a body in place - a node the world no longer carries is reported as such, and the outcome is the
     * same one every other unsupported unit gets.</p>
     */
    /**
     * Start the real descent for any controlled body of this family that is really in the air.
     *
     * <p>This is the sub-block case: a body interrupted part-way through an edge has a solid block under its
     * own cell and is still not standing. Nothing else would notice it, because the ordinary support check only
     * asks what is under the cell.</p>
     */
    private void maintainSlimeHold() {
        if (finished || ending) return;
        for (EnemyState state : List.copyOf(enemies.values())) {
            if (state.slime == null || state.hop != null) continue;
            if (!(state.mob instanceof Slime slime)) continue;
            if (!slime.isAlive() || slime.isRemoved() || slime.level() != level) continue;
            if (terrainFall.unit(slime.getUUID()) != null) continue;
            // A held node is only true while the whole real body still stands on it. A height above it, a
            // different X/Z, or one lost support column under the real footprint are all the same answer: this
            // node is no longer where the body is, and continuing to hold it would keep an illegal foot
            // surface - a body standing over a hole it never swept through.
            if (SlimeGround.holds(level, slime, state.slime)) continue;
            // The real feet are the truth: a legal real stand is adopted exactly where the body is, with no
            // cell-centre rebuild and no lateral move, and the pose seam keeps pinning that real sample.
            SlimeGround.Node real = SlimeGround.heldNode(level, slime).orElse(null);
            if (real != null) {
                state.slime = real;
                state.cell = real.cell();
                slime.setOnGround(true);
                continue;
            }
            // Anything else is not standing: the descent owns the body, and it is established here, on the
            // encounter's own tick, before the seam can pin a position nothing supports.
            startSlimeFall(state);
        }
    }

    private void maintainSpiderSurfaces() {
        for (EnemyState state : List.copyOf(enemies.values())) {
            SpiderTraversal walk = state.spider;
            if (walk == null) continue;
            if (state.mob.isRemoved() || !state.mob.isAlive()) continue;
            // An edge in flight is re-proved on every animation tick by the executor itself.
            if (walk.walking() || state.leap != null) {
                walk.heldValid(true);
                continue;
            }
            SpiderSurface.Node node = walk.node();
            if (SpiderSurface.isLegal(level, state.mob, node)) {
                walk.heldValid(true);
                continue;
            }
            // The support is gone. Drop the claim, clear the borrowed climbing bit and let the fall rule ask.
            walk.heldValid(false);
            if (!node.onWall()) continue;
            if (state.mob instanceof Spider spider) spider.setClimbing(false);
            state.mob.setDeltaMovement(Vec3.ZERO);
            state.mob.fallDistance = 0.0F;
            walk.settle(SpiderSurface.Node.groundAt(node.cell(), state.mob.position()));
        }
    }

    /** Legacy name: attacks this actor's locked opponent, never its allied owner. */
    private void attackPlayer(EnemyState enemy) {
        int cost = mobMeleeCost(enemy);
        AiContext context = aiContext(enemy);
        if (context.target() == null || enemy.ap < cost || !context.inMeleeRange(enemy.cell, context.targetCell())
                || !context.hasLineOfSight(enemy.cell, context.targetCell())) return;
        if (performMelee(enemy, context.target())) { enemy.ap -= cost; enemy.paidActions++; }
    }

    // ------------------------------------------------------------------
    // wooden doors: route snapshot and the one real break
    // ------------------------------------------------------------------

    /** Local door-route search budget. It is bounded, local and never force-loads a chunk. */
    private static final int DOOR_ROUTE_BUDGET = 2048;
    /** Fixture-only budget override; 0 keeps the shipped budget. */
    private static int fixtureDoorRouteBudget;

    /**
     * Fixture-only: shrink (or restore with 0) the door-route budget.
     *
     * <p>The undecided branch - "the search ran out of budget, so nothing is proven" - cannot be reached on a
     * small fixture map without a fake, because a real battle zone always fits inside the shipped budget. This
     * is the same kind of fixture-only hook as the injected admission faults, and it never changes behaviour
     * unless a fixture asks for it.</p>
     */
    static void fixtureDoorRouteBudget(int budget) { fixtureDoorRouteBudget = Math.max(0, budget); }

    private static int doorRouteBudget() {
        return fixtureDoorRouteBudget > 0 ? fixtureDoorRouteBudget : DOOR_ROUTE_BUDGET;
    }

    /**
     * Fixture-only: make the real removal call fail, so the transactional recovery can be exercised.
     *
     * <p>A door never refuses removal by itself, so the "removal failed after one half was already cleared"
     * path has no natural trigger. Like the injected admission faults, this changes nothing unless a fixture
     * asks for it, and the recovery it exercises is the shipped code.</p>
     */
    private static boolean fixtureRefuseDoorRemoval;

    /** Fixture-only: refuse (or allow, with false) the next real door removals. */
    static void fixtureRefuseDoorRemoval(boolean refuse) { fixtureRefuseDoorRemoval = refuse; }

    /**
     * The door-aware terrain, but only for an actor whose own adapter declares that it breaks doors.
     *
     * <p>Every other melee actor keeps the plain navigator, so no other creature gains a door adjacency. The
     * same view also decides what an <em>already open</em> door means, because the plain terrain adapter refuses
     * the thin leaf of an open door as well.</p>
     */
    private DoorRouteTerrain doorTerrain(EnemyState state) {
        if (state == null || state.flying) return null;
        TacticalMobAi adapter = ai.adapter(state.mob);
        if (adapter == null || !adapter.breaksDoors()) return null;
        return new DoorRouteTerrain(level, state.mob, zone::contains, this::occupied);
    }

    /**
     * Everything the door tactics need, read once from the same terrain the action is charged on.
     *
     * <p>The door-free route is asked first and always. The wooden-door route is only asked when the first
     * answer was a real "no way": a budget or loaded-area limit stays undecided and can never justify a break.
     * A route is AP-independent on purpose, so a detour this turn cannot finish still counts as a detour.</p>
     */
    private VindicatorRoute vindicatorRoute(EnemyState state) {
        LivingEntity opponent = actionOpponent(state);
        GridPos target = participantCell(opponent);
        DoorRouteTerrain terrain = doorTerrain(state);
        if (opponent == null || target == null || terrain == null) return VindicatorRoute.NONE;
        int budget = doorRouteBudget();
        DoorRoutePlanner.Route open = undecided(DoorRoutePlanner.open(terrain, state.cell,
                engagementCells(state, target, false), budget), terrain);
        DoorRoutePlanner.Route doors = open.status() == DoorRoutePlanner.Status.UNREACHABLE
                ? undecided(DoorRoutePlanner.throughDoors(terrain, state.cell,
                        engagementCells(state, target, true), budget), terrain)
                : DoorRoutePlanner.Route.UNREACHABLE;
        return new VindicatorRoute(open, doors, canBreakWoodenDoors(), mobDoorBreakCost(state));
    }

    /**
     * The cells from which this actor could really strike that opponent, in the world this search assumes.
     *
     * <p>A cell that is merely next to the opponent is not an engagement cell: a wall, a closed door or an
     * open leaf between the two cells blocks the swing, and planning to a cell the actor cannot actually hit
     * from would produce a route that ends in nothing. The open search therefore uses the real line of sight.
     * The door search uses a virtual line in which a closed wooden door is already gone - such a route is only
     * chosen when that door is the one this turn would break, and the real line of sight is asked again at the
     * moment the axe really swings.</p>
     */
    private Predicate<GridPos> engagementCells(EnemyState state, GridPos target, boolean throughDoors) {
        return cell -> !cell.equals(target) && !occupied(cell) && inMeleeRange(cell, target)
                && (throughDoors ? hasLineOfSightThroughDoors(cell, target, state.mob)
                                 : hasLineOfSight(cell, target, state.mob));
    }

    /**
     * Exact native sight in the virtual stance after removing the door the candidate cell stands in.
     * Doors elsewhere are not part of that stance and keep their real collision shapes.
     */
    private boolean hasLineOfSightThroughDoors(GridPos from, GridPos to, LivingEntity viewer) {
        java.util.Objects.requireNonNull(viewer, "line-of-sight viewer");
        Vec3 start = new Vec3(from.x() + 0.5D, from.y() + 1.5D, from.z() + 0.5D);
        Vec3 end = new Vec3(to.x() + 0.5D, to.y() + 1.0D, to.z() + 0.5D);
        // A sight query must not force-load an otherwise unknown corner chunk.
        for (int x = (int) Math.floor(Math.min(start.x, end.x)); x <= (int) Math.floor(Math.max(start.x, end.x)); x++) {
            for (int y = (int) Math.floor(Math.min(start.y, end.y)); y <= (int) Math.floor(Math.max(start.y, end.y)); y++) {
                for (int z = (int) Math.floor(Math.min(start.z, end.z)); z <= (int) Math.floor(Math.max(start.z, end.z)); z++) {
                    if (!level.isLoaded(new BlockPos(x, y, z))) return false;
                }
            }
        }
        BlockPos lower = blockOf(from);
        BlockPos upper = lower.above();
        if (!level.isLoaded(lower) || !level.isLoaded(upper)) return false;
        BlockState lowerState = level.getBlockState(lower);
        BlockState upperState = level.getBlockState(upper);
        boolean ignoreCandidateDoor = isClosedWoodenDoor(lowerState, lower, DoubleBlockHalf.LOWER)
                && isClosedWoodenDoor(upperState, upper, DoubleBlockHalf.UPPER)
                && upperState.is(lowerState.getBlock());
        BlockHitResult hit = level.clip(new ClipContext(start, end,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, viewer) {
            @Override
            public net.minecraft.world.phys.shapes.VoxelShape getBlockShape(BlockState blockState,
                    net.minecraft.world.level.BlockGetter world, BlockPos pos) {
                if (ignoreCandidateDoor && (pos.equals(lower) || pos.equals(upper))) {
                    return net.minecraft.world.phys.shapes.Shapes.empty();
                }
                return super.getBlockShape(blockState, world, pos);
            }
        });
        return hit.getType() == HitResult.Type.MISS
                || hit.getLocation().distanceToSqr(start) >= end.distanceToSqr(start) - 0.05D;
    }

    /**
     * The same legal hostile pool {@link #primaryOpponent} draws from, nearest first with the UUID tie-break.
     *
     * <p>Only the hostile pool is exposed: a door-capable actor may prefer a reachable opponent over a nearer
     * one that is sealed away, and that is a question about this battle's opponents. The older friendly
     * target pool and the global aggro rules are not touched.</p>
     */
    private List<LivingEntity> hostileOpponentPool(Mob actor) {
        List<LivingEntity> pool = new ArrayList<>();
        for (PlayerMember member : members.values()) {
            ServerPlayer player = member.entity;
            if (!player.isAlive() || player.isRemoved() || player.level() != level) continue;
            PlayerParticipant state = memberState(player);
            if (state == null || !zone.contains(state.cell())) continue;
            if (!opposed(actor, player)) continue;
            pool.add(player);
        }
        for (EnemyState state : enemies.values()) {
            Mob mob = state.mob;
            if (state.companionAdapter == null || mob == actor) continue;
            if (!mob.isAlive() || mob.isRemoved() || mob.level() != level) continue;
            if (!zone.contains(state.cell)) continue;
            if (!opposed(actor, mob)) continue;
            pool.add(mob);
        }
        pool.sort(Comparator.comparingDouble((LivingEntity entity) -> entity.distanceToSqr(actor))
                .thenComparing(entity -> entity.getUUID().toString()));
        return pool;
    }

    /**
     * Within the same legal pool, take the nearest opponent that can really be reached and hit without
     * breaking anything; only then fall back to the nearest opponent at all.
     *
     * <p>This is the approved "a reachable opponent in the same pool wins over a nearer one behind a wall"
     * rule, and it is asked only of an actor whose adapter breaks doors - every other actor keeps the plain
     * nearest rule it always had. The order is distance then UUID, so the choice is stable and cannot
     * oscillate between two candidates at the same distance.</p>
     */
    private LivingEntity reachableOpponentFirst(EnemyState state) {
        LivingEntity nearest = primaryOpponent(state.mob);
        if (nearest == null || state.side != BattleSide.HOSTILE) return nearest;
        DoorRouteTerrain terrain = doorTerrain(state);
        if (terrain == null) return nearest;
        for (LivingEntity candidate : hostileOpponentPool(state.mob)) {
            GridPos target = participantCell(candidate);
            if (target == null) continue;
            if (DoorRoutePlanner.open(terrain, state.cell, engagementCells(state, target, false),
                    doorRouteBudget()).found()) {
                // The pool is nearest first, so the first reachable candidate is the nearest reachable one -
                // including the nearest opponent itself when it really can be reached.
                return candidate;
            }
        }
        return nearest;
    }

    /** An unloaded column is not a wall: the exhaustive search answer becomes "not decided". */
    private static DoorRoutePlanner.Route undecided(DoorRoutePlanner.Route route, DoorRouteTerrain terrain) {
        return route.status() == DoorRoutePlanner.Status.UNREACHABLE && terrain.sawUnloaded()
                ? DoorRoutePlanner.Route.LIMIT_REACHED : route;
    }

    /**
     * Encounter-level permission for a wooden door: ordinary or hard difficulty and mob griefing.
     *
     * <p>This is what the plan needs to know. The per-block rule, the entity-griefing event and the cancellable
     * break event are asked again at the break itself, where a refusal costs nothing.</p>
     */
    private boolean canBreakWoodenDoors() {
        Difficulty difficulty = level.getDifficulty();
        if (difficulty != Difficulty.NORMAL && difficulty != Difficulty.HARD) return false;
        return level.getGameRules().getBoolean(GameRules.RULE_MOBGRIEFING);
    }

    /** One door pair is one object, so one break has exactly one price. */
    private int mobDoorBreakCost(EnemyState enemy) {
        return quote(intConfig(TacticalConfig.INSTANCE.breakApCost, ApCalculator.BREAK_COST), enemy.paidActions);
    }

    /**
     * Break one closed wooden door pair as this own turn's main action.
     *
     * <p>Order matters. Everything is re-checked against the live world after the plan was made: the same pair
     * is still there, still closed, still wooden, loaded and inside this battle; this actor still stands in
     * front of it; the real vanilla protection chain allows it; the events did not swap the door out from under
     * the removal; nothing that stands on the upper half would lose its footing. Only then do the two blocks go
     * away - as one object, with one drop - and only then is the price committed once. A refusal charges
     * nothing and keeps the remaining AP, and the turn always ends afterwards so nobody gets a free axe swing
     * through the new doorway.</p>
     *
     * <p>The vanilla chain is {@code CommonHooks.canEntityDestroy}: it already checks the loaded chunk, the
     * entity-griefing event, the block's own {@code canEntityDestroy} and the cancellable
     * {@code LivingDestroyBlockEvent}. Nothing is posted a second time here, and the player-only break event is
     * not borrowed as if it were entity protection.</p>
     */
    private boolean breakDoor(EnemyState state, DoorRoutePlanner.Door door) {
        if (door == null || !(state.mob instanceof Vindicator) || state.flying) return false;
        if (!isActorTurn(state.mob) || isBusy()) return false;
        int cost = mobDoorBreakCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        BlockPos lower = blockOf(door.lower());
        BlockPos upper = blockOf(door.upper());
        if (!zone.contains(door.lower()) || !zone.contains(door.upper())
                || !level.isLoaded(lower) || !level.isLoaded(upper)) return refuseDoorBreak(state);
        BlockState lowerState = level.getBlockState(lower);
        BlockState upperState = level.getBlockState(upper);
        // The same pair, still closed, still one wooden door - read now, not from the plan.
        if (!isClosedWoodenDoor(lowerState, lower, DoubleBlockHalf.LOWER)
                || !isClosedWoodenDoor(upperState, upper, DoubleBlockHalf.UPPER)
                || !upperState.is(lowerState.getBlock())) return refuseDoorBreak(state);
        // The approved standing: the actor is in the cell right in front of that door, on its layer.
        DoorRouteTerrain terrain = doorTerrain(state);
        if (terrain == null || !terrain.standsInFrontOf(state.cell, door)
                || !terrain.canEnterThroughDoor(state.cell, door.lower(), door)) return refuseDoorBreak(state);
        if (!CommonHooks.canEntityDestroy(level, lower, state.mob)
                || !CommonHooks.canEntityDestroy(level, upper, state.mob)) return refuseDoorBreak(state);
        // A callback may have replaced either half; the pair this action priced has to still be the pair here.
        if (level.getBlockState(lower) != lowerState || level.getBlockState(upper) != upperState) {
            return refuseDoorBreak(state);
        }
        // Nothing may be dropped out of the battle: a unit can stand on the upper half, so the same support
        // gate the block commands use runs first - and it runs on the world where both halves are gone, which
        // is the object this action really removes.
        if (!precheckLosingSupport(lower, upper)) return refuseDoorBreak(state);

        // One object, one drop, one transaction. Removing either half with shape updates makes the other half's
        // own updateShape destroy it - and that nested destroy drops the door's loot a second time. So the upper
        // half is cleared with the shape switch off (clients are still told) and only the lower half goes
        // through the real destroy path: that path drops the door's own loot exactly once, plays the real break
        // particles and still publishes the block-destroy event, and the remaining neighbours of the pair are
        // updated there.
        level.setBlock(upper, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(),
                Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        boolean destroyed = !fixtureRefuseDoorRemoval && level.destroyBlock(lower, true, state.mob, 512);
        level.levelEvent(1021, lower, 0);
        // Success is the world's own answer, not one return value: both halves really gone, and no half left
        // behind. A refusal that already took one half away is repaired before giving up, so the object the
        // plan priced is never left half open.
        boolean gone = level.getBlockState(lower).isAir() && level.getBlockState(upper).isAir();
        if (!destroyed || !gone) {
            if (level.getBlockState(lower) == lowerState && level.getBlockState(upper).isAir()) {
                // Give back only the half this call cleared, and only while that position is still empty: an
                // external callback that put something else there keeps its own block, and nothing is dropped
                // a second time by this restore.
                level.setBlock(upper, upperState, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
            }
            return refuseDoorBreak(state);
        }

        state.ap -= cost;
        state.paidActions++;
        journal.record("attack", BattleText.translatable(BattleText.KEY_ENEMY_BREAK_DOOR,
                BattleText.name(state.mob), BattleText.literal(door.lower().toString())));
        // The removal may have taken somebody's footing; the existing fall gate and the existing reachability
        // refresh do the rest on the real world.
        beginTerrainFallIfNeeded();
        sendState();
        return true;
    }

    /** A refused break changes nothing: no door, no price, no paid action. */
    private boolean refuseDoorBreak(EnemyState state) {
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_DOOR_REFUSED,
                BattleText.name(state.mob)));
        sendState();
        return false;
    }

    /** The same "one wooden door half" rule the terrain view uses, stated once for the removal path. */
    private static boolean isClosedWoodenDoor(BlockState blockState, BlockPos pos, DoubleBlockHalf half) {
        return blockState.getBlock() instanceof DoorBlock door && blockState.is(BlockTags.WOODEN_DOORS)
                && door.type().canOpenByHand() && !blockState.getValue(DoorBlock.OPEN)
                && blockState.getValue(DoorBlock.HALF) == half;
    }

    private static BlockPos blockOf(GridPos cell) { return new BlockPos(cell.x(), cell.y(), cell.z()); }


    /**
     * One native ranged main action, for the weapon this actor's own adapter fires.
     *
     * <p>The price is frozen before any native side effect. A shot that breaks the crossbow used to be
     * repriced at zero after the fact, which made a real shot free; the quote is read from the weapon the turn
     * really holds, before loading and before firing, and that same number is committed once a real projectile
     * exists.</p>
     *
     * <p>Loading and firing are one bounded transaction over the two hand stacks, the real charged
     * projectiles, the charge pose and the actor's own aim. Vanilla clears the charged projectiles and spends
     * durability before the projectile joins the world, so a cancelled join leaves real changes behind:
     * producing no projectile at all restores exactly those hand stacks and gives the actor no cost. Anything
     * that did produce a projectile is final: a later miss, block or cancelled hit refunds nothing.</p>
     */
    private void shootOpponent(EnemyState enemy) {
        MobRangedLoadout loadout = mobLoadout(enemy.mob);
        LivingEntity target = actionOpponent(enemy);
        if (loadout == null || target == null
                || !(enemy.mob instanceof net.minecraft.world.entity.monster.RangedAttackMob ranged)) return;
        if (loadout.weapon() == RangedWeapon.CROSSBOW
                && !(enemy.mob instanceof net.minecraft.world.entity.monster.CrossbowAttackMob)) return;
        // Frozen here, before the load and before the native fire: this is the price that will be committed.
        int cost = mobRangedCost(enemy);
        if (cost <= 0 || enemy.ap < cost) return;
        RangedTransaction transaction = RangedTransaction.begin(enemy.mob, loadout);
        if (loadout.weapon() == RangedWeapon.CROSSBOW) {
            ItemStack held = loadout.stack(enemy.mob);
            if (loadedFirework(held)) {
                // A loaded rocket is real ammunition this ruleset does not model. Refuse the shot and keep the
                // real load: firing it on arrow numbers would be a passing fixture with wrong physics.
                refuseShot(enemy, BattleText.KEY_ENEMY_ROCKET_UNSUPPORTED);
                return;
            }
            if (!CrossbowItem.isCharged(held)) {
                boolean loaded = false;
                try {
                    loaded = loadCrossbow(enemy.mob, loadout);
                } catch (RuntimeException failure) {
                    Tactical.LOGGER.error("[Tactical] native crossbow load failed for {}", enemy.mob.getUUID(), failure);
                }
                if (!loaded) {
                    transaction.restore();
                    refuseShot(enemy, BattleText.KEY_ENEMY_NO_SHOT);
                    return;
                }
            }
        }
        // The native load ran on the real stack: re-check that this action still points at the same opponent
        // and that the hand still holds the weapon this shot was planned for.
        if (actionOpponent(enemy) != target || !transaction.stillHoldsWeapon()) {
            transaction.restore();
            refuseShot(enemy, BattleText.KEY_ENEMY_NO_SHOT);
            return;
        }
        ItemStack weapon = loadout.stack(enemy.mob);
        ItemStack ammo = ammoFor(enemy.mob, loadout, weapon);
        BallisticShot.Plan shot = BallisticShot.plan(level, enemy.mob, enemy.cell, target,
                loadout.weapon(), piercingOf(weapon, ammo));
        if (shot == null) {
            transaction.restore();
            refuseShot(enemy, BattleText.KEY_ENEMY_NO_SHOT);
            return;
        }
        enemy.mob.setYRot(shot.yaw()); enemy.mob.setYHeadRot(shot.yaw()); enemy.mob.setYBodyRot(shot.yaw()); enemy.mob.setXRot(shot.pitch());
        enemy.mob.setTarget(target);
        Runnable fire = loadout.weapon() == RangedWeapon.CROSSBOW
                ? () -> ((net.minecraft.world.entity.monster.CrossbowAttackMob) ranged)
                        .performCrossbowAttack(enemy.mob, loadout.weapon().speed())
                : () -> ranged.performRangedAttack(target, 1.0F);
        // Catch inside the capture scope: a later callback can fail after an earlier salvo projectile joined.
        // Capture must still finish its authoritative spawned-entity count before deciding whether to refund.
        RuntimeException[] nativeFailure = new RuntimeException[1];
        int fired = projectiles.capture(enemy.mob, shot, () -> {
            try {
                fire.run();
            } catch (RuntimeException failure) {
                nativeFailure[0] = failure;
            }
        });
        if (nativeFailure[0] != null) {
            Tactical.LOGGER.error("[Tactical] native ranged fire failed for {} after {} projectile(s)",
                    enemy.mob.getUUID(), fired, nativeFailure[0]);
        }
        if (fired <= 0) {
            transaction.restore();
            refuseShot(enemy, BattleText.KEY_ENEMY_NO_SHOT);
            return;
        }
        enemy.ap -= cost;
        enemy.paidActions++;
        pendingEnemyShot = enemy.mob.getUUID();
        awaitingShotResolution = true;
        shotRecoveryTicks = -1;
        journal.record("attack", BattleText.translatable(BattleText.KEY_ATTACK_ENEMY_RANGED,
                BattleText.name(enemy.mob), BattleText.name(target)));
        sendState();
    }

    /** The water-and-land edges of one drowned: the same list its own steps are revalidated against. */
    private List<GridPos> amphibiousNeighbours(EnemyState state, GridPos cell) {
        if (state == null || cell == null) return List.of();
        return AmphibiousMovement.neighbors(level, state.mob, cell, state.airOffset,
                this::occupiedByOtherOnly, zone::contains);
    }

    /** Occupancy as the AI sees it: every other participant, never this exact unit itself. */
    private boolean occupiedByOtherOnly(GridPos cell) {
        for (PlayerMember member : members.values()) if (member.state.cell().equals(cell)) return true;
        for (EnemyState other : enemies.values()) {
            if (other.mob.isAlive() && !other.mob.isRemoved() && other.cell.equals(cell)) return true;
        }
        return false;
    }

    /** Record one ranged refusal as structure; the refusal itself changed nothing and costs nothing. */
    private void refuseShot(EnemyState enemy, String key) {
        journal.record("enemy", BattleText.translatable(key, BattleText.name(enemy.mob)));
        sendState();
    }

    // ------------------------------------------------------------------
    // drowned: one native trident throw per own turn, real water included
    // ------------------------------------------------------------------

    /**
     * A drowned really holds a trident in its main hand.
     *
     * <p>Exact entity type and exact main-hand item, which is the same pair of checks vanilla applies before
     * its own throw goal runs: a trident in the off hand, a fishing rod or an empty hand never gains a ranged
     * action, and no other zombie-like type inherits this one.</p>
     */
    private static boolean isDrownedTridentActor(Mob mob) {
        return mob != null && mob.getType() == EntityType.DROWNED && mob.getMainHandItem().is(Items.TRIDENT);
    }

    /**
     * Quoted price of one trident throw, or 0 when this actor cannot throw at all.
     *
     * <p>20 AP is the ruleset's own value for one throw and is configurable; the +25% per prior paid action of
     * this own turn comes from the same quote every other main action uses.</p>
     */
    private int mobTridentCost(EnemyState enemy) {
        if (enemy == null || !isDrownedTridentActor(enemy.mob)) return 0;
        return quote(intConfig(TacticalConfig.INSTANCE.drownedTridentApCost,
                com.tactical.core.combat.BattleRules.DROWNED_TRIDENT_COST), enemy.paidActions);
    }

    /** The feet position this actor would really stand at, for one hypothetical grid cell. */
    private Vec3 feetAtCell(EnemyState state, GridPos cell) {
        Vec3 real = state.mob.position();
        if (cell == null || cell.equals(state.cell)) return real;
        // A drowned's feet depend on the medium of the cell it would stand in, so a hypothetical cell is
        // resolved the same way its real position is - not by shifting a fractional water altitude onto land.
        if (state.amphibious) return AmphibiousMovement.holdFeet(level, cell, state.airOffset);
        return real.add(centerOf(cell).subtract(centerOf(state.cell)));
    }

    /**
     * Authoritative legality of one trident throw from a hypothetical feet cell.
     *
     * <p>Two independent gates, both read from the entity's real numbers: the vanilla 10 block radius against
     * the target's own position, and the native nominal arc - vanilla's aim with the {@code horizontal * 0.2}
     * lift, launched at 1.6 with the air and water inertia of a thrown trident - actually reaching the target
     * without cover or another body in the way. Dispersion is vanilla's and only widens the arc, so a blocked
     * arc is a real refusal rather than a shot that would fly through a wall.</p>
     */
    private boolean canThrowTridentFrom(EnemyState state, LivingEntity opponent, GridPos from) {
        if (opponent == null || from == null || !isDrownedTridentActor(state.mob)) return false;
        if (opponent.level() != level || !opponent.isAlive() || opponent.isRemoved()) return false;
        Vec3 feet = feetAtCell(state, from);
        double dx = feet.x - opponent.getX();
        double dy = feet.y - opponent.getY();
        double dz = feet.z - opponent.getZ();
        if (Math.sqrt(dx * dx + dy * dy + dz * dz) > com.tactical.core.combat.TridentThrow.MAX_RANGE + 0.001D) {
            return false;
        }
        Vec3 origin = DrownedTridents.spawnPoint(state.mob, feet);
        return DrownedTridents.nominalReaches(level, state.mob, origin, opponent);
    }

    /**
     * One real vanilla trident throw at the opponent this own turn locked.
     *
     * <p>The entity's own {@code performRangedAttack} creates the trident, so the spawn point, the aim with its
     * 0.2 lift, the 1.6 launch speed, the difficulty inaccuracy, the water inertia, the 8.0 base damage and the
     * native sound are all vanilla's. This method adds only the encounter's boundary: the real trident must
     * exist before anything is paid, the throw never consumes or copies the held trident, and the projectile is
     * marked from creation until it really leaves the level.</p>
     *
     * <p>The price is frozen before the native call. A cancelled join, an exception or a refused/non-native
     * projectile charges nothing and leaves nothing behind; a trident that really joined is final even if it
     * misses.</p>
     */
    private boolean throwTrident(EnemyState state) {
        if (state == null || !(state.mob instanceof net.minecraft.world.entity.monster.Drowned drowned)) return false;
        if (!isActorTurn(drowned) || isBusy()) return false;
        LivingEntity target = actionOpponent(state);
        if (target == null || !opposed(drowned, target) || target.level() != level) return false;
        // Re-read the hand now: an action never pays for a throw the entity could not really perform.
        if (!isDrownedTridentActor(drowned)) {
            refuseShot(state, BattleText.KEY_ENEMY_NO_SHOT);
            return false;
        }
        int cost = mobTridentCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        if (!canThrowTridentFrom(state, target, state.cell)) {
            refuseShot(state, BattleText.KEY_ENEMY_NO_SHOT);
            return false;
        }
        GridPos targetCell = participantCell(target);
        if (targetCell != null) faceDirection(drowned, targetCell);
        drowned.setTarget(target);
        // Vanilla's own throw pose while this action runs. The renderer picks THROW_SPEAR from
        // "main hand holds a trident && isAggressive", and the entity's own ranged goal sets both, so both are set
        // here and both are cleared when the projectile settles.
        drowned.setAggressive(true);
        drowned.startUsingItem(InteractionHand.MAIN_HAND);
        RuntimeException[] nativeFailure = new RuntimeException[1];
        int marked;
        try {
            marked = DrownedTridents.throwNative(this, projectiles, drowned, target, () -> {
                try {
                    DrownedTridents.performNative(drowned, target);
                } catch (RuntimeException failure) {
                    nativeFailure[0] = failure;
                }
            });
        } catch (RuntimeException failure) {
            nativeFailure[0] = failure;
            marked = 0;
        }
        if (nativeFailure[0] != null) {
            Tactical.LOGGER.error("[Tactical] native trident throw failed for {} after {} trident(s)",
                    drowned.getUUID(), Math.max(0, marked), nativeFailure[0]);
        }
        if (marked <= 0) {
            releaseTridentPose(state.mob.getUUID());
            refuseShot(state, BattleText.KEY_ENEMY_NO_SHOT);
            return false;
        }
        state.ap -= cost;
        state.paidActions++;
        pendingEnemyShot = drowned.getUUID();
        awaitingShotResolution = true;
        shotRecoveryTicks = -1;
        journal.record("attack", BattleText.translatable(BattleText.KEY_ATTACK_ENEMY_TRIDENT,
                BattleText.name(drowned), BattleText.name(target)));
        sendState();
        return true;
    }

    /**
     * The encounter's rule for a marked trident, mirroring the marked fireball's.
     *
     * <p>Only this encounter's living, opposed participants count: the thrower, a same-side unit, a bystander,
     * an uninvited pet and another encounter's unit are refused at the collision entry, and a non-living body
     * is refused because it is not a participant at all.</p>
     */
    public boolean acceptsTrident(UUID actorId, Entity candidate) {
        return acceptsMarkedProjectile(actorId, candidate, null);
    }

    /** The same answer for one exact thrown trident, so a breeze-reversed throw keeps its own relation rule. */
    public boolean acceptsTrident(UUID actorId, Entity candidate, Entity projectile) {
        return acceptsMarkedProjectile(actorId, candidate, projectile);
    }

    /**
     * Fixture-only: fire this actor's own native trident throw at one body and answer whether it really joined.
     *
     * <p>It exists because the encounter's collision rule can only be exercised by a real projectile reaching a
     * body the plan would never aim at: the AI refuses such a shot on purpose, so a fixture could otherwise only
     * assert the refusal, never the collision itself. This is the same kind of fixture entry as the injected
     * admission faults - it changes nothing unless a fixture calls it, and what it creates is the vanilla
     * entity through the vanilla method.</p>
     */
    public boolean fixtureNativeTrident(LivingEntity actor, LivingEntity target) {
        if (!(actor instanceof net.minecraft.world.entity.monster.Drowned drowned) || target == null) return false;
        int joined = DrownedTridents.throwNative(this, projectiles, drowned, target,
                () -> DrownedTridents.performNative(drowned, target));
        return joined > 0;
    }

    /**
     * Read-only view of the trident legality gate for one actor, from the live state.
     *
     * <p>Fixtures use it to separate "the rule refused this position" from "the AI never tried", so a silent
     * no-throw can never be mistaken for a passing scenario. It changes nothing and prices nothing.</p>
     */
    public boolean tridentThrowLegal(LivingEntity actor) {
        if (actor == null) return false;
        EnemyState state = enemies.get(actor.getUUID());
        return state != null && state.mob == actor && canThrowTridentFrom(state, actionOpponent(state), state.cell);
    }

    /** End the vanilla SPEAR pose of one thrower once its trident is settled or its turn is over. */
    private void releaseTridentPose(UUID actorId) {
        if (actorId == null) return;
        EnemyState state = enemies.get(actorId);
        if (state == null || !(state.mob instanceof net.minecraft.world.entity.monster.Drowned drowned)) return;
        if (drowned.isUsingItem()) drowned.stopUsingItem();
        // The aggressive bit is part of the pose condition, so it is cleared with the pose - never left set, which
        // would keep the native throw stance on a unit that is not throwing.
        if (drowned.isAggressive()) drowned.setAggressive(false);
    }


    // ------------------------------------------------------------------
    // blaze: one native salvo per own turn
    // ------------------------------------------------------------------

    /** A blaze is the one actor this ruleset gives a native fireball; never a superclass check. */
    private static boolean isBlazeActor(Mob mob) {
        return mob != null && mob.getType() == EntityType.BLAZE;
    }

    /**
     * Quoted price of this actor's next salvo, or 0 when it has no native fireball at all.
     *
     * <p>20 AP is the ruleset's own design value for one salvo and is configurable; the +25% per prior paid
     * action of this own turn is applied by the same quote every other main action uses.</p>
     */
    private int blazeVolleyCost(EnemyState enemy) {
        if (enemy == null || !isBlazeActor(enemy.mob)) return 0;
        return quote(intConfig(TacticalConfig.INSTANCE.blazeVolleyApCost, BlazeVolley.DEFAULT_AP_COST),
                enemy.paidActions);
    }

    /**
     * Authoritative legality of one native salvo from a hypothetical feet cell.
     *
     * <p>The ceiling is the ruleset's 16 blocks and is additionally clamped by the entity's real follow range,
     * so the mod's number never overrides what the body can actually see. A blocked line is a real refusal.</p>
     */
    private boolean canFireballFrom(EnemyState state, LivingEntity opponent, GridPos from) {
        if (state == null || opponent == null || from == null || !isBlazeActor(state.mob)) return false;
        if (opponent.level() != level || !opponent.isAlive() || opponent.isRemoved()) return false;
        if (!opposed(state.mob, opponent)) return false;
        if (participantCell(opponent) == null) return false;
        // The real geometry, not the grid centre: an airborne blaze keeps a fractional offset from its cell and
        // the native fireball leaves from half its body height plus half a block, aimed at the target's own mid
        // point. The distance ceiling is the same decision on the same two points.
        Vec3 origin = fireballOrigin(state, from);
        Vec3 aim = new Vec3(opponent.getX(), opponent.getY(0.5D), opponent.getZ());
        if (origin == null || aim.distanceTo(origin) > fireballRangeLimit(state)) return false;
        return fireballLineClear(state, origin, aim);
    }

    /** Where this actor's native fireball would really leave from, for the cell it would stand at. */
    private Vec3 fireballOrigin(EnemyState state, GridPos from) {
        if (state == null || from == null || state.mob == null) return null;
        Vec3 feet = AerialMovement.feet(from, state.airOffset);
        return new Vec3(feet.x, feet.y + state.mob.getBbHeight() * 0.5D + 0.5D, feet.z);
    }

    private double fireballRangeLimit(EnemyState state) {
        return Math.min(BlazeTacticalAi.MAXIMUM_RANGE, state.mob.getAttributeValue(Attributes.FOLLOW_RANGE));
    }

    /** The native straight line to the target mid point; a blocked line is a real refusal, not a lob. */
    private boolean fireballLineClear(EnemyState state, Vec3 origin, Vec3 aim) {
        if (origin == null || aim == null) return false;
        net.minecraft.world.phys.BlockHitResult hit = level.clip(new net.minecraft.world.level.ClipContext(
                origin, aim, net.minecraft.world.level.ClipContext.Block.COLLIDER,
                net.minecraft.world.level.ClipContext.Fluid.NONE, state.mob));
        return hit.getType() == net.minecraft.world.phys.HitResult.Type.MISS
                || hit.getLocation().distanceToSqr(origin) >= aim.distanceToSqr(origin) - 0.05D;
    }

    /**
     * Whether the body itself could melee from that cell.
     *
     * <p>Vanilla's blaze picks melee at {@code distanceToSqr < 4.0} and needs a line of sight; an aerial actor is
     * cube-adjacent to cells two blocks away, so grid adjacency must not be read as reach here.</p>
     */
    private boolean inNativeMeleeReach(EnemyState state, LivingEntity opponent, GridPos from) {
        if (state == null || opponent == null || from == null) return false;
        if (opponent.level() != level || !opponent.isAlive() || opponent.isRemoved()) return false;
        GridPos target = participantCell(opponent);
        if (target == null) return false;
        // Real position, including the airborne offset the encounter preserved: a blaze nine tenths of a block
        // away from its cell centre is not at the cell centre for vanilla's own d0 < 4.0 gate.
        Vec3 feet = AerialMovement.feet(from, state.airOffset);
        double dx = feet.x - opponent.getX();
        double dy = feet.y - opponent.getY();
        double dz = feet.z - opponent.getZ();
        return dx * dx + dy * dy + dz * dz < 4.0D && hasLineOfSight(from, target, state.mob);
    }

    /**
     * Start one salvo: pre-check everything, freeze the price, own the charge - charge nothing yet.
     *
     * <p>Nothing about the entity is borrowed or mutated except vanilla's own charge bit, which is cleared on
     * every exit path. The paid commit happens in {@link #fireBlazeShot} and only once a fireball really joined
     * the world, so a refused or cancelled salvo leaves AP, the paid-action count and the bar untouched.</p>
     *
     * @return true when this own turn now owns a running salvo
     */
    private boolean startBlazeVolley(EnemyState state) {
        if (state == null || !isBlazeActor(state.mob) || blazeVolley != null) return false;
        LivingEntity target = actionOpponent(state);
        if (target == null || !isActorTurn(state.mob) || isBusy()) return false;
        int cost = blazeVolleyCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        if (!canFireballFrom(state, target, state.cell)) {
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_NO_FIREBALL,
                    BattleText.name(state.mob)));
            sendState();
            return false;
        }
        blazeVolley = new BlazeVolley(state.mob.getUUID(), target.getUUID(), turnEpoch(), cost, ticks);
        setBlazeCharged(state, true);
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_FIREBALL_CHARGE,
                BattleText.name(state.mob), BlazeVolley.CHARGE_TICKS));
        sendState();
        return true;
    }

    /**
     * Advance the running salvo by one server tick.
     *
     * <p>The salvo holds the turn: {@link #rangedBusy()} reports it, so nothing else acts, no other unit is
     * planned and the queue cannot advance. Every path ends here with a bounded hand-back.</p>
     */
    private void tickBlazeVolley() {
        BlazeVolley volley = blazeVolley;
        if (volley == null) return;
        EnemyState state = enemies.get(volley.actorId());
        boolean sameTurn = !ending && state != null && state.mob.isAlive() && !state.mob.isRemoved()
                && state.mob.level() == level && volley.actorId().toString().equals(queue.current())
                && volley.epoch() == turnEpoch();
        if (!sameTurn) {
            stopBlazeVolley();
            return;
        }
        if (volley.expired(ticks)) {
            // The hard ceiling reclaims whatever is still flying for this actor, so the deadline cannot leave a
            // marked projectile behind the turned page.
            BlazeFireballs.clearOwner(this, volley.actorId());
            stopBlazeVolley();
            if (!finished && !ending) advanceTurn();
            return;
        }
        if (volley.charging() && volley.chargeDue(ticks)) {
            volley.settleCharge();
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_FIREBALL_READY,
                    BattleText.name(state.mob)));
            sendState();
        }
        if (volley.shotDue(ticks) && !fireBlazeShot(state, volley)) {
            // A shot that could not be fired ends the volley: no retry, no re-aim, no refund.
            volley.stopRemaining();
        }
        if (volley.complete(ticks, projectiles.pending())) {
            stopBlazeVolley();
            if (!finished && !ending) advanceTurn();
        }
    }

    /**
     * Fire exactly one real fireball, and commit the frozen price only when the world really took it.
     *
     * <p>The capture scope is what makes the outcome authoritative: a join that an event cancelled produces no
     * tracked projectile, so nothing is charged and no mark is left behind. A failure thrown after an earlier
     * shot already joined leaves that shot in the world and does not refund it.</p>
     */
    private boolean fireBlazeShot(EnemyState state, BlazeVolley volley) {
        LivingEntity target = actionOpponent(state);
        if (target == null || !target.getUUID().equals(volley.targetId())) return false;
        if (target.level() != level || !target.isAlive() || target.isRemoved() || !opposed(state.mob, target)) {
            return false;
        }
        if (!canFireballFrom(state, target, state.cell)) return false;
        GridPos targetCell = participantCell(target);
        if (targetCell != null) faceDirection(state.mob, targetCell);
        boolean first = volley.shotsFired() == 0;
        if (first && state.ap < volley.price()) {
            // The charge ran for 60 ticks; a legal state change in between must not buy a free fireball or push
            // the balance negative. The quote itself is never re-read and nothing already fired is taken back.
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_NO_FIREBALL,
                    BattleText.name(state.mob)));
            sendState();
            return false;
        }
        RuntimeException[] nativeFailure = new RuntimeException[1];
        int fired = projectiles.capture(state.mob, null, () -> {
            try {
                BlazeFireballs.launch(level, (Blaze) state.mob, target, this, volley.targetId());
            } catch (RuntimeException failure) {
                nativeFailure[0] = failure;
            }
        });
        if (nativeFailure[0] != null) {
            Tactical.LOGGER.error("[Tactical] native blaze fireball failed for {} after {} projectile(s)",
                    state.mob.getUUID(), Math.max(0, fired), nativeFailure[0]);
        }
        if (fired <= 0) {
            if (first) {
                // A salvo that never produced a fireball is a refusal, not a paid miss: say so and charge nothing.
                journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_NO_FIREBALL,
                        BattleText.name(state.mob)));
                sendState();
            }
            return false;
        }
        volley.onShotFired(ticks);
        if (first) {
            // One paid main action for the whole salvo, committed at the first projectile that really exists.
            state.ap -= volley.price();
            state.paidActions++;
            journal.record("attack", BattleText.translatable(BattleText.KEY_ATTACK_ENEMY_FIREBALL,
                    BattleText.name(state.mob), BattleText.name(target)));
        }
        sendState();
        return true;
    }

    /** Clear the running salvo and its charge presentation; never touches a projectile already in flight. */
    private void stopBlazeVolley() {
        BlazeVolley volley = blazeVolley;
        blazeVolley = null;
        if (volley == null) return;
        setBlazeCharged(enemies.get(volley.actorId()), false);
    }

    private static boolean blazeCharged(Mob mob) {
        return mob instanceof com.tactical.neoforge.battle.ai.TacticalBlazeAccess access && access.tactical$isCharged();
    }

    private static void setBlazeCharged(Mob mob, boolean charged) {
        if (mob instanceof com.tactical.neoforge.battle.ai.TacticalBlazeAccess access) {
            access.tactical$setCharged(charged);
        }
    }

    private static void setBlazeCharged(EnemyState state, boolean charged) {
        if (state != null && state.mob instanceof com.tactical.neoforge.battle.ai.TacticalBlazeAccess access) {
            access.tactical$setCharged(charged);
        }
    }

    /**
     * End this encounter's salvo for that exact actor and give its charge presentation back.
     *
     * <p>Used by every exit: death, removal, unload, an abandoned fall and a normal release. The {@code fallback}
     * state is the one the caller still holds when the roster entry is already gone, so the charge bit is cleared
     * even then and a released blaze never keeps a burning pose it did not earn.</p>
     */
    private void dropBlazeVolleyFor(UUID actorId, EnemyState fallback) {
        if (actorId == null) return;
        // Order matters: the actor's real fireballs are discarded while the encounter still owns them, so no
        // projectile is left in the sky after the unit stops being controlled.
        BlazeFireballs.clearOwner(this, actorId);
        BlazeVolley volley = blazeVolley;
        if (volley != null && actorId.equals(volley.actorId())) blazeVolley = null;
        EnemyState state = enemies.get(actorId);
        setBlazeCharged(state != null ? state : fallback, false);
    }

    /**
     * Whether one of this encounter's marked fireballs may affect a candidate where it really landed.
     *
     * <p>Only this encounter's living, opposed participants count: the shooter itself, a same-side unit, a
     * bystander, an uninvited pet and another encounter's unit are all refused, and a non-living body is refused
     * by the caller before this is ever asked. Because the refusal happens at the collision entry, the target is
     * never ignited, hurt or given post-attack enchantment effects in the first place.</p>
     */
    public boolean acceptsFireball(UUID actorId, Entity candidate) {
        return acceptsMarkedProjectile(actorId, candidate, null);
    }

    /** The same answer for one exact fireball, so a breeze-reversed shot keeps its own relation rule. */
    public boolean acceptsFireball(UUID actorId, Entity candidate, Entity projectile) {
        return acceptsMarkedProjectile(actorId, candidate, projectile);
    }

    /**
     * The one predicate both marked-projectile rules share: a real participant of this encounter that is
     * opposed to the shooter, and nothing else. Extracted rather than copied, so a fireball and a trident can
     * never disagree about what "legal target" means.
     *
     * <p>A projectile a controlled breeze really reversed answers the deflector's own relations <em>instead of</em>
     * the shooter's: the reversal exists to send the shot back at the side that fired it, and requiring both sides'
     * opposition at once would be an empty set in a two-side battle. That branch is asked with the exact
     * projectile, so an unreflected shot keeps this predicate's original answer bit for bit.</p>
     */
    private boolean acceptsMarkedProjectile(UUID actorId, Entity candidate, @javax.annotation.Nullable Entity projectile) {
        if (finished || ending || actorId == null || candidate == null) return false;
        if (!(candidate instanceof LivingEntity victim)) return false;
        if (victim.level() != level || !victim.isAlive() || victim.isRemoved()) return false;
        if (!holdsParticipant(victim)) return false;
        if (projectile instanceof net.minecraft.world.entity.projectile.Projectile shot) {
            BreezeDeflections.Reflection reflection = reflectedAuthority(shot);
            if (reflection != null) return deflectorAllows(reflection, victim);
        }
        EnemyState shooter = enemies.get(actorId);
        if (shooter == null || shooter.mob == null || shooter.mob.isRemoved() || !shooter.mob.isAlive()) return false;
        if (candidate == shooter.mob) return false;
        return opposed(shooter.mob, victim);
    }

    // ------------------------------------------------------------------
    // witch: one self-drink, one thrown bottle
    // ------------------------------------------------------------------

    /** Plan §2.3 defaults; the config exposes all four so a pack can retune without touching the rules. */
    static final int WITCH_DRINK_COST = 25;
    static final int WITCH_THROW_COST = 15;
    /** Vanilla instant health at amplifier 0 restores exactly this much; a smaller gap would waste a dose. */
    static final float HEAL_DOSE = 4.0F;

    /**
     * Everything the potion tactics need, read once from the state the action is really charged from.
     *
     * <p>The cooldown is the witch's own own-turn counter, never wall-clock time: only her own turn start
     * advances it, so other units acting, a paused turn or a reopened menu can neither reduce nor re-arm it.
     * "Fully effective" means at least one whole own-turn cycle of the effect is left, which is the same 200
     * ticks {@link BattleEffects} settles per cycle; anything shorter is treated as worth replacing.</p>
     */
    private WitchState witchState(EnemyState state) {
        if (!(state.mob instanceof Witch witch)) return WitchState.NONE;
        LivingEntity opponent = actionOpponent(state);
        EnumSet<WitchBrew> activeSelf = EnumSet.noneOf(WitchBrew.class);
        for (WitchBrew brew : WitchBrew.values()) {
            if (!brew.selfDrink()) continue;
            net.minecraft.core.Holder<MobEffect> effect = WitchBrews.periodicEffect(brew);
            if (effect != null && witch.hasEffect(effect)) activeSelf.add(brew);
        }
        EnumSet<WitchBrew> activeTarget = EnumSet.noneOf(WitchBrew.class);
        EnumSet<WitchBrew> receptive = EnumSet.noneOf(WitchBrew.class);
        if (opponent != null) {
            for (WitchBrew brew : WitchBrew.values()) {
                if (!brew.thrown()) continue;
                net.minecraft.core.Holder<MobEffect> effect = WitchBrews.periodicEffect(brew);
                if (effect == null) {
                    // Instant harming would heal an inverted target instead of hurting it, so it is not
                    // receptive there. Nothing else can make an instant brew fail.
                    if (!opponent.isInvertedHealAndHarm()) receptive.add(brew);
                    continue;
                }
                MobEffectInstance current = opponent.getEffect(effect);
                if (current != null && current.getDuration() >= BattleEffects.TICKS_PER_OWN_CYCLE) {
                    activeTarget.add(brew);
                }
                if (opponent.canBeAffected(new MobEffectInstance(effect))) receptive.add(brew);
            }
        }
        float maxHealth = witch.getMaxHealth();
        boolean burning = witch.isOnFire() || witch.getLastDamageSource() != null
                && witch.getLastDamageSource().is(net.minecraft.tags.DamageTypeTags.IS_FIRE);
        boolean ready = isActorTurn(witch) && !isBusy() && state.drink.ready(state.ownTurns);
        return new WitchState(ready, opponent != null, mobDrinkCost(state), mobThrowCost(state),
                maxHealth <= 0.0F ? 1.0F : witch.getHealth() / maxHealth,
                Math.max(0.0F, maxHealth - witch.getHealth()), HEAL_DOSE, (float) witchHealThreshold(),
                witch.isEyeInFluid(net.minecraft.tags.FluidTags.WATER), burning,
                opponent == null ? 0.0F : opponent.getHealth(),
                activeSelf, activeTarget, receptive, state.pendingDrink);
    }

    private int mobDrinkCost(EnemyState enemy) {
        return quote(intConfig(TacticalConfig.INSTANCE.witchDrinkApCost, WITCH_DRINK_COST), enemy.paidActions);
    }

    private int mobThrowCost(EnemyState enemy) {
        return quote(intConfig(TacticalConfig.INSTANCE.witchThrowApCost, WITCH_THROW_COST), enemy.paidActions);
    }

    private int witchDrinkCooldownTurns() {
        return Math.max(1, intConfig(TacticalConfig.INSTANCE.witchDrinkCooldownTurns, 3));
    }

    private double witchHealThreshold() {
        try {
            return TacticalConfig.INSTANCE.witchHealThreshold.get();
        } catch (RuntimeException unreadable) {
            Tactical.LOGGER.warn("[Tactical] witch heal threshold unreadable; using the ruled default", unreadable);
            return WitchTacticalAi.DEFAULT_HEAL_THRESHOLD;
        }
    }

    /** Authoritative legality of one thrown bottle from a hypothetical feet cell. */
    private boolean canThrowFrom(EnemyState state, LivingEntity opponent, GridPos from) {
        if (opponent == null || from == null || !(state.mob instanceof Witch)) return false;
        GridPos target = participantCell(opponent);
        if (target == null) return false;
        if (Math.hypot(from.x() - target.x(), from.z() - target.z()) > WitchTacticalAi.MAX_THROW_DISTANCE + 0.001D) {
            return false;
        }
        // A potion is not an arrow: it is planned with its own speed, gravity and water drag, and it does not
        // pierce. A blocked arc is a real refusal, not a shot that flies through cover.
        return BallisticShot.plan(level, state.mob, from, opponent, ThrowProfile.SPLASH_POTION, 0) != null;
    }

    /**
     * Start this own turn's self-drink as a bounded, vanilla-styled presentation.
     *
     * <p>The bottle really goes into her hand, vanilla's own drinking flag and countdown are set and her own
     * drink sound plays, for as many ticks as the potion's own use duration. While that runs the turn stays
     * busy and nobody else acts. The dose itself is settled exactly once, in {@link #settleWitchDrink()}, from
     * vanilla's own outlets: an instant brew through {@code applyInstantenousEffect}, a periodic one through
     * {@code addEffect}. AP, the paid-action count and the shared cooldown move only if that settlement really
     * changed something.</p>
     *
     * @return true when the action was accepted and the presentation started
     */
    private boolean drinkPotion(EnemyState state, WitchBrew brew) {
        if (!(state.mob instanceof Witch witch) || brew == null || !brew.selfDrink()) return false;
        if (!isActorTurn(witch) || isBusy() || !state.drink.ready(state.ownTurns)) return false;
        if (mobDrinkCost(state) <= 0 || state.ap < mobDrinkCost(state)) return false;
        if (!witchState(state).beneficial(brew)) {
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_DRINK_REFUSED,
                    BattleText.name(witch)));
            sendState();
            return false;
        }
        ItemStack bottle = WitchBrews.drink(brew);
        if (bottle.get(DataComponents.POTION_CONTENTS) == null) return false;
        // Borrow the hand for the presentation. What was there is kept and given back when the pose ends, so
        // an unrelated item is never destroyed by a drink.
        pendingWitchBorrowed = witch.getMainHandItem().copy();
        pendingWitchBottle = bottle.copy();
        witch.setItemSlot(EquipmentSlot.MAINHAND, bottle);
        witch.setUsingItem(true);
        witchAccess(witch).tactical$restoreDrink(new TacticalWitchAccess.WitchDrink(bottle,
                Math.max(1, bottle.getUseDuration(witch)), true, true));
        if (!witch.isSilent()) {
            level.playSound(null, witch.getX(), witch.getY(), witch.getZ(), net.minecraft.sounds.SoundEvents.WITCH_DRINK,
                    witch.getSoundSource(), 1.0F, 0.8F + level.random.nextFloat() * 0.4F);
        }
        pendingWitchDrink = witch.getUUID();
        pendingWitchBrew = brew;
        pendingWitchDrinkTicks = Math.max(1, bottle.getUseDuration(witch));
        sendState();
        return true;
    }

    /** True while this encounter is presenting a witch's drink: the turn belongs to that pose, not to anyone else. */
    private boolean witchDrinking() { return pendingWitchDrink != null; }

    /**
     * Advance the presented drink by one tick and settle it once at the end of its window.
     *
     * <p>Called from the encounter tick before turn flow. It never settles twice: the pose is cleared before the
     * outlets run, so a callback that re-enters cannot find a half-open drink.</p>
     */
    private void tickWitchDrink() {
        if (pendingWitchDrink == null) return;
        if (--pendingWitchDrinkTicks > 0) return;
        settleWitchDrink();
    }

    /** The single settlement point of one self-drink: dose, price, cooldown and cleanup, in that order. */
    private void settleWitchDrink() {
        EnemyState state = enemies.get(pendingWitchDrink);
        WitchBrew brew = pendingWitchBrew;
        ItemStack borrowed = pendingWitchBorrowed;
        ItemStack owned = pendingWitchBottle;
        Mob actor = state == null ? null : state.mob;
        pendingWitchDrink = null;
        pendingWitchBrew = null;
        pendingWitchBorrowed = ItemStack.EMPTY;
        pendingWitchBottle = ItemStack.EMPTY;
        pendingWitchDrinkTicks = 0;
        if (!(actor instanceof Witch witch) || brew == null) {
            if (actor != null) sendState();
            return;
        }
        // End the presentation first and give the borrowed hand back: the dose below must not look like a drink
        // still in progress, and an unrelated item must never be left out of her hand by the pose.
        witchAccess(witch).tactical$clearDrink();
        giveBackBorrowedHand(witch, borrowed, owned, actor.isAlive() && !actor.isRemoved());
        boolean took = applyDrink(witch, brew);
        if (!took) {
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_DRINK_REFUSED,
                    BattleText.name(witch)));
        } else {
            int cost = mobDrinkCost(state);
            state.ap = Math.max(0, state.ap - cost);
            state.paidActions++;
            state.drink.settle(state.ownTurns);
            // The drink carried over from admission is now paid for: it can never come back as a second dose.
            if (state.pendingDrink != null) {
                if (state.pendingDrink == brew) state.witchDrinkResolved = true;
                state.pendingDrink = null;
            }
            journal.record("attack", BattleText.translatable(BattleText.KEY_ATTACK_ENEMY_DRINK,
                    BattleText.name(witch), brewName(brew)));
        }
        sendState();
        if (finished) return;
        if (actor.getUUID().toString().equals(queue.current())) advanceTurn();
    }

    /**
     * Apply one brew through vanilla's own outlets and report whether it really did something.
     *
     * <p>This is the distinction {@code PotionItem#finishUsingItem} makes: an instant effect goes through
     * {@code applyInstantenousEffect} and is only paid for when real health actually moved, a periodic one
     * through {@code addEffect} and only when the entity really carries it afterwards. A cancelled heal, a
     * refused effect or a brew with nothing left to give therefore settles as no drink at all.</p>
     */
    private boolean applyDrink(Witch witch, WitchBrew brew) {
        ItemStack bottle = WitchBrews.drink(brew);
        PotionContents contents = bottle.get(DataComponents.POTION_CONTENTS);
        if (contents == null) return false;
        float before = witch.getHealth();
        boolean[] periodic = new boolean[1];
        contents.forEachEffect(instance -> {
            if (instance.getEffect().value().isInstantenous()) {
                instance.getEffect().value().applyInstantenousEffect(null, null, witch,
                        instance.getAmplifier(), 1.0);
            } else {
                periodic[0] |= witch.addEffect(instance);
            }
        });
        boolean healed = witch.getHealth() > before + 0.01F;
        witch.gameEvent(net.minecraft.world.level.gameevent.GameEvent.DRINK);
        if (brew == WitchBrew.HEALING) return healed;
        net.minecraft.core.Holder<MobEffect> effect = WitchBrews.periodicEffect(brew);
        return periodic[0] && effect != null && witch.hasEffect(effect);
    }

    /**
     * One real vanilla splash potion, thrown at the opponent this own turn locked.
     *
     * <p>The bottle is a genuine {@link ThrownPotion} carrying the same registry potion vanilla would have
     * used, marked as this encounter's bottle so its splash can be filtered, and given the planned flight of a
     * potion rather than an arrow's. Creating it is the paid event: a bottle that never joins the world costs
     * nothing and leaves no rule behind, while a bottle that exists is final even if it misses.</p>
     */
    private boolean throwPotion(EnemyState state, WitchBrew brew) {
        if (!(state.mob instanceof Witch witch) || brew == null || !brew.thrown()) return false;
        if (!isActorTurn(witch) || isBusy()) return false;
        LivingEntity target = actionOpponent(state);
        if (target == null || !opposed(witch, target) || target.level() != level) return false;
        int cost = mobThrowCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        if (!canThrowFrom(state, target, state.cell)) {
            refuseShot(state, BattleText.KEY_ENEMY_NO_THROW);
            return false;
        }
        BallisticShot.Plan shot = BallisticShot.plan(level, witch, state.cell, target,
                ThrowProfile.SPLASH_POTION, 0);
        if (shot == null) {
            refuseShot(state, BattleText.KEY_ENEMY_NO_THROW);
            return false;
        }
        GridPos targetCell = participantCell(target);
        if (targetCell != null) faceDirection(witch, targetCell);
        witch.setYRot(shot.yaw());
        witch.setYHeadRot(shot.yaw());
        witch.setYBodyRot(shot.yaw());
        witch.setXRot(shot.pitch());
        ThrownPotion bottle = new ThrownPotion(level, witch);
        bottle.setItem(WitchBrews.splash(brew));
        BattlePotionSplash.mark(bottle, this, witch);
        // Catch inside the capture scope, exactly as the ranged path does: a throwing join callback must not
        // escape, and capture still has to finish its authoritative spawned-entity count before any refund.
        RuntimeException[] nativeFailure = new RuntimeException[1];
        int fired = projectiles.capture(witch, shot, () -> {
            try {
                level.addFreshEntity(bottle);
            } catch (RuntimeException failure) {
                nativeFailure[0] = failure;
            }
        });
        if (nativeFailure[0] != null) {
            Tactical.LOGGER.error("[Tactical] native potion throw failed for {} after {} bottle(s)",
                    witch.getUUID(), Math.max(0, fired), nativeFailure[0]);
        }
        if (fired <= 0) {
            BattlePotionSplash.forget(bottle);
            refuseShot(state, BattleText.KEY_ENEMY_NO_THROW);
            return false;
        }
        if (!witch.isSilent()) {
            level.playSound(null, witch.getX(), witch.getY(), witch.getZ(), net.minecraft.sounds.SoundEvents.WITCH_THROW,
                    witch.getSoundSource(), 1.0F, 0.8F + level.random.nextFloat() * 0.4F);
        }
        state.ap -= cost;
        state.paidActions++;
        pendingEnemyShot = witch.getUUID();
        awaitingShotResolution = true;
        shotRecoveryTicks = -1;
        journal.record("attack", BattleText.translatable(BattleText.KEY_ATTACK_ENEMY_THROW,
                BattleText.name(witch), BattleText.name(target), brewName(brew)));
        sendState();
        return true;
    }

    /** One brew name as structure, so every client reads it in its own language. */
    private static Component brewName(WitchBrew brew) {
        return BattleText.translatable(BattleText.BREW_PREFIX + brew.name().toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * Whether one of this encounter's own hostile bottles may affect a candidate at the moment it lands.
     *
     * <p>Only this encounter's living, opposed participants count: the throwing witch herself, a same-side
     * raider, a bystander, an uninvited pet and another encounter's unit are all refused. That single rule
     * covers instant damage and every periodic effect, so poison and slowness cannot leak where damage cannot.
     * </p>
     */
    public boolean acceptsSplash(LivingEntity thrower, LivingEntity candidate) {
        return acceptsSplash(thrower, candidate, null);
    }

    /**
     * The same answer for one exact bottle, so a breeze-reversed throw keeps its own relation rule.
     *
     * <p>A bottle that really was reversed answers the deflecting body's relations instead of the thrower's, on the
     * same reasoning as every other marked kind: the reversal replaced the side the throw was made for. An
     * unreflected bottle keeps the original answer exactly.</p>
     */
    public boolean acceptsSplash(LivingEntity thrower, LivingEntity candidate,
                                 @javax.annotation.Nullable Entity projectile) {
        if (finished || thrower == null || candidate == null || candidate == thrower) return false;
        if (candidate.level() != level || !candidate.isAlive() || candidate.isRemoved()) return false;
        if (!holdsParticipant(candidate)) return false;
        if (projectile instanceof net.minecraft.world.entity.projectile.Projectile shot) {
            BreezeDeflections.Reflection reflection = reflectedAuthority(shot);
            if (reflection != null) return deflectorAllows(reflection, candidate);
        }
        return opposed(thrower, candidate);
    }

    private static TacticalWitchAccess witchAccess(Mob mob) {
        if (mob instanceof TacticalWitchAccess access) return access;
        throw new IllegalStateException("Witch tactical mixin missing: register tactical.witch.mixins.json");
    }

    /**
     * Give back a witch's unfinished vanilla drink; a drink this encounter already paid for is never restored.
     *
     * <p>Also ends any presentation this encounter still owes her: an unfinished pose is never left holding a
     * borrowed bottle, and it never settles a dose on the way out.</p>
     */
    private void releaseWitchState(EnemyState state) {
        if (state == null) return;
        abortWitchDrink(state.mob.getUUID());
        if (state.witchDrink != null && !state.witchDrinkResolved
                && state.mob instanceof Witch witch && witch.isAlive() && !witch.isRemoved()) {
            witchAccess(witch).tactical$restoreDrink(state.witchDrink);
        }
        state.witchDrink = null;
        state.pendingDrink = null;
    }

    /**
     * End a presented drink without settling it and give the borrowed stack back.
     *
     * <p>Death, departure, a refused encounter end and a finished battle all land here, so a pose can never
     * outlive its owner and an unrelated hand item is never lost to it.</p>
     */
    private void abortWitchDrink(UUID actorId) {
        if (pendingWitchDrink == null || (actorId != null && !pendingWitchDrink.equals(actorId))) return;
        EnemyState state = enemies.get(pendingWitchDrink);
        ItemStack borrowed = pendingWitchBorrowed;
        ItemStack owned = pendingWitchBottle;
        pendingWitchDrink = null;
        pendingWitchBrew = null;
        pendingWitchBorrowed = ItemStack.EMPTY;
        pendingWitchBottle = ItemStack.EMPTY;
        pendingWitchDrinkTicks = 0;
        if (state == null || !(state.mob instanceof Witch witch)) return;
        // Vanilla's flag and slowdown are cleared even for a unit that is no longer alive: leaving a pose on a
        // corpse is exactly the temporary state this encounter promised not to leave behind.
        witchAccess(witch).tactical$clearDrink();
        giveBackBorrowedHand(witch, borrowed, owned, witch.isAlive() && !witch.isRemoved());
    }

    /**
     * Put the borrowed item back into the hand this presentation borrowed it from - and only if that slot still
     * holds the bottle this presentation put there.
     *
     * <p>An external callback that legitimately replaced the main hand during the pose keeps its new item: it is
     * neither swallowed nor re-created, and the borrowed stack is never inserted anywhere else, so nothing is
     * duplicated. A unit that is dead or removed gets no item back - its own death drop has already read the
     * hand, or will read it after {@link #restoreWitchDrinkBeforeDeath(LivingEntity)} ran.</p>
     */
    private void giveBackBorrowedHand(Witch witch, ItemStack borrowed, ItemStack owned, boolean writable) {
        if (!writable || owned.isEmpty()) return;
        if (!ItemStack.matches(witch.getMainHandItem(), owned)) return;
        witch.setItemSlot(EquipmentSlot.MAINHAND, borrowed);
    }

    /**
     * Give the borrowed item back before vanilla's own death processing reads the hand for drops.
     *
     * <p>Called from the death hook at the lowest priority, so the real item is what drops instead of the
     * temporary bottle. It settles no dose, heals nothing and moves nothing: only the equip slot and the drink
     * presentation are touched.</p>
     *
     * @return true when this death really ended a drink this encounter was presenting
     */
    public boolean restoreWitchDrinkBeforeDeath(LivingEntity actor) {
        if (actor == null || pendingWitchDrink == null || !pendingWitchDrink.equals(actor.getUUID())) return false;
        EnemyState state = enemies.get(pendingWitchDrink);
        ItemStack borrowed = pendingWitchBorrowed;
        ItemStack owned = pendingWitchBottle;
        pendingWitchDrink = null;
        pendingWitchBrew = null;
        pendingWitchBorrowed = ItemStack.EMPTY;
        pendingWitchBottle = ItemStack.EMPTY;
        pendingWitchDrinkTicks = 0;
        if (state == null || !(state.mob instanceof Witch witch)) return false;
        witchAccess(witch).tactical$clearDrink();
        // The unit is dying, so a writable slot is exactly what the drop pass is about to read.
        giveBackBorrowedHand(witch, borrowed, owned, true);
        return true;
    }

    /**
     * The ammunition the native shot will really draw.
     *
     * <p>Read through the same vanilla accessors the firing code uses, so the planned piercing, the planned
     * flight and the projectile that really leaves cannot describe two different things.</p>
     */
    private static ItemStack ammoFor(Mob mob, MobRangedLoadout loadout, ItemStack weapon) {
        if (loadout.weapon() == RangedWeapon.CROSSBOW) {
            ChargedProjectiles charged = weapon.get(DataComponents.CHARGED_PROJECTILES);
            if (charged != null && !charged.isEmpty()) return charged.getItems().get(0);
        }
        return mob.getProjectile(weapon);
    }

    /** The piercing the real arrow will carry: the same vanilla count the projectile applies to itself. */
    private int piercingOf(ItemStack weapon, ItemStack ammo) {
        return net.minecraft.world.item.enchantment.EnchantmentHelper.getPiercingCount(level, weapon, ammo);
    }

    /**
     * One ranged main action as a bounded transaction over what it can really change.
     *
     * <p>Scope is exactly the two hand stacks (the weapon with its real charged projectiles and durability, and
     * the ammunition stack the shot draws from), the crossbow charging pose and the actor's own aim. A world
     * change made by some unrelated callback is not this transaction's business and is never replayed.</p>
     */
    private record RangedTransaction(Mob mob, MobRangedLoadout loadout, ItemStack weapon, ItemStack other,
                                     boolean charging, float yRot, float xRot, float yHeadRot, float yBodyRot) {
        static RangedTransaction begin(Mob mob, MobRangedLoadout loadout) {
            boolean main = loadout.hand() == InteractionHand.MAIN_HAND;
            return new RangedTransaction(mob, loadout,
                    (main ? mob.getMainHandItem() : mob.getOffhandItem()).copy(),
                    (main ? mob.getOffhandItem() : mob.getMainHandItem()).copy(),
                    mob instanceof net.minecraft.world.entity.monster.Pillager pillager && pillager.isChargingCrossbow(),
                    mob.getYRot(), mob.getXRot(), mob.getYHeadRot(), mob.yBodyRot);
        }

        boolean stillHoldsWeapon() {
            return loadout.equals(MobRangedLoadout.of(loadout.weapon(),
                    MobRangedLoadout.carried(mob.getMainHandItem()),
                    MobRangedLoadout.carried(mob.getOffhandItem())));
        }

        void restore() {
            boolean main = loadout.hand() == InteractionHand.MAIN_HAND;
            mob.setItemSlot(main ? EquipmentSlot.MAINHAND : EquipmentSlot.OFFHAND, weapon);
            mob.setItemSlot(main ? EquipmentSlot.OFFHAND : EquipmentSlot.MAINHAND, other);
            if (mob instanceof net.minecraft.world.entity.monster.Pillager pillager) {
                pillager.setChargingCrossbow(charging);
            }
            mob.setYRot(yRot);
            mob.setYHeadRot(yHeadRot);
            mob.setYBodyRot(yBodyRot);
            mob.setXRot(xRot);
        }
    }

    /**
     * Load an empty crossbow through the vanilla item path.
     *
     * <p>{@code releaseUsing} at full charge is the exact vanilla load: it draws this actor's own
     * {@code getProjectile} ammunition (a monster's native default arrow, never a player inventory), applies
     * real multishot/piercing enchants and stores the real charged projectiles. Nothing is charged here.</p>
     */
    private static boolean loadCrossbow(Mob mob, MobRangedLoadout loadout) {
        ItemStack stack = loadout.stack(mob);
        if (!(stack.getItem() instanceof CrossbowItem crossbow)) return false;
        if (CrossbowItem.isCharged(stack)) return true;
        // getUseDuration - 0 is the full charge duration, so no wall-clock using time is invented.
        crossbow.releaseUsing(stack, mob.level(), mob, 0);
        return CrossbowItem.isCharged(stack);
    }

    private static boolean loadedFirework(ItemStack weapon) {
        ChargedProjectiles charged = weapon.get(DataComponents.CHARGED_PROJECTILES);
        return charged != null && !charged.isEmpty() && charged.contains(Items.FIREWORK_ROCKET);
    }

    // ------------------------------------------------------------------
    // enderman: one native relocation, one bounded reaction, one water clock
    // ------------------------------------------------------------------

    /** An enderman is the one actor this ruleset relocates through the native entry; never a superclass check. */
    private static boolean isEndermanActor(Mob mob) {
        return mob != null && mob.getType() == EntityType.ENDERMAN;
    }

    private static TacticalEndermanAccess endermanAccess(Mob mob) {
        if (mob instanceof TacticalEndermanAccess access) return access;
        throw new IllegalStateException("Enderman tactical mixin missing: register tactical.enderman.mixins.json");
    }

    /**
     * Quoted price of this actor's next own-turn relocation, or 0 for anything that is not an enderman.
     *
     * <p>The 20 AP base is this ruleset's own value and is configurable; the +25% per prior paid action of the
     * own turn is applied by the same quote every other main action uses, which is why a melee after a teleport
     * really costs its own increased price.</p>
     */
    private int endermanTeleportCost(EnemyState enemy) {
        if (enemy == null || !isEndermanActor(enemy.mob)) return 0;
        return quote(intConfig(TacticalConfig.INSTANCE.endermanTeleportApCost,
                BattleRules.ENDERMAN_TELEPORT_COST), enemy.paidActions);
    }

    /**
     * The fixed base price of one reaction.
     *
     * <p>A reaction is not a main action: it neither reads nor advances the paid-action surcharge, so it always
     * costs the same configured base AP of the unit it protects.</p>
     */
    private int endermanReactionCost(EnemyState enemy) {
        if (enemy == null || !isEndermanActor(enemy.mob)) return 0;
        return intConfig(TacticalConfig.INSTANCE.endermanTeleportApCost, BattleRules.ENDERMAN_TELEPORT_COST);
    }

    /** This encounter's own members are what a landing point may not already contain. */
    private boolean occupiedByOthers(EnemyState actor, GridPos cell) {
        for (PlayerMember member : members.values()) {
            if (member.state.cell().equals(cell)) return true;
        }
        for (EnemyState other : enemies.values()) {
            if (other == actor) continue;
            if (other.mob.isAlive() && !other.mob.isRemoved() && other.cell.equals(cell)) return true;
        }
        return false;
    }

    /** True while that state is still this encounter's live unit, and this encounter is still running. */
    private boolean liveEndermanState(EnemyState state) {
        if (state == null || finished || ending) return false;
        if (enemies.get(state.mob.getUUID()) != state) return false;
        Mob mob = state.mob;
        return mob.isAlive() && !mob.isRemoved() && mob.level() == level && isEndermanActor(mob);
    }

    /**
     * One relocation proposal for this own turn, resolved at most once and then only re-validated.
     *
     * <p>The bounded scan is the expensive part, so planning, validation and the commit all read the same
     * proposal instead of each opening a new search. A proposal that stopped being legal is refused - it is
     * never replaced by an endless hunt for another point inside one turn.</p>
     */
    private EndermanLanding.Landing endermanProposal(EnemyState state) {
        if (!liveEndermanState(state)) return null;
        if (state.endermanScanned) return state.endermanProposal;
        state.endermanScanned = true;
        state.endermanProposal = nearestLanding(state, state.endermanEscapeThisTurn,
                BattleRules.ENDERMAN_TELEPORT_CANDIDATES);
        return state.endermanProposal;
    }

    /**
     * The best landing this action may use, examining at most {@code examined} cells.
     *
     * <p>An escape only accepts a dry, sheltered point: relocating out of the rain into more rain would be a
     * paid move that fixes nothing, which is why "no dry point" stays a refusal instead of a cheaper answer.</p>
     */
    private EndermanLanding.Landing nearestLanding(EnemyState state, boolean escape, int examined) {
        if (!(state.mob instanceof EnderMan enderman)) return null;
        GridPos targetCell = participantCell(actionOpponent(state));
        List<GridPos> cells = EndermanLanding.candidates(state.cell, targetCell, escape,
                BattleRules.ENDERMAN_TELEPORT_RANGE, examined);
        for (GridPos cell : cells) {
            EndermanLanding.Landing landing = new EndermanLanding.Landing(cell, centerOf(cell));
            if (!EndermanLanding.legal(level, enderman, landing, other -> occupiedByOthers(state, other), zone)) {
                continue;
            }
            if (escape && EndermanLanding.exposed(level, enderman, landing.feet())) continue;
            return landing;
        }
        return null;
    }

    /** Whether one landing this turn would really pass every gate, from the same proposal the commit uses. */
    private boolean endermanCanTeleport(EnemyState state) {
        if (!liveEndermanState(state) || state.endermanTeleportsLeft <= 0) return false;
        return endermanProposal(state) != null;
    }

    /** What the planner is allowed to know, read from the same state that prices and commits the action. */
    private EndermanState endermanState(EnemyState state) {
        if (state == null || !isEndermanActor(state.mob) || !liveEndermanState(state)) return EndermanState.NONE;
        boolean falling = terrainFall.unit(state.mob.getUUID()) != null;
        boolean busy = isBusy() || !isActorTurn(state.mob);
        boolean landing = endermanCanTeleport(state);
        return new EndermanState(state.endermanTeleportsLeft, state.endermanExposed, state.endermanEscapeThisTurn,
                falling, busy, landing);
    }

    /**
     * One authorized native relocation request.
     *
     * <p>Valid only while the encounter is driving the native entry: it carries where the body really was when the
     * request started, what the relocation is for, and how many native attempts are still allowed. The landing
     * gate answers inside this scope and nowhere else, so a native entry can never relocate this unit on its own
     * authority - and the scope is released in a {@code finally}, including when the native call throws.</p>
     */
    private static final class EndermanRequest {
        private final GridPos originCell;
        private final Vec3 originFeet;
        private final boolean escape;
        private final int attemptsAllowed;
        private int attempts;
        private EndermanLanding.Landing allowed;

        private EndermanRequest(GridPos originCell, Vec3 originFeet, boolean escape, int attemptsAllowed) {
            this.originCell = originCell;
            this.originFeet = originFeet;
            this.escape = escape;
            this.attemptsAllowed = Math.max(0, attemptsAllowed);
        }
    }

    /**
     * One own-turn relocation through vanilla's own teleport entry.
     *
     * <p>The one commit point: quota, price, and the cached proposal are re-validated against the live world,
     * then vanilla's private {@code teleport(DDD)} runs inside a scoped request. That method had already let the
     * {@code EnderEntity} event re-point the destination before the landing gate sees it, so what this commits is
     * the point the gate really allowed - never a position the entity was moved to first and pulled back from.</p>
     */
    private boolean teleport(EnemyState state) {
        if (!liveEndermanState(state)) return false;
        if (!isActorTurn(state.mob) || isBusy()) return false;
        if (state.endermanTeleportsLeft <= 0) return false;
        if (!(state.mob instanceof EnderMan enderman)) return false;
        int cost = endermanTeleportCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        EndermanLanding.Landing proposal = endermanProposal(state);
        if (proposal == null) {
            refuseTeleport(state);
            return false;
        }
        if (!EndermanLanding.legal(level, enderman, proposal, other -> occupiedByOthers(state, other), zone)) {
            // The world changed under the proposal. It is dropped for this turn instead of scanning again.
            state.endermanProposal = null;
            refuseTeleport(state);
            return false;
        }
        if (!commitEndermanTeleport(state, enderman, proposal, state.endermanEscapeThisTurn)) {
            refuseTeleport(state);
            return false;
        }
        state.ap -= cost;
        state.paidActions++;
        state.endermanTeleportsLeft = Math.max(0, state.endermanTeleportsLeft - 1);
        state.endermanProposal = null;
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_TELEPORT,
                BattleText.name(state.mob), BattleText.literal(state.cell.toString())));
        sendState();
        return true;
    }

    /**
     * Drive the native entry once inside a scoped request and commit the position it really produced.
     *
     * <p>The landing gate already validated the final point (range from the real origin, purpose, full support)
     * before vanilla moved the body; this only reads the result and makes the encounter's state agree with it. A
     * point that is somehow not the allowed one is refused without charging and without dragging the body back.
     * A refused or vetoed attempt costs nothing: the caller's own quotas stay untouched.</p>
     */
    private boolean commitEndermanTeleport(EnemyState state, EnderMan enderman, EndermanLanding.Landing proposal,
                                           boolean escape) {
        EndermanRequest request = new EndermanRequest(state.cell, enderman.position(), escape, 1);
        boolean returned;
        state.endermanRequest = request;
        try {
            returned = EndermanNative.teleportTo(enderman, proposal.feet().x, proposal.feet().y, proposal.feet().z);
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] native enderman teleport failed for {}; nothing was charged",
                    enderman.getUUID(), failure);
            returned = false;
        } finally {
            state.endermanRequest = null;
        }
        EndermanLanding.Landing allowed = request.allowed;
        if (!returned || allowed == null) return false;
        Vec3 after = enderman.position();
        GridPos real = new GridPos(Mth.floor(after.x), Mth.floor(after.y + 1.0E-7D), Mth.floor(after.z));
        // The gate allowed exactly one point; anything else means the world moved under it.
        if (!real.equals(allowed.cell())) {
            Tactical.LOGGER.warn("[Tactical] enderman {} landed on {} instead of the allowed {}", enderman.getUUID(),
                    real, allowed.cell());
            return false;
        }
        state.cell = real;
        // The feet the body really holds now are the feet every later range check must use.
        state.airOffset = after.subtract(centerOf(real));
        state.endermanProposal = null;
        state.endermanScanned = false;
        enderman.setDeltaMovement(Vec3.ZERO);
        enderman.fallDistance = 0;
        return true;
    }

    private void refuseTeleport(EnemyState state) {
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_TELEPORT_REFUSED,
                BattleText.name(state.mob)));
        sendState();
    }

    /**
     * The one successful reaction of this cycle.
     *
     * <p>Only a real attack on the native projectile/potion branch, from this encounter's other side, is
     * considered at all: a bystander, a same-side unit or another encounter's member cannot make this unit pay AP
     * or move, and a plain melee or a blast is never a dodge. The search is bounded by
     * {@link BattleRules#ENDERMAN_HURT_CANDIDATES} cells and one native attempt, and the success quota is spent
     * only when the body really moved - a refused attempt stays free.</p>
     */
    private boolean endermanReaction(EnemyState state, EnderMan enderman, DamageSource source) {
        if (!liveEndermanState(state) || state.endermanReactionSuccess) return false;
        if (!endermanAttackIsOpposed(state, source)) return false;
        // That unit's own exclusive flows only: a global busy check would also refuse a real shot resolution.
        if (endermanSelfBusy(state, enderman)) return false;
        int cost = endermanReactionCost(state);
        // No price the unit can pay: no search at all, nothing charged.
        if (cost <= 0 || state.ap < cost) return false;
        EndermanLanding.Landing landing = nearestLanding(state, false, BattleRules.ENDERMAN_HURT_CANDIDATES);
        if (landing == null) return false;
        if (!commitEndermanTeleport(state, enderman, landing, false)) return false;
        state.ap -= cost;
        state.endermanReactionSuccess = true;
        // The body really left the spot it was hit on, so nothing is left to escape from on its own turn.
        state.endermanEscapeThisTurn = false;
        state.endermanPendingEscape = false;
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_TELEPORT_REACTION,
                BattleText.name(state.mob)));
        sendState();
        return true;
    }

    /**
     * Whether that unit itself is inside a flow a relocation may not interrupt.
     *
     * <p>Deliberately per unit and not {@link #isBusy()}: another unit's projectile still in the air is exactly
     * the window this reaction exists for, so a global "something is happening" check would refuse the very case
     * the rules name.</p>
     */
    private boolean endermanSelfBusy(EnemyState state, EnderMan enderman) {
        if (terrainFall.unit(enderman.getUUID()) != null) return true;
        if (state.endermanRequest != null) return true;
        if (enemyMoving && enderman.getUUID().toString().equals(queue.current())) return true;
        return enderman.fallDistance > 1.0F;
    }

    /** A projectile or a cast is only this unit's business when its source belongs to the other side. */
    private boolean endermanAttackIsOpposed(EnemyState state, DamageSource source) {
        if (source == null) return false;
        Entity attacker = source.getEntity();
        if (attacker instanceof LivingEntity living && living != state.mob && opposed(state.mob, living)) return true;
        Entity direct = source.getDirectEntity();
        return direct instanceof LivingEntity living && living != state.mob && opposed(state.mob, living);
    }

    /**
     * The turn translation of the native levitation effect, for one AI unit at its own turn start.
     *
     * <p>Vanilla lifts a floating body every tick; a turn-based encounter cannot honour that without letting a
     * wall-clock timer decide where a unit stands, and the effect's own duration is already settled on this
     * unit's own-turn clock by {@code BattleEffects}. What is left is one controlled relocation per own turn,
     * bounded by the live ceiling, the battlefield and the unit's own body space, and a hold that keeps the
     * unit exactly there until the effect is gone. A unit with no effect is not lifted and is not held: if it is
     * standing in the air its descent belongs to the existing forced-fall rule, from the position it really has.</p>
     *
     * <p>A hold from the previous own cycle is <b>renewed</b>, not a reason to stand still: while the native
     * effect lasts, every own turn rises once from the feet the body really has. Otherwise the rule would lift a
     * body exactly once and then freeze it for the whole duration, which is not a translation of anything.</p>
     *
     * <p>Deliberately not {@code flying}: a floating unit keeps its ordinary cell, its ordinary pathing and
     * its ordinary support rules, and gains no air route from this. Deliberately not a victim charge either: being
     * lifted is not an action of the lifted unit.</p>
     */
    private void riseWithLevitation(UUID id, LivingEntity body, GridPos cell, boolean player) {
        if (id == null || body == null) return;
        if (!body.isAlive() || body.isRemoved() || body.level() != level) {
            motion.release(id);
            return;
        }
        net.minecraft.world.effect.MobEffectInstance levitation =
                body.getEffect(net.minecraft.world.effect.MobEffects.LEVITATION);
        if (levitation == null) {
            // Expired, removed or cancelled by another mod: the hold ends here and the descent is the fall rule's
            // business, from the position the body really has.
            motion.release(id);
            return;
        }
        boolean risen = motion.beginRise(body, player, levitation.getAmplifier());
        if (DeveloperTrace.enabled()) {
            GridPos fromCell = new GridPos(Mth.floor(body.getX()), Mth.floor(body.getY() + 1.0E-7D),
                    Mth.floor(body.getZ()));
            GridPos upCell = new GridPos(fromCell.x(), fromCell.y() + 1, fromCell.z());
            Tactical.LOGGER.info("[Tactical] dev-trace levitation rise session={} tick={} uuid={} amplifier={} "
                            + "risen={} feet={} cell={} held={} from={}/in={} up={}/in={} free={} loaded={} "
                            + "clear={}", session.sessionId(), ticks, id,
                    levitation.getAmplifier(), risen, body.position(), cell, motion.describe(),
                    fromCell, zone.contains(fromCell), upCell, zone.contains(upCell),
                    occupied(upCell),
                    level.isLoaded(BlockPos.containing(body.getX(), body.getY() + 1.0D, body.getZ())),
                    level.noCollision(body, body.getBoundingBox().move(0.0D, 1.0D, 0.0D)));
        }
        if (risen) {
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_LEVITATION_RISE,
                    BattleText.name(body)));
            sendState();
        }
    }

    /** The AI-unit form of the same rule. */
    private void riseWithLevitation(EnemyState enemy) {
        if (enemy == null || enemy.mob == null) return;
        riseWithLevitation(enemy.mob.getUUID(), enemy.mob, enemy.cell, false);
    }

    /** The member form: an ordinary player is lifted by exactly the same rule and its own frame is synchronized. */
    private void riseWithLevitation(PlayerMember member) {
        if (member == null || member.entity == null) return;
        GridPos cell = member.state.cell();
        riseWithLevitation(member.id(), member.entity, cell == null ? cellOf(member.entity) : cell, true);
    }

    /**
     * Start one own turn of a controlled enderman.
     *
     * <p>Fresh quotas for this turn, the exposure fact read from the entity itself, and - when it is really
     * standing in water or rain - one real native hit of the same drown source vanilla would have applied per
     * tick. This is the encounter's whole water clock: vanilla's per-tick call is suspended while this handler
     * is installed, so nothing is lost on wall-clock ticks and nothing is settled twice.</p>
     */
    private void beginEndermanTurn(EnemyState state) {
        if (!isEndermanActor(state.mob) || !(state.mob instanceof EnderMan enderman)) return;
        state.endermanTeleportsLeft = 1;
        state.endermanReactionSuccess = false;
        state.endermanScanned = false;
        state.endermanProposal = null;
        state.endermanRequest = null;
        state.endermanEscapeThisTurn = state.endermanPendingEscape;
        state.endermanPendingEscape = false;
        state.endermanExposed = enderman.isInWaterRainOrBubble();
        if (!state.endermanExposed) return;
        state.endermanEscapeThisTurn = true;
        if (enderman.isAlive() && !enderman.isRemoved()) {
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_WATER_CLOCK, BattleText.name(enderman)));
            enderman.hurt(level.damageSources().drown(), 1.0F);
        }
    }

    /** Install the single routing handler this unit's native teleports answer to. */
    private void installEndermanHandler(EnemyState state) {
        if (!isEndermanActor(state.mob)) return;
        state.endermanHandler = new EndermanHandler(state);
        endermanAccess(state.mob).tactical$setLandingHandler(state.endermanHandler);
    }

    /**
     * Give the unit back to its own vanilla behaviour and drop every transient of this encounter.
     *
     * <p>Idempotent and safe on a dead, removed or already-released unit: the carried block, the equipment and
     * the final position are the entity's own and are never restored from an admission snapshot.</p>
     */
    private void releaseEndermanState(EnemyState state) {
        if (state == null || state.endermanHandler == null) return;
        state.endermanHandler = null;
        state.endermanTeleportsLeft = 0;
        state.endermanReactionSuccess = false;
        state.endermanScanned = false;
        state.endermanProposal = null;
        state.endermanRequest = null;
        state.endermanPendingEscape = false;
        state.endermanEscapeThisTurn = false;
        state.endermanHurtDepth = 0;
        state.endermanHurtBranch = false;
        if (state.mob instanceof TacticalEndermanAccess access) access.tactical$setLandingHandler(null);
    }

    // ------------------------------------------------------------------
    // shulker: typed routing into the dedicated controller
    // ------------------------------------------------------------------

    /**
     * The encounter's own door into the shulker controller.
     *
     * <p>Nothing about this family's rules lives in this class any more: the attachment geometry, the per-kind
     * quotas, the visible window, the relocation proposal, the native reaction scope and the child hand-over all
     * belong to {@link ShulkerController}. What stays here is exactly what a controller may not know - identity,
     * AP, the roster, the battlefield, the journal and the admission transaction - exposed through a small seat.</p>
     */
    private final ShulkerController shulkers = new ShulkerController(new ShulkerSeat());

    /** Install the one routing handler this shell's native code answers while this encounter owns it. */
    private void installShulkerHandler(EnemyState state) {
        shulkers.install(state);
    }

    /** Give one shell back to its own vanilla tick, keeping its real final position and effects. */
    private void releaseShulkerState(EnemyState state) {
        if (state == null || state.mob == null) return;
        shulkers.release(state);
        ShulkerBullets.forgetActor(state.mob.getUUID());
    }

    /** Start one own turn of a controlled shell. */
    private void beginShulkerTurn(EnemyState state) {
        shulkers.beginTurn(state);
    }

    /** Keep every controlled shell honest once per encounter tick. */
    private void maintainShulker() {
        shulkers.maintain();
    }

    /** What the planner is allowed to know about one shell. */
    private ShulkerState shulkerState(EnemyState state) {
        ShulkerState answer = shulkers.state(state);
        if (DeveloperTrace.enabled() && answer.valid()) {
            Tactical.LOGGER.info("[Tactical] dev-trace shulker state session={} uuid={} ap={} paid={} busy={} "
                            + "actorTurn={} shoot={} teleport={} target={} cell={} runs={}", session.sessionId(),
                    state.mob.getUUID(), state.ap, state.paidActions, isBusy(), isActorTurn(state.mob),
                    answer.mayShoot(), answer.mayTeleport(),
                    actionOpponent(state) == null ? "none" : actionOpponent(state).getName().getString(),
                    state.cell, shulkers.describe());
        }
        return answer;
    }

    /** One native bullet, committed through the controller. */
    private boolean shulkerShot(EnemyState state) {
        return shulkers.shoot(state);
    }

    /** One native relocation, committed through the controller. */
    private boolean shulkerTeleport(EnemyState state) {
        return shulkers.relocate(state);
    }

    /**
     * The encounter's own entry for a real hit on a controlled shell.
     *
     * <p>Called from the incoming-damage hook inside the native {@code hurt} scope, before vanilla's damage path,
     * because the one bounded reaction a shell may take lives inside it.</p>
     */
    public void shulkerIncomingDamage(Shulker shulker, DamageSource source) {
        if (finished || ending || shulker == null) return;
        EnemyState state = enemies.get(shulker.getUUID());
        if (state == null || state.mob != shulker) return;
        shulkers.incomingDamage(state, source);
    }

    /** Native {@code hurt} entry of one shell: open its own bounded reaction scope. */
    public void shulkerHurtBegan(Shulker shulker) {
        if (finished || ending || shulker == null) return;
        EnemyState state = enemies.get(shulker.getUUID());
        if (state == null || state.mob != shulker) return;
        shulkers.beginHurt(shulker);
    }

    /** Native {@code hurt} return: settle the real receipt and drop the whole scope. */
    public void shulkerHurtEnded(Shulker shulker) {
        if (shulker == null) return;
        EnemyState state = enemies.get(shulker.getUUID());
        if (state == null || state.mob != shulker) return;
        shulkers.endHurt(shulker);
    }

    // ------------------------------------------------------------------
    // breeze: typed routing into the dedicated controller
    // ------------------------------------------------------------------

    /**
     * The encounter's own door into the breeze controller.
     *
     * <p>Nothing about this family's rules lives in this class: the per-kind quotas, the charge timeline, the one
     * jump arc, the bounded retreat and the deflection record all belong to {@link BreezeController}. What stays
     * here is exactly what a controller may not know - identity, AP, the roster, the battlefield, the journal, the
     * real native entity writes and the admission of one native projectile - exposed through a small seat.</p>
     */
    private final BreezeController breezes = new BreezeController(new BreezeSeat());

    /** Install the one routing handler this breeze's own native code answers while this encounter owns it. */
    private void installBreezeState(EnemyState state) {
        if (state == null || state.mob == null) return;
        if (!BreezeController.isActor(state.mob)) return;
        breezes.install(state);
    }

    /** Give one breeze back to its own vanilla tick, keeping its real final position and effects. */
    private void releaseBreezeState(EnemyState state) {
        if (state == null || state.mob == null) return;
        breezes.release(state);
    }

    /** Start one own turn of a controlled breeze. */
    private void beginBreezeTurn(EnemyState state) {
        breezes.beginTurn(state);
    }

    /** What the planner is allowed to know about one breeze. */
    private BreezeState breezeState(EnemyState state) {
        BreezeState answer = breezes.state(state);
        if (DeveloperTrace.enabled() && answer.valid()) {
            Tactical.LOGGER.info("[Tactical] dev-trace breeze state session={} uuid={} ap={} paid={} busy={} "
                            + "actorTurn={} shoot={} jump={} shotUsed={} maneuvered={} shotCost={} jumpCost={} "
                            + "target={} cell={} runs={}", session.sessionId(),
                    state.mob.getUUID(), state.ap, state.paidActions, isBusy(), isActorTurn(state.mob),
                    answer.mayShoot(), answer.mayJump(), answer.shotUsed(), answer.maneuvered(),
                    answer.shotCost(), answer.jumpCost(),
                    actionOpponent(state) == null ? "none" : actionOpponent(state).getName().getString(),
                    state.cell, breezes.describe());
        }
        return answer;
    }

    /** One native wind charge, committed through the controller. */
    private boolean breezeShot(EnemyState state) {
        return breezes.shoot(state);
    }

    /** One native long jump, committed through the controller. */
    private boolean breezeJump(EnemyState state) {
        return breezes.jump(state);
    }

    /** One bounded ground retreat, resolved by the controller. */
    private List<GridPos> breezeSlide(EnemyState state) {
        return breezes.slide(state);
    }

    /**
     * One tick of every controlled breeze's own charge timeline.
     *
     * <p>A breeze's charge is two clocks, not one: the native inhale/recovery timeline, which the controller owns,
     * and the real tracked flight of the shot it released, which the encounter already tracks for every other
     * ranged kind. The turn is handed back exactly once and only when <em>both</em> are finished. The native
     * recovery is four ticks while a shot fired from the far end of the band flies for twenty or more, so a
     * timeline-only hand-back would start the next own turn - its recovery and its AP - while the shot that turn
     * paid for was still in the air.</p>
     *
     * <p>Nothing is billed here and no clock is advanced early: the price of the charge was committed when the
     * world really took the projectile. A cancelled spawn, a refused facing or a dying actor clears the barrier
     * without a second charge, and if the queue already moved on for another reason the deferred hand-back is
     * simply dropped instead of advancing a turn twice.</p>
     */
    private void tickBreezes() {
        BreezeController.Tick tick = breezes.tick();
        if (tick.handBack() != null) {
            String current = queue.current();
            if (!finished && !ending && tick.handBack().toString().equals(current)) {
                // That breeze's own native timeline really ended. Its shot may still be flying, so the turn stays
                // with it until the real tracked flight has resolved too.
                breezeHandBack = tick.handBack();
            }
        }
        if (breezeHandBack != null) {
            UUID handBack = breezeHandBack;
            if (breezeHandBackIsOver(handBack)) {
                breezeHandBack = null;
                String current = queue.current();
                if (!finished && !ending && handBack.toString().equals(current)) {
                    advanceTurn();
                    return;
                }
            }
        }
        if (tick.changed()) sendState();
    }

    /**
     * Whether the deferred breeze hand-back can no longer be honoured, or is not owed yet.
     *
     * <p>The barrier is released - never advanced from here - when the encounter is finishing, when the breeze
     * stopped holding the turn for any other reason, or when that breeze left the roster. It is held while the
     * breeze still owns another frame of its own timeline or while any real flight of this encounter is still
     * unresolved.</p>
     */
    private boolean breezeHandBackIsOver(UUID breezeId) {
        if (finished || ending) return true;
        if (breezeId == null) return true;
        if (breezes.charging(breezeId) || breezes.jumping(breezeId)) return false;
        EnemyState state = enemies.get(breezeId);
        if (state == null || state.mob == null || !state.mob.isAlive() || state.mob.isRemoved()) return true;
        return !projectiles.pending();
    }

    /**
     * One frame of one controlled breeze's native jump.
     *
     * <p>Every frame is re-proved by the controller before the body is written; what stays here is the encounter's
     * own turn handling: an untouched refusal is free and ends the turn, an interrupted jump keeps its price, stops
     * where the body really is and hands the descent to the ordinary fall rule, and a landed jump buys exactly one
     * newly legal shot or its end.</p>
     */
    private void stepBreezeJump(EnemyState enemy) {
        BreezeController.JumpStep step = breezes.stepJump(enemy);
        switch (step) {
            case IDLE -> {
                enemyMoving = false;
                advanceTurn();
            }
            case ADVANCED -> { }
            case LANDED -> {
                enemyMoving = false;
                enemyStepping = false;
                enemyPath = List.of();
                if (targetLost(enemy)) {
                    sendState();
                    advanceTurn();
                    return;
                }
                AiAction followUp = ai.afterMovement(aiContext(enemy));
                // A jump buys one shot or the end: never a second jump, never a fresh slide inside this turn.
                boolean allowed = followUp.kind() == AiAction.Kind.BREEZE_SHOT
                        || followUp.kind() == AiAction.Kind.END_TURN;
                resolveAiAction(enemy, allowed ? followUp : AiAction.endTurn());
            }
            case REFUSED, STOPPED -> {
                enemyMoving = false;
                enemyStepping = false;
                enemyPath = List.of();
                sendState();
                advanceTurn();
            }
        }
    }

    /**
     * The encounter's answers for the burst of one of its own marked wind charges.
     *
     * <p>The controller of the charge's own firing breeze is not asked to decide anything here: the shape of the
     * burst is vanilla's. What this encounter adds is who may be affected at all and who really performs the one
     * displacement a body accepted.</p>
     */
    @javax.annotation.Nullable
    BreezeBurst.Scope windBurst(net.minecraft.world.entity.projectile.windcharge.BreezeWindCharge charge,
                                BreezeWindCharges.Owner owner) {
        if (charge == null || owner == null || finished || ending) return null;
        if (!owner.sessionId().equals(session.sessionId())) return null;
        LivingEntity actor = liveParticipant(owner.actorId());
        if (!(actor instanceof net.minecraft.world.entity.monster.breeze.Breeze breeze)) return null;
        return new BreezeBurst.Scope() {
            /** Every accepted body this encounter will move itself, with the displacement it really took. */
            private final java.util.List<LivingEntity> bodies = new java.util.ArrayList<>();
            private final java.util.List<Vec3> deltas = new java.util.ArrayList<>();

            @Override public boolean protects(LivingEntity body) {
                if (body == null) return true;
                // An owned burst whose own source stopped being valid answerable - the firing body died, left or
                // was replaced inside this very callback - stays fail-closed: nothing at all is affected. The
                // stake is not "cancel the already-running native method" (a discard cannot do that) but "this
                // exact burst may never become a wild one".
                if (finished || ending) return true;
                if (!stillOwned()) return true;
                // The firing body itself, its own side, a bystander who is not in this encounter and another
                // encounter's member are never part of this burst.
                if (body == breeze) return true;
                if (!isParticipant(body)) return true;
                if (allied(breeze, body)) return true;
                return !opposed(breeze, body);
            }

            /** Whether the firing body is still exactly the participant this encounter holds right now. */
            private boolean stillOwned() {
                if (!breeze.isAlive() || breeze.isRemoved() || breeze.level() != level) return false;
                EnemyState held = enemies.get(breeze.getUUID());
                return held != null && held.mob == breeze;
            }

            @Override public boolean capture(LivingEntity body, Vec3 accepted) {
                if (body == null || accepted == null) return false;
                if (finished || ending || !stillOwned()) return false;
                if (!body.isAlive() || body.isRemoved() || body.level() != level) return false;
                bodies.add(body);
                deltas.add(accepted);
                return true;
            }

            @Override public void settle() {
                for (int index = 0; index < bodies.size(); index++) {
                    LivingEntity body = bodies.get(index);
                    Vec3 delta = deltas.get(index);
                    if (body.isAlive() && !body.isRemoved() && body.level() == level) {
                        // The one motion owner decides how far the body really goes: the native vector is the
                        // request, the swept proof is what this encounter accepts, and the real fractional
                        // position is authoritative afterwards.
                        boolean player = body instanceof ServerPlayer;
                        motion.applyImpulse(body, player, delta, breeze.getUUID());
                    }
                }
                bodies.clear();
                deltas.clear();
                sendState();
            }
        };
    }

    /**
     * Whether one already-reversed marked shot may still affect that body.
     *
     * <p>Asked by every per-kind projectile guard <em>after</em> it proved the projectile is one of this
     * encounter's. A projectile the breeze never deflected keeps the guard's own original answer, so no old
     * behaviour changes; a deflected one answers to the deflecting body's own live relations, so it can never
     * strike that body, its allies, a bystander or another encounter, and the original firing receipt is untouched.
     * </p>
     */
    boolean reflectionAllows(net.minecraft.world.entity.projectile.Projectile projectile, Entity victim) {
        BreezeDeflections.Reflection reflection = reflectedAuthority(projectile);
        if (reflection == null) return true;
        if (!(victim instanceof LivingEntity body)) return false;
        return deflectorAllows(reflection, body);
    }

    /**
     * The real reflection of that exact shot, when it belongs to this live encounter.
     *
     * <p>Both facts are proved, never assumed: the record must have been written for this encounter's session, and
     * the body that really deflected the shot must still be a live participant. Anything else answers {@code null},
     * which sends the shot back to its own original rule instead of lending it an authority nobody is left to own.
     * </p>
     */
    @javax.annotation.Nullable
    private BreezeDeflections.Reflection reflectedAuthority(net.minecraft.world.entity.projectile.Projectile shot) {
        BreezeDeflections.Reflection reflection = BreezeDeflections.of(shot);
        if (reflection == null || finished || ending) return null;
        if (!reflection.sessionId().equals(session.sessionId())) return null;
        return liveParticipant(reflection.deflectorId()) == null ? null : reflection;
    }

    /**
     * Whether a really reversed shot may affect that body, asked of the body that turned it around.
     *
     * <p>This <em>replaces</em> the shooting side's own relation rule, it is not ANDed with it. A reversal exists
     * to send a shot back at the side that fired it, and in a two-side battle the set of bodies opposed to both the
     * original shooter and the deflector is empty - so requiring both answers would make every reversed shot
     * unable to hit anybody at all, which is the opposite of what the native reversal does. What stays untouched is
     * everything about billing and lifetime: the payer, the price and the flight are the original shooter's.</p>
     */
    private boolean deflectorAllows(BreezeDeflections.Reflection reflection, LivingEntity victim) {
        if (reflection == null || victim == null) return false;
        LivingEntity deflector = liveParticipant(reflection.deflectorId());
        if (deflector == null || victim == deflector) return false;
        if (victim.level() != level || !victim.isAlive() || victim.isRemoved()) return false;
        if (!holdsParticipant(victim)) return false;
        if (!opposed(deflector, victim)) return false;
        return !allied(deflector, victim);
    }

    /**
     * Whether that exact body is a breeze this encounter really controls right now.
     *
     * <p>Identity, roster entry and an installed routing handler are all required, so only a body this encounter
     * adopted and drives can ever answer a reversed shot with its own native deflection.</p>
     */
    private boolean isControlledBreezeOfThisEncounter(LivingEntity body) {
        if (body == null || !(body instanceof net.minecraft.world.entity.monster.breeze.Breeze breeze)) return false;
        EnemyState state = enemies.get(breeze.getUUID());
        if (state == null || state.mob != breeze) return false;
        if (!body.level().equals(level) || !body.isAlive() || body.isRemoved()) return false;
        return breezes.controls(breeze.getUUID());
    }

    /** Whether that exact body is one of this encounter's participants right now. */
    private boolean holdsParticipant(LivingEntity body) {
        if (body instanceof ServerPlayer player) {
            PlayerMember member = members.get(player.getUUID());
            return member != null && member.entity == player;
        }
        EnemyState state = enemies.get(body.getUUID());
        return state != null && state.mob == body;
    }

    /**
     * Whether that exact body may be struck by one of this encounter's marked shots, before any native side effect.
     *
     * <p>One rule for every marked kind, so a bullet, a wind charge, a fireball and a trident can never disagree
     * about who is a legal recipient. Two shapes are answered:</p>
     *
     * <ul>
     *   <li>an <b>unreflected</b> shot keeps its original rule bit for bit: the locked target and nothing else, and
     *       only while it is a live participant opposed to the shooter;</li>
     *   <li>a <b>really reversed</b> shot answers to the deflector's own live relations instead - see
     *       {@link #deflectorAllows} - because the reversal deliberately replaced the side the shot was fired
     *       for.</li>
     * </ul>
     *
     * <p>Everything else fails closed: an owner or target that left, a foreign body, a bystander, an ally.</p>
     */
    private boolean markedImpactAllowed(net.minecraft.world.entity.projectile.Projectile shot,
                                        LivingEntity actor,
                                        @javax.annotation.Nullable LivingEntity target,
                                        Entity victim) {
        if (finished || ending || actor == null || victim == null) return false;
        if (!(victim instanceof LivingEntity body)) return false;
        if (body == actor) return false;
        if (body.level() != level || !body.isAlive() || body.isRemoved()) return false;
        BreezeDeflections.Reflection reflection = reflectedAuthority(shot);
        if (reflection != null) return deflectorAllows(reflection, body);
        if (target == null || target.isRemoved() || !target.isAlive()) return false;
        if (body != target) return false;
        return opposed(actor, body) && !allied(actor, body);
    }

    /**
     * The encounter's own pre-impact answer for a projectile <em>this encounter fired</em>.
     *
     * <p>Scoped to its own kinds on purpose. A native shulker bullet curves and can meet anything on the way, and a
     * breeze wind charge damages the body it really strikes before it bursts, so both impacts are this encounter's
     * decision - but an arrow, a trident or a fireball belongs to its own per-kind guard, and the existing
     * retained-mark cancellation of a thrown trident must keep answering exactly as it did before this family
     * existed. A projectile this encounter never marked is therefore left completely alone.</p>
     *
     * <p>For a marked shot the ownership is proved, not assumed: the session, the actor and the target are the
     * ones the shot was fired with, and they must still be the same live participants. Anything else fails
     * <b>closed</b> - the event is cancelled and the shot leaves with the projectile - so an owner or target that
     * left the field can never make a still-flying shot hurt a bystander, a same-side unit or another encounter's
     * member. Cancelling here is what makes the refusal real: a discarded projectile would still finish this
     * tick's native hit, whose damage, enchantments and levitation happen before anything could look at it again.
     * </p>
     *
     * @return true when the impact was refused and the event cancelled
     */
    private boolean guardProjectileImpact(net.neoforged.neoforge.event.entity.ProjectileImpactEvent event) {
        if (finished || event.getProjectile().isRemoved()) return false;
        if (event.getProjectile() instanceof net.minecraft.world.entity.projectile.windcharge.BreezeWindCharge charge) {
            return guardWindChargeImpact(event, charge);
        }
        if (event.getProjectile() instanceof net.minecraft.world.entity.projectile.AbstractArrow arrow) {
            // A plain arrow has no per-kind guard of its own: the only relation authority this encounter has over
            // one is what a real reversal earned it, and refusing has to happen before the native hurt runs.
            return guardReflectedArrowImpact(event, arrow);
        }
        if (!(event.getProjectile() instanceof net.minecraft.world.entity.projectile.ShulkerBullet bullet)) {
            return false;
        }
        ShulkerBullets.Owner owner = ShulkerBullets.markOf(bullet);
        if (owner == null) return false;
        if (!(event.getRayTraceResult() instanceof net.minecraft.world.phys.EntityHitResult entityHit)) {
            // A later listener may cancel this block impact. Retain ownership until the projectile really
            // leaves or its tracked flight ends; a cancelled collision must never turn it into an unmarked shot.
            return false;
        }
        Entity victim = entityHit.getEntity();
        LivingEntity actor = liveParticipant(owner.actorId());
        LivingEntity target = liveParticipant(owner.targetId());
        boolean stillOurs = !ending && owner.sessionId().equals(session.sessionId())
                && actor != null && target != null && target.isAlive() && !target.isRemoved();
        if (!stillOurs) {
            refuseMarkedShot(event, bullet);
            return true;
        }
        if (markedImpactAllowed(bullet, actor, target, victim)) return false;
        refuseMarkedShot(event, bullet);
        return true;
    }

    /**
     * The same answer for the direct entity impact of one marked breeze wind charge.
     *
     * <p>The native charge hurts the body it strikes for {@code 1.0} and then runs its burst in place, and the
     * burst's own explosion does no entity damage at all - so the only way a protected body can be hurt by this
     * family is this one direct hit. It is therefore decided here, at the seam that runs before the damage event,
     * the post-attack enchantments and the burst: a body this encounter may not touch takes no direct damage, and
     * the charge is cancelled with its projectile instead of bursting at that body. A charge whose ownership no
     * longer holds - session, actor or target gone, or a replacement in the same seat - fails closed the same way,
     * so a still-flying charge can never become an unguarded one.</p>
     */
    private boolean guardWindChargeImpact(net.neoforged.neoforge.event.entity.ProjectileImpactEvent event,
                                          net.minecraft.world.entity.projectile.windcharge.BreezeWindCharge charge) {
        BreezeWindCharges.Owner owner = BreezeWindCharges.markOf(charge);
        if (owner == null) return false;
        if (!(event.getRayTraceResult() instanceof net.minecraft.world.phys.EntityHitResult entityHit)) {
            // A block impact is vanilla's own burst and is answered by the burst scope, not here.
            return false;
        }
        Entity victim = entityHit.getEntity();
        LivingEntity actor = liveParticipant(owner.actorId());
        LivingEntity target = liveParticipant(owner.targetId());
        boolean stillOurs = !ending && owner.sessionId().equals(session.sessionId()) && actor != null;
        if (stillOurs && markedImpactAllowed(charge, actor, target, victim)) return false;
        BreezeWindCharges.forget(charge);
        event.setCanceled(true);
        charge.discard();
        return true;
    }

    /**
     * The same answer for a shot this encounter fired that a controlled breeze really reversed.
     *
     * <p>An ordinary arrow is the one ranged kind with no per-kind collision rule of its own, so before this
     * family existed nothing could refuse it. Once a controlled breeze really turns one around, its recipients are
     * the deflector's own relations - and a body outside that set must be refused before the native hurt, the
     * arrow's own damage and its pickup state. Refusing here cancels the impact and removes the arrow, exactly like
     * every other refused marked shot; an arrow this encounter never reversed has no record and is untouched.</p>
     */
    private boolean guardReflectedArrowImpact(net.neoforged.neoforge.event.entity.ProjectileImpactEvent event,
                                              net.minecraft.world.entity.projectile.AbstractArrow arrow) {
        BreezeDeflections.Reflection reflection = reflectedAuthority(arrow);
        if (reflection == null) return false;
        if (!(event.getRayTraceResult() instanceof net.minecraft.world.phys.EntityHitResult entityHit)) {
            // A block impact is the arrow's own business; only a body can be a refused recipient.
            return false;
        }
        Entity victim = entityHit.getEntity();
        if (victim instanceof LivingEntity body) {
            if (deflectorAllows(reflection, body)) return false;
            // A controlled breeze of this same encounter is never a recipient: vanilla answers that impact with its
            // own passive deflection instead of a hit, and a second controlled body of this encounter turning the
            // shot around is exactly how a reversed arrow earns its new authority. The exception is deliberately
            // narrowed to that case - a body of this encounter that this encounter really controls - and never to
            // "anything whose deflection() is not NONE", so a wild or foreign breeze can neither borrow nor eat an
            // impact permission this encounter granted.
            if (isControlledBreezeOfThisEncounter(body)) return false;
        }
        com.tactical.neoforge.Tactical.LOGGER.info("[Tactical] breeze reflected arrow refused victim={} kind={} "
                        + "deflection={} session={} deflector={}", victim,
                victim.getType(), victim instanceof LivingEntity deflectCheck
                        ? deflectCheck.deflection(arrow) : "notLiving",
                reflection.sessionId(), reflection.deflectorId());
        BreezeDeflections.forget(arrow);
        event.setCanceled(true);
        arrow.discard();
        return true;
    }

    /** A shot whose ownership no longer holds is cancelled together with its projectile. */
    private void refuseMarkedShot(net.neoforged.neoforge.event.entity.ProjectileImpactEvent event,
                                  net.minecraft.world.entity.projectile.ShulkerBullet bullet) {
        ShulkerBullets.forget(bullet);
        event.setCanceled(true);
        bullet.discard();
    }

    /** The exact participant behind that id, or {@code null} when it is gone or replaced. */
    @javax.annotation.Nullable
    private LivingEntity liveParticipant(UUID id) {
        if (id == null) return null;
        for (PlayerMember member : members.values()) {
            if (member.id().equals(id) && member.entity.isAlive() && !member.entity.isRemoved()) {
                return member.entity;
            }
        }
        EnemyState state = enemies.get(id);
        if (state == null || !state.mob.isAlive() || state.mob.isRemoved()) return null;
        return state.mob;
    }

    /**
     * The controller's seat: this encounter's identity, AP, roster, battlefield and journal, and nothing else.
     *
     * <p>Every answer is read from the live encounter, so a stale shell can neither act for a finished battle nor
     * charge a unit this encounter no longer holds.</p>
     */
    private final class ShulkerSeat implements ShulkerController.Seat {

        @Override public ServerLevel level() { return level; }

        @Override public long tick() { return ticks; }

        @Override public UUID sessionId() { return session.sessionId(); }

        @Override public boolean live() { return !finished && !ending; }

        @Override public boolean insideZone(GridPos cell) { return cell != null && zone.contains(cell); }

        @Override public boolean cellFree(GridPos cell, UUID bodyId) { return !occupiedByOthers(cell, bodyId); }

        @Override public boolean isParticipant(Entity entity) { return ServerBattle.this.isParticipant(entity); }

        @Override public boolean opposed(LivingEntity a, LivingEntity b) { return ServerBattle.this.opposed(a, b); }

        @Override public boolean allied(LivingEntity a, LivingEntity b) { return ServerBattle.this.allied(a, b); }

        @Override public boolean actorTurn(LivingEntity unit) { return isActorTurn(unit); }

        @Override public boolean encounterBusy() { return isBusy(); }

        @Override public boolean heldByMotion(UUID id) { return motionOwns(id); }

        @Override public int bulletBase() {
            return intConfig(TacticalConfig.INSTANCE.shulkerBulletApCost, MotionRules.SHULKER_BULLET_COST);
        }

        @Override public int teleportBase() {
            return intConfig(TacticalConfig.INSTANCE.shulkerTeleportApCost, MotionRules.SHULKER_TELEPORT_COST);
        }

        @Override public int surcharge(int base, int paidActions) { return quote(base, paidActions); }

        @Override public LivingEntity opponent(Mob actor) {
            EnemyState state = actor == null ? null : enemies.get(actor.getUUID());
            return state == null || state.mob != actor ? null : actionOpponent(state);
        }

        @Override public GridPos cellOf(LivingEntity entity) { return entity == null ? null : participantCell(entity); }

        @Override public void faceTowards(Mob actor, GridPos cell) { faceDirection(actor, cell); }

        @Override public ShulkerController.Unit unit(Mob mob) {
            EnemyState state = mob == null ? null : enemies.get(mob.getUUID());
            return state == null || state.mob != mob ? null : state;
        }

        @Override public List<ShulkerController.Unit> units() {
            return List.copyOf(enemies.values());
        }

        @Override public void journal(String channel, Component text) { journal.record(channel, text); }

        @Override public void stateChanged() { sendState(); }

        /**
         * Hand one native-born child to the ordinary admission transaction.
         *
         * <p>The child exists because vanilla decided it: its own roll, its own origin and its own colour. This
         * method never creates, re-rolls, moves or deletes one. It goes through the same gate any newcomer does -
         * side, capacity, claim, a six-face attachment, a queue entry and a fresh resource set - and a child the
         * roster cannot take stays in the world, alive, where the existing isolation rule already handles a
         * cap-refused hostile.</p>
         */
        @Override public boolean admitChild(ShulkerController.Unit parent, Shulker child) {
            if (child == null || parent == null || !ShulkerController.isActor(child)) return false;
            if (child.level() != level || !child.isAlive() || child.isRemoved()) return false;
            if (enemies.containsKey(child.getUUID())) return false;
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_SHULKER_SPLIT,
                    BattleText.name(parent.mob())));
            if (parent.side() == BattleSide.PLAYER) {
                // A friendly shell's child joins the friendly side through the one friendly admission path, which
                // already applies the friendly cap, the queue entry and its own rollback.
                boolean added = addFriendly(child, false);
                if (!added) refuseNativeChild(child);
                return added;
            }
            if (hostileCount() >= participantCap) {
                refuseNativeChild(child);
                return false;
            }
            java.util.Optional<Vec3> safe = shulkerDeployment(child, this::cellOccupied);
            if (safe.isEmpty()) {
                refuseNativeChild(child);
                return false;
            }
            Vec3 position = safe.get();
            GridPos cell = new GridPos(Mth.floor(position.x), Mth.floor(position.y), Mth.floor(position.z));
            EnemyState admitted;
            try {
                admitted = admit(child, cell, position, BattleSide.HOSTILE);
            } catch (RuntimeException failure) {
                Tactical.LOGGER.error("[Tactical] shulker child admission failed for {}", child.getUUID(), failure);
                refuseNativeChild(child);
                return false;
            }
            if (admitted == null) {
                refuseNativeChild(child);
                return false;
            }
            queue.add(child.getUUID().toString(), TacticalAttributes.chargeRate(child, admitted.initiative));
            refreshTacticalAttributes();
            sendState();
            return true;
        }

        @Override public int fireBullet(Mob actor, LivingEntity target,
                                        java.util.function.Consumer<Entity> joined) {
            java.util.function.Consumer<net.minecraft.world.entity.projectile.Projectile> report =
                    joined == null ? null : joined::accept;
            return projectiles.capture(actor, null, () -> level.addFreshEntity(
                            new net.minecraft.world.entity.projectile.ShulkerBullet(level, actor, target,
                                    ShulkerNative.attachFace((Shulker) actor).getAxis())),
                    MotionRules.SHULKER_BULLET_FLIGHT_TICKS, report);
        }

        /**
         * Adopt one displacement vanilla already wrote, through the shared validated handoff.
         *
         * <p>The encounter is the only mover: the segment is proved and clipped in the shared driver, the
         * authoritative cell is updated in the same call, and the caller therefore skips vanilla's own
         * {@code move}.</p>
         */
        @Override public boolean adoptPush(LivingEntity body, Vec3 displacement, UUID pusher) {
            return motion.applyImpulse(body, body instanceof ServerPlayer, displacement, pusher);
        }

        @Override public void releaseUnit(ShulkerController.Unit unit, String journalKey) {
            if (unit instanceof EnemyState state) releaseShulkerUnit(state, journalKey);
        }

        /**
         * Adopt the real point one successful native relocation landed on.
         *
         * <p>A relocation is a new authority over this exact body, so the older levitation hold is retired before
         * the accepted feet are kept: a hold anchored where the body used to float would otherwise drag it back on
         * its next motion tick and leave the new authoritative cell describing a body that is not there. Only the
         * motion lease is dropped - the native effect, its own clock, the health and the AP are untouched, and this
         * body's next own turn rises from the place it really has now.</p>
         */
        @Override public void landed(ShulkerController.Unit unit, ShulkerAttachment node) {
            if (!(unit instanceof EnemyState state) || node == null) return;
            motion.release(state.mob.getUUID());
            state.cell = node.cell();
            state.airOffset = state.mob.position().subtract(centerOf(node.cell()));
            retainFeet(state.mob.getUUID(), state.mob.position());
        }

        /** Occupancy for one block position, in the shape the deployment search asks for. */
        private boolean cellOccupied(BlockPos pos) {
            return occupied(new GridPos(pos.getX(), pos.getY(), pos.getZ()));
        }
    }

    /**
     * The breeze controller's seat: this encounter's identity, AP, roster, battlefield and journal, plus the exact
     * native entity writes that family's presentation needs and nothing else.
     *
     * <p>Every answer is read from the live encounter, so a stale breeze can neither act for a finished battle nor
     * charge a unit this encounter no longer holds. The native writes are the smallest set the family really uses:
     * one pose, one friction flag, one body-rotation write, four native sounds and the native spawn of the charge.
     * </p>
     */
    private final class BreezeSeat implements BreezeController.Seat {

        @Override public ServerLevel level() { return level; }

        @Override public long tick() { return ticks; }

        @Override public UUID sessionId() { return session.sessionId(); }

        @Override public boolean live() { return !finished && !ending; }

        @Override public boolean insideZone(GridPos cell) { return cell != null && zone.contains(cell); }

        @Override public boolean cellFree(GridPos cell, UUID bodyId) { return !occupiedByOthers(cell, bodyId); }

        @Override public boolean standable(GridPos cell) { return standableCell(cell); }

        @Override public boolean isParticipant(Entity entity) { return ServerBattle.this.isParticipant(entity); }

        @Override public boolean opposed(LivingEntity a, LivingEntity b) { return ServerBattle.this.opposed(a, b); }

        @Override public boolean allied(LivingEntity a, LivingEntity b) { return ServerBattle.this.allied(a, b); }

        @Override public boolean actorTurn(LivingEntity unit) { return isActorTurn(unit); }

        @Override public boolean encounterBusy() { return isBusy(); }

        @Override public boolean heldByMotion(UUID id) { return motionOwns(id); }

        @Override public int windChargeBase() {
            return intConfig(TacticalConfig.INSTANCE.breezeWindChargeApCost, BreezeRules.WIND_CHARGE_COST);
        }

        @Override public int jumpBase() {
            return intConfig(TacticalConfig.INSTANCE.breezeJumpApCost, BreezeRules.JUMP_COST);
        }

        @Override public int surcharge(int base, int paidActions) { return quote(base, paidActions); }

        @Override public int moveEdgeCost(BreezeController.Unit unit) {
            return unit instanceof EnemyState state ? state.moveCost : 0;
        }

        @Override public LivingEntity opponent(Mob actor) {
            EnemyState state = actor == null ? null : enemies.get(actor.getUUID());
            return state == null || state.mob != actor ? null : actionOpponent(state);
        }

        @Override public GridPos cellOf(LivingEntity entity) { return entity == null ? null : participantCell(entity); }

        @Override public void faceTowards(Mob actor, GridPos cell) { faceDirection(actor, cell); }

        @Override public void aimAt(Mob actor, LivingEntity target) {
            if (target == null) return;
            actor.lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor.EYES, target.position());
        }

        @Override public boolean facingTarget(Mob actor, LivingEntity target) {
            if (!(actor instanceof net.minecraft.world.entity.monster.breeze.Breeze breeze) || target == null) {
                return false;
            }
            // The native test, asked with the body's real view vector and the real direction to the target.
            Vec3 view = breeze.getViewVector(1.0F);
            Vec3 toTarget = target.position().subtract(breeze.position());
            return BreezeRules.isFacingTarget(view.x, view.y, view.z, toTarget.x, toTarget.y, toTarget.z);
        }

        /**
         * Fire exactly one native wind charge.
         *
         * <p>The entity, its native origin, its native {@code 0.7} speed and the difficulty's own spread are all
         * vanilla's: this method calls the same constructor and the same {@code shoot} the native behaviour calls,
         * and only observes what the world really registered.</p>
         */
        @Override public int fireWindCharge(Mob actor, LivingEntity target,
                                            java.util.function.Consumer<Entity> joined) {
            if (!(actor instanceof net.minecraft.world.entity.monster.breeze.Breeze breeze) || target == null) {
                return 0;
            }
            double dx = target.getX() - breeze.getX();
            double dy = target.getY(target.isPassenger() ? 0.8 : 0.3) - breeze.getY(0.5);
            double dz = target.getZ() - breeze.getZ();
            float spread = BreezeRules.shotSpread(level.getDifficulty().getId());
            java.util.function.Consumer<net.minecraft.world.entity.projectile.Projectile> report =
                    joined == null ? null : joined::accept;
            return projectiles.capture(actor, null, () -> {
                net.minecraft.world.entity.projectile.windcharge.BreezeWindCharge charge =
                        new net.minecraft.world.entity.projectile.windcharge.BreezeWindCharge(breeze, level);
                charge.shoot(dx, dy, dz, BreezeRules.SHOT_SPEED, spread);
                level.addFreshEntity(charge);
            }, BreezeRules.WIND_CHARGE_FLIGHT_TICKS, report);
        }

        /**
         * The gate every per-projectile authority of this family is granted behind.
         *
         * <p>Read from the encounter's one real-flight tracker, so only a shot this encounter really fired and still
         * tracks can earn a deflection record. Nothing about a wild breeze's shot or another encounter's flight is
         * visible here.</p>
         */
        @Override public boolean recognizedFlight(
                net.minecraft.world.entity.projectile.Projectile projectile) {
            return projectiles.tracks(projectile);
        }

        @Override public void playInhaleSound(Mob actor) {            actor.playSound(net.minecraft.sounds.SoundEvents.BREEZE_INHALE, 1.0F, 1.0F);
        }

        @Override public void playJumpChargeSound(Mob actor) {
            level.playSound(null, actor, net.minecraft.sounds.SoundEvents.BREEZE_CHARGE,
                    net.minecraft.sounds.SoundSource.HOSTILE, 1.0F, 1.0F);
        }

        @Override public void playShotSound(Mob actor) {
            actor.playSound(net.minecraft.sounds.SoundEvents.BREEZE_SHOOT, 1.5F, 1.0F);
        }

        @Override public void playJumpSound(Mob actor) {
            actor.playSound(net.minecraft.sounds.SoundEvents.BREEZE_JUMP, 1.0F, 1.0F);
        }

        @Override public void playLandSound(Mob actor) {
            actor.playSound(net.minecraft.sounds.SoundEvents.BREEZE_LAND, 1.0F, 1.0F);
        }

        @Override public void pose(Mob actor, Pose pose) {
            if (pose != null && actor.getPose() != pose) actor.setPose(pose);
        }

        @Override public void discardFriction(Mob actor, boolean discard) {
            if (actor.shouldDiscardFriction() != discard) actor.setDiscardFriction(discard);
        }

        @Override public void faceBodyRotation(Mob actor) {
            actor.setYRot(actor.yBodyRot);
        }

        @Override public Pose poseOf(Mob actor) {
            return actor.getPose();
        }

        @Override public BreezeController.Unit unit(Mob mob) {
            EnemyState state = mob == null ? null : enemies.get(mob.getUUID());
            return state == null || state.mob != mob ? null : state;
        }

        @Override public List<BreezeController.Unit> units() {
            return List.copyOf(enemies.values());
        }

        @Override public void journal(String channel, Component text) { journal.record(channel, text); }

        @Override public void stateChanged() { sendState(); }

        @Override public void landed(BreezeController.Unit unit, GridPos cell, Vec3 feet) {
            if (!(unit instanceof EnemyState state) || cell == null) return;
            state.cell = cell;
            Vec3 real = feet == null ? state.mob.position() : feet;
            state.airOffset = real.subtract(centerOf(cell));
            retainFeet(state.mob.getUUID(), real);
        }

        @Override public void releaseUnit(BreezeController.Unit unit, String journalKey) {
            if (unit instanceof EnemyState state) releaseBreezeUnit(state, journalKey);
        }

        @Override public int difficultyId() { return level.getDifficulty().getId(); }
    }

    /**
     * Leave the encounter by name: the body stays in the world at its real position, this encounter gives back
     * every borrowed pose and flag and forgets it.
     *
     * <p>Only used when a breeze has nothing legal left to do at all. The unit is not deleted, not healed and not
     * teleported, and the encounter is never left busy on a body that cannot act.</p>
     */
    private void releaseBreezeUnit(EnemyState state, String reasonKey) {
        if (state == null || state.mob == null) return;
        Mob body = state.mob;
        boolean wasCurrent = body.getUUID().toString().equals(queue.current());
        journal.record("enemy", BattleText.translatable(reasonKey, BattleText.name(body)));
        enemies.remove(body.getUUID());
        queue.remove(body.getUUID().toString());
        terrainFall.end(body.getUUID());
        BattleEffects.forget(body);
        motion.release(body.getUUID());
        releaseBreezeState(state);
        ai.remove(body);
        BattleManager.releaseActor(this, body.getUUID());
        body.setNoAi(state.originalNoAi);
        ((com.tactical.neoforge.mixin.BattleMobPersistenceAccess) body)
                .tactical$persistenceRequired(state.originalPersistenceRequired);
        body.setTarget(null);
        if (!finished) {
            sendState();
            if (wasCurrent && (phase == BattlePhase.ENEMY_TURN || phase == BattlePhase.COMPANION_TURN)) {
                advanceTurn();
            }
        }
    }

    /** One native-born child this encounter cannot take keeps its own vanilla life in the world. */
    private void refuseNativeChild(Shulker child) {
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_SHULKER_SPLIT_REFUSED,
                BattleText.name(child)));
        // The existing isolation rule owns a native child this encounter cannot take: it is never deleted here,
        // never re-timed and never rostered, and it is released by the encounter-end rule like any held child.
        handOffSplitChild(child, BattleSide.HOSTILE);
        sendState();
    }

    /**
     * Leave the encounter by name: the body stays in the world at its real position, this encounter gives back
     * every borrowed flag and forgets it.
     *
     * <p>Only used when a shell has no legal attachment left at all. The unit is not deleted, not healed and not
     * teleported, and the encounter is never left busy on a body that cannot act.</p>
     */
    private void releaseShulkerUnit(EnemyState state, String reasonKey) {
        if (state == null || state.mob == null) return;
        Mob body = state.mob;
        boolean wasCurrent = body.getUUID().toString().equals(queue.current());
        if (DeveloperTrace.enabled()) {
            // Development trace: which shell left the encounter, from where, and why. A release is a named
            // outcome, so it must be answerable in a log rather than inferred from a missing unit.
            Tactical.LOGGER.info("[Tactical] dev-trace shulker released session={} tick={} uuid={} reason={} at={}",
                    session.sessionId(), ticks, body.getUUID(), reasonKey, body.position());
        }
        journal.record("enemy", BattleText.translatable(reasonKey, BattleText.name(body)));
        enemies.remove(body.getUUID());
        queue.remove(body.getUUID().toString());
        terrainFall.end(body.getUUID());
        BattleEffects.forget(body);
        motion.release(body.getUUID());
        releaseShulkerState(state);
        ai.remove(body);
        BattleManager.releaseActor(this, body.getUUID());
        body.setNoAi(state.originalNoAi);
        ((com.tactical.neoforge.mixin.BattleMobPersistenceAccess) body)
                .tactical$persistenceRequired(state.originalPersistenceRequired);
        body.setTarget(null);
        if (!finished) {
            sendState();
            if (wasCurrent && (phase == BattlePhase.ENEMY_TURN || phase == BattlePhase.COMPANION_TURN)) {
                advanceTurn();
            }
        }
    }

    /** The six-face deployment answer for one shell, inside this encounter's live battlefield. */
    private java.util.Optional<Vec3> shulkerDeployment(Shulker shell,
                                                       java.util.function.Predicate<BlockPos> occupied) {
        return ShulkerPlacement.find(level, shell,
                cell -> occupied.test(new BlockPos(cell.x(), cell.y(), cell.z())),
                cell -> zone.contains(cell), zone::contains);
    }

    /**
     * Take this exact spider's real surface into this encounter's own state.
     *
     * <p>Installed after the admission transaction committed, like the enderman handler: from here the pose the
     * vanilla tick asks for is the encounter's, so a wall position is neither overridden back to "not climbing"
     * nor allowed to start climbing on somebody else's turn. The node is resolved from where the body really
     * stands after deployment - never from a guess - and a failed admission clears it again.</p>
     */
    private void installSpiderState(EnemyState state) {
        if (state == null || state.mob == null) return;
        // Exact type, not riding anything and carrying no rider: those individuals keep vanilla behaviour, and
        // this encounter neither detaches a rider nor shares another owner's mount to make its own turn easier.
        if (!SpiderSurface.controllable(state.mob)) return;
        if (!(state.mob instanceof Spider spider)) return;
        SpiderSurface.Node start = SpiderSurface.nodeAt(level, spider, state.cell, spider.position());
        if (start == null) return;
        SpiderTraversal walk = new SpiderTraversal(start);
        walk.heldValid(SpiderSurface.isLegal(level, spider, start));
        state.spider = walk;
        ((TacticalSpiderAccess) spider).tactical$setPoseHandler(new SpiderHandler(state));
    }

    /**
     * Give a spider back to its own vanilla tick and drop every surface transient.
     *
     * <p>Idempotent, and it never moves, heals or re-positions the unit: a normal exit keeps the real final
     * position, and only the borrowed pose seam is given back. A unit this encounter never took has nothing to
     * give back, so another encounter's seam is never cleared by this path. The climbing bit is left false so a
     * released spider starts from vanilla's own answer at its next tick instead of this encounter's last one.</p>
     */
    private void releaseSpiderState(EnemyState state) {
        if (state == null) return;
        SpiderTraversal walk = state.spider;
        state.spider = null;
        // A leap and its proposal belong to the controlled body: releasing the surface drops both, so a released
        // spider is a plain vanilla one with no arc, no quota and no cached landing left behind.
        state.leap = null;
        state.spiderLeapsUsed = 0;
        state.leapProposal = null;
        state.leapProposalDone = false;
        if (walk == null) return;
        if (state.mob instanceof Spider spider) {
            ((TacticalSpiderAccess) spider).tactical$setPoseHandler(null);
            spider.setClimbing(false);
        }
    }

    /**
     * The mixin-facing view of one controlled spider.
     *
     * <p>Everything it answers is read from this encounter's live state: the exact entity, the roster entry, a
     * live encounter and a surface it can still prove. A stale handler can therefore neither pin a released
     * unit, nor hold a body the fall rule has taken, nor declare a wall pose for a body standing on a floor.</p>
     */
    private final class SpiderHandler implements SpiderPoseHandler {
        private final EnemyState state;

        private SpiderHandler(EnemyState state) {
            this.state = state;
        }

        /** The live traversal for that exact body, or null when this encounter does not own it any more. */
        private SpiderTraversal live(Spider spider) {
            if (spider == null || finished || state.mob != spider) return null;
            if (state.spider == null || enemies.get(spider.getUUID()) != state) return null;
            if (spider.isRemoved() || !spider.isAlive() || spider.level() != level) return null;
            // A forced fall owns the body: the encounter must not pin it back into the air.
            if (terrainFall.unit(spider.getUUID()) != null) return null;
            return state.spider;
        }

        @Override
        public boolean tactical$controls(Spider spider) {
            SpiderTraversal walk = live(spider);
            return walk != null && walk.controls();
        }

        @Override
        public Vec3 tactical$pinFeet(Spider spider) {
            SpiderTraversal walk = live(spider);
            return walk == null ? null : walk.pinFeet();
        }

        @Override
        public boolean tactical$wallPose(Spider spider) {
            SpiderTraversal walk = live(spider);
            return walk != null && walk.onWall() && walk.heldValid();
        }
    }

    // ------------------------------------------------------------------
    // slimes and magma cubes: real body, one hop per edge, native contact
    // ------------------------------------------------------------------

    /**
     * Install this family's movement seam on admission, from where the body really stands.
     *
     * <p>Exact types, not riding anything and carrying no rider: those individuals keep vanilla behaviour, and
     * this encounter neither detaches a rider nor shares another owner's mount to make its own turn easier. A
     * body whose own cell does not hold a legal node is not taken at all, so a mis-placed unit simply keeps the
     * plain rules instead of being animated onto a position it could never stand on.</p>
     */
    private void installSlimeState(EnemyState state) {
        if (state == null || state.mob == null) return;
        if (!SlimeGround.controllable(state.mob)) return;
        if (!(state.mob instanceof Slime slime)) return;
        // The position admission really gave this body, not the centre of its cell: a wide body may only fit
        // off centre, and adopting the centre would be an unswept move no frame of this encounter proved.
        SlimeGround.Node start = SlimeGround.heldNode(level, slime).orElse(null);
        if (start == null) return;
        state.slime = start;
        state.cell = start.cell();
        // A body this encounter installs on a real, legal ground node is standing on the ground at that very
        // moment: the adoption does not move it, so the native contact flag has to say so instead of waiting for
        // the next hop to correct it. Only the flag is written here - size, health, position, AP and the native
        // tick are untouched, no AI is opened and no frame is invented.
        slime.setOnGround(true);
        ((TacticalSlimeAccess) slime).tactical$setPoseHandler(new SlimeHandler(state));
    }

    /**
     * Give a slime back to its own vanilla tick and drop every transient of this family.
     *
     * <p>Idempotent, and it never moves, heals or re-positions the unit: a normal exit keeps the real final
     * position and only the borrowed pose seam is given back. A unit this encounter never took has nothing to
     * give back, so another encounter's seam is never cleared by this path.</p>
     */
    private void releaseSlimeState(EnemyState state) {
        if (state == null) return;
        SlimeGround.Node node = state.slime;
        state.slime = null;
        state.hop = null;
        state.slimeRoute = null;
        state.slimeRouteDone = false;
        if (node == null) return;
        if (state.mob instanceof Slime slime) ((TacticalSlimeAccess) slime).tactical$setPoseHandler(null);
    }

    /**
     * The mixin-facing view of one controlled slime.
     *
     * <p>Everything it answers is read from this encounter's live state: the exact entity, the roster entry, a
     * live encounter and a node it can still prove. A stale handler can therefore neither pin a released unit
     * nor hold a body the fall rule has taken.</p>
     */
    private final class SlimeHandler implements SlimePoseHandler {
        private final EnemyState state;

        private SlimeHandler(EnemyState state) {
            this.state = state;
        }

        /**
         * Whether this encounter really owns that exact body's displacement right now.
         *
         * <p>Owning the body and holding a proven ground node are two different facts. A body this encounter
         * holds stays owned while it stands on a node, while one of its edges animates, and while a forced
         * descent carries it - the node is what the controller can prove about it, not a condition for keeping
         * control. Only a real hand-back ends ownership: the unit left this encounter, died, was removed, or
         * moved to another dimension.</p>
         */
        private boolean owns(Slime slime) {
            if (slime == null || finished || state.mob != slime) return false;
            if (enemies.get(slime.getUUID()) != state) return false;
            if (slime.isRemoved() || !slime.isAlive() || slime.level() != level) return false;
            return true;
        }

        @Override
        public boolean tactical$controls(Slime slime) {
            return owns(slime);
        }

        @Override
        public Vec3 tactical$pinFeet(Slime slime) {
            if (!owns(slime)) return null;
            // An edge in flight and a forced descent both own the position themselves: the pin is the real
            // sample the controller last applied, never the node it took off from, and never a cell centre.
            // Letting native gravity integrate beside either of them would be a second motion on one tick.
            if (state.hop != null) return slime.position();
            if (terrainFall.unit(slime.getUUID()) != null) return slime.position();
            SlimeGround.Node node = state.slime;
            if (node == null) return slime.position();
            // The held node is the pin only while the body really is on it. A different X/Z, or any real height
            // above it, is not that node: pinning the stale point would be an unswept move in front of native
            // travel, so the real sample is pinned and the fall rule takes the body from there.
            if (slime.position().distanceToSqr(node.feet()) > 1.0E-8D) return slime.position();
            return node.feet();
        }
    }

    /**
     * The one commit point for this family: the real water position the body was admitted on, plus the motion
     * seam its own tick answers. From here until release, this encounter owns that body's displacement.
     *
     * <p>Nothing is moved, healed or resized here: admission already put the body on the position it proved, so
     * the node this takes is the position the body really has, fractional feet included. A body whose admitted
     * position is not a legal water position has no node at all - it is then the fall rule's unit, not a body this
     * encounter pretends to hold.</p>
     */
    private void installGuardianState(EnemyState state) {
        if (state == null || !GuardianMovement.supports(state.mob)) return;
        if (!(state.mob instanceof net.minecraft.world.entity.monster.Guardian guardian)) return;
        ((TacticalGuardianAccess) guardian).tactical$setMotionHandler(new GuardianHandler(state));
        // A body that vanilla was already mid-charge with is taken out of that old attack here: the goal is ended
        // through its own native stop and the synched attack target is cleared, so nothing from before this encounter
        // keeps drawing a beam on somebody else's turn. Nothing is charged for the old charge.
        GuardianNativePose.clearOldAttack(guardian);
        GuardianMotion.moving(guardian, false);
        GuardianMovement.Node node = GuardianMovement.heldNode(level, guardian).orElse(null);
        state.guardian = node;
        if (node != null) state.cell = node.cell();
    }

    /**
     * Give a guardian back to its own vanilla tick and drop every transient of this family.
     *
     * <p>Idempotent, and it never moves, heals or re-positions the unit: a normal exit keeps the real final
     * position and only the borrowed motion seam is given back, with the native swimming bit cleared so a
     * released body is not left animating a swim it is not doing. A unit this encounter never took has nothing to
     * give back, so another encounter's seam is never cleared by this path.</p>
     */
    private void releaseGuardianState(EnemyState state) {
        if (state == null) return;
        // A beam belongs to this encounter's control: releasing the unit ends it first, while the roster entry still
        // exists, so the native goal is stopped and its synched attack target cleared before the seam goes away.
        dropGuardianBeamFor(state.mob);
        state.guardian = null;
        state.swim = null;
        state.guardianRoute = null;
        state.guardianRouteDone = false;
        if (!(state.mob instanceof net.minecraft.world.entity.monster.Guardian guardian)) return;
        GuardianMotion.moving(guardian, false);
        ((TacticalGuardianAccess) guardian).tactical$setMotionHandler(null);
    }

    /**
     * The mixin-facing view of one controlled guardian.
     *
     * <p>Everything it answers is read from this encounter's live state: the exact entity, the roster entry, a
     * live encounter and a body it can still prove. A stale handler can therefore neither hold a released unit nor
     * keep the native water travel switched off for a body the fall rule has taken.</p>
     */
    private final class GuardianHandler implements GuardianMotionHandler {
        private final EnemyState state;

        private GuardianHandler(EnemyState state) {
            this.state = state;
        }

        @Override
        public boolean tactical$controls(net.minecraft.world.entity.monster.Guardian guardian) {
            if (guardian == null || finished || state.mob != guardian) return false;
            if (enemies.get(guardian.getUUID()) != state) return false;
            if (guardian.isRemoved() || !guardian.isAlive() || guardian.level() != level) return false;
            return true;
        }

        /**
         * Vanilla's spikes stay vanilla's, but only for somebody who may really touch this body.
         *
         * <p>A real opposed participant of this same encounter gets the native reaction unchanged - same gate, same
         * tags, same 2.0, same order before the main hit. A same-side unit, a bystander that never joined, a unit of
         * another encounter or anything outside this encounter gets nothing, so no such attacker can use the spikes
         * to deal damage, absorb it or move any of this encounter's resources.</p>
         */
        @Override
        public boolean tactical$allowsThorns(net.minecraft.world.entity.monster.Guardian guardian,
                                             LivingEntity attacker) {
            thornsAsked++;
            if (!tactical$controls(guardian)) return false;
            if (attacker == null || attacker == guardian) return false;
            if (!isParticipant(attacker)) return false;
            boolean allowed = opposed(guardian, attacker);
            if (allowed) thornsAllowed++;
            return allowed;
        }
    }

    /**
     * How many water edges this body can still pay for while keeping one beam affordable.
     *
     * <p>The reserved price is one base beam, because that is the main action a guardian's own turn is for: a
     * route that ate the whole pool would arrive with nothing to fire. Movement itself never touches the paid
     * counter, exactly like every other route in this encounter.</p>
     */
    private int guardianEdgeBudget(EnemyState state) {
        if (state == null || state.guardian == null) return 0;
        int move = Math.max(1, state.moveCost);
        // The reserve is the real quote this actor would be charged now, surcharge included, so a route can never
        // eat the pool its own beam needs.
        int reserve = guardianBeamCost(state);
        return Math.max(0, Math.min(GuardianMovement.MAX_SEARCH_NODES, (state.ap - reserve) / move));
    }

    /**
     * Whether this body could really fire its own native beam from that node.
     *
     * <p>Three separate facts, asked together because the movement exists only to make this true: the locked
     * opponent is a real, opposed, live participant of this encounter; the real eye at those feet has vanilla's own
     * line of sight to it, inside the current follow range and inside this battlefield; and the distance gate the
     * two exact types really have is satisfied - an ordinary guardian keeps vanilla's "strictly further than three
     * blocks" rule, while the elder guardian has no near gate at all. None of them is grid adjacency.</p>
     */
    private boolean guardianFiresFrom(EnemyState state, GuardianMovement.Node node) {
        if (state == null || node == null || !GuardianMovement.supports(state.mob)) return false;
        LivingEntity target = actionOpponent(state);
        if (target == null || !opposed(state.mob, target)) return false;
        if (target.level() != level || !target.isAlive() || target.isRemoved()) return false;
        if (!GuardianMovement.legal(level, state.mob, node)) return false;
        if (!zone.contains(node.cell())) return false;
        if (!GuardianMovement.lineOfSight(level, state.mob, node.feet(), target)) return false;
        double reach = attribute(state.mob, Attributes.FOLLOW_RANGE);
        if (reach <= 0.0D) return false;
        if (node.feet().distanceToSqr(target.position()) > reach * reach) return false;
        // Vanilla's own gate, and only for the ordinary guardian: an elder guardian fires from any distance.
        if (!GuardianMovement.elder(state.mob)
                && node.feet().distanceToSqr(target.position()) <= GuardianMovement.NATIVE_NEAR_GATE_SQR) return false;
        return true;
    }

    /**
     * How badly that node misses this type's own firing band; zero means the beam could really be fired from it.
     *
     * <p>The score is the band's own violation in whole blocks, not a distance to the target: an ordinary guardian
     * may only fire from strictly more than three blocks and within its follow range, and the elder guardian has no
     * near gate at all. Inside the band, a blocked native line of sight is one step worse than a clear one. The
     * bounded search uses exactly this number both for its goal and for deciding whether a prefix is progress, so a
     * body that is too close can never be "improved" by swimming closer.</p>
     */
    private int guardianFireScore(EnemyState state, GuardianMovement.Node node) {
        if (state == null || node == null || !GuardianMovement.supports(state.mob)) return Integer.MAX_VALUE;
        if (guardianFiresFrom(state, node)) return 0;
        LivingEntity target = actionOpponent(state);
        if (target == null || target.level() != level) return Integer.MAX_VALUE - 1;
        double distance = Math.sqrt(node.feet().distanceToSqr(target.position()));
        double reach = attribute(state.mob, Attributes.FOLLOW_RANGE);
        int outOfBand = 0;
        if (!GuardianMovement.elder(state.mob) && distance <= MIN_FIRE_DISTANCE) {
            outOfBand = Math.max(1, (int) Math.ceil(MIN_FIRE_DISTANCE - distance));
        } else if (reach > 0.0D && distance > reach) {
            outOfBand = Math.max(1, (int) Math.ceil(distance - reach));
        }
        boolean sight = GuardianMovement.lineOfSight(level, state.mob, node.feet(), target);
        return outOfBand * 2 + (sight ? 0 : 1);
    }

    /**
     * Every gate a water route has to pass, asked once against the live world.
     *
     * <p>A real water body for every node, a real provable sweep for every edge, the whole body inside the
     * battlefield and no cell another participant holds. A refused route charges nothing and is never swum
     * halfway.</p>
     */
    private boolean guardianRouteHolds(EnemyState state, List<GuardianMovement.Node> route) {
        if (state == null || state.guardian == null || route == null || route.isEmpty()) return false;
        if (route.size() > GuardianMovement.MAX_SEARCH_NODES) return false;
        if (!GuardianMovement.legal(level, state.mob, state.guardian)) return false;
        GuardianMovement.Node previous = state.guardian;
        for (GuardianMovement.Node node : route) {
            if (occupiedByOthers(state, node.cell()) || !zone.contains(node.cell())) return false;
            if (!GuardianMovement.legal(level, state.mob, node)) return false;
            if (!GuardianMovement.bodyInsideZone(state.mob, node, zone::contains)) return false;
            if (!GuardianMovement.adjacent(previous.cell(), node.cell())) return false;
            if (!GuardianMovement.canStep(level, state.mob, previous, node, zone::contains)) return false;
            previous = node;
        }
        return true;
    }

    /**
     * The one bounded water proposal of this own turn, resolved once and then only re-checked.
     *
     * <p>The bounded search is the expensive part, so planning, validation and the commit all read the same
     * immutable answer; a new own turn - or a new turn generation - resolves a fresh one. The goal is the firing
     * position itself, which is what makes the same search both close in and back away: a guardian that stands too
     * close is not closer to a legal firing cell, so its own distance gate pushes the answer out.</p>
     */
    private List<GuardianMovement.Node> guardianApproach(EnemyState state) {
        if (state == null || state.guardian == null || finished || ending) return List.of();
        if (!isActorTurn(state.mob) || isBusy()) {
            if (DeveloperTrace.enabled()) {
                // Development trace: why a water plan was not even searched for.
                Tactical.LOGGER.info("[Tactical] dev-trace guardian approach waiting session={} tick={} uuid={} "
                                + "actorTurn={} busy={} finished={} ending={}", session.sessionId(), ticks,
                        state.mob.getUUID(), isActorTurn(state.mob), isBusy(), finished, ending);
            }
            return List.of();
        }
        long epoch = turnEpoch();
        if (state.guardianRouteDone && state.guardianRouteEpoch == epoch
                && state.guardianRouteTurn == state.ownTurns) {
            return state.guardianRoute == null ? List.of() : state.guardianRoute;
        }
        state.guardianRouteDone = true;
        state.guardianRouteEpoch = epoch;
        state.guardianRouteTurn = state.ownTurns;
        LivingEntity target = actionOpponent(state);
        GridPos targetCell = participantCell(target);
        int budget = guardianEdgeBudget(state);
        GuardianMovement.Route route = targetCell == null || budget <= 0 ? null
                : GuardianMovement.swimTo(level, state.mob, state.guardian, targetCell, state.airOffset, budget,
                        cell -> occupiedByOthers(state, cell), zone::contains,
                        node -> guardianFiresFrom(state, node),
                        node -> guardianFireScore(state, node)).orElse(null);
        state.guardianRoute = route == null ? null : route.nodes();
        if (DeveloperTrace.enabled() && route == null) {
            // Development trace: a plan that found no legal firing position, and the budget it had to do it with.
            Tactical.LOGGER.info("[Tactical] dev-trace guardian no route session={} tick={} uuid={} here={} "
                            + "target={} budget={} fires={}", session.sessionId(), ticks, state.mob.getUUID(),
                    state.guardian.cell(), targetCell, budget, guardianFiresFrom(state, state.guardian));
        }
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace guardian approach session={} tick={} uuid={} here={} "
                            + "budget={} route={}", session.sessionId(), ticks, state.mob.getUUID(),
                    state.guardian.cell(), budget, state.guardianRoute);
        }
        return state.guardianRoute == null ? List.of() : state.guardianRoute;
    }

    // ------------------------------------------------------------------
    // guardian native beam: one real attack goal per own turn
    // ------------------------------------------------------------------

    /** Whether this encounter is currently driving a guardian's own native beam for the acting unit. */
    private boolean guardianBeamBusy() {
        return guardianBeam != null;
    }

    /**
     * Quoted price of one native beam this own turn, or 0 for a body whose real attack goal cannot be reached.
     *
     * <p>The base price is configuration; the surcharge is this actor's own count of successful paid actions, exactly
     * like every other main action. The same number is reserved by the water budget, validated by the session and
     * frozen into the running beam, so planning, admission and settlement can never disagree.</p>
     */
    private int guardianBeamCost(EnemyState state) {
        if (state == null || !GuardianMovement.supports(state.mob)) return 0;
        if (!(state.mob instanceof net.minecraft.world.entity.monster.Guardian guardian)) return 0;
        if (NativeBeamBridge.installedGoal(guardian) == null) return 0;
        return quote(intConfig(TacticalConfig.INSTANCE.guardianBeamApCost,
                com.tactical.core.combat.BattleRules.GUARDIAN_BEAM_COST), state.paidActions);
    }

    /**
     * Whether this body may really launch its one native beam right now.
     *
     * <p>Every gate at one moment: this exact family and a captured native goal, a held water node, the acting turn
     * with nothing in flight, no beam already running, an affordable frozen quote, a locked opposed opponent and
     * vanilla's own firing geometry from where the body stands. A refusal leaves the world exactly as it was.</p>
     */
    private boolean guardianBeamReady(EnemyState state) {
        if (state == null || state.guardian == null || guardianBeam != null || finished || ending) return false;
        if (!(state.mob instanceof net.minecraft.world.entity.monster.Guardian guardian)) return false;
        if (NativeBeamBridge.installedGoal(guardian) == null) return false;
        if (!isActorTurn(state.mob) || isBusy()) return false;
        int cost = guardianBeamCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        if (actionOpponent(state) == null) return false;
        return guardianFiresFrom(state, state.guardian);
    }

    /**
     * Launch that body's own native beam: point it at the locked opponent, start the goal vanilla installed, charge
     * nothing yet.
     *
     * <p>Nothing is invented here. The target is set through the native setter and re-read afterwards, because a
     * target change is an event and a listener may cancel it; the goal is the exact object captured from that body's
     * own constructor; the charge, the synched attack target, event {@code 21}, the two native hits and their order
     * are all vanilla's. A launch that could not keep its target gives back exactly the transients it borrowed - the
     * original target, the original synched attack target when there was one - and never writes a true flag false.</p>
     *
     * @return true when this own turn now owns a running native beam
     */
    private boolean startGuardianBeam(EnemyState state) {
        if (!guardianBeamReady(state)) return false;
        net.minecraft.world.entity.monster.Guardian guardian =
                (net.minecraft.world.entity.monster.Guardian) state.mob;
        LivingEntity target = actionOpponent(state);
        if (target == null) return false;
        int cost = guardianBeamCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        // Bound now and for the whole action: the goal object this launch drives is the one vanilla installed, and
        // every later tick proves it is still that same object in that same body.
        net.minecraft.world.entity.ai.goal.Goal goal = NativeBeamBridge.installedGoal(guardian);
        if (goal == null) return false;
        GuardianNativePose.Snapshot launchPose = GuardianNativePose.snapshot(guardian);
        boolean started;
        try {
            started = NativeBeamBridge.start(guardian, goal, target);
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] native guardian beam could not start for {}", guardian.getUUID(), failure);
            started = false;
        }
        if (!started) {
            // A refused launch gives back exactly the pose it touched: the saved raw attack-target id, the saved
            // moving bit and the goal's own charge counter. Nothing is guessed from the mob's target.
            GuardianNativePose.restore(guardian, launchPose);
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_NO_BEAM,
                    BattleText.name(state.mob)));
            sendState();
            return false;
        }
        guardianBeam = new GuardianBeam(state.mob.getUUID(), target.getUUID(), turnEpoch(), cost, ticks,
                guardian.getAttackDuration());
        beamBinding = new BeamBinding(guardian, goal, target);
        // A charging beam is a stationary body: the native swimming bit must not say otherwise, or the client
        // animates a swimmer while the server holds a charge, and the passive spikes would be suppressed by a gate
        // that is only about real displacement.
        GuardianMotion.moving(guardian, false);
        state.mob.getNavigation().stop();
        state.mob.setDeltaMovement(Vec3.ZERO);
        state.mob.fallDistance = 0.0F;
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_BEAM_CHARGE,
                BattleText.name(state.mob), guardianBeam.chargeTicks()));
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace guardian beam start session={} tick={} uuid={} target={} "
                            + "cost={} ap={} charge={} settle={} deadline={}", session.sessionId(), ticks,
                    state.mob.getUUID(), target.getUUID(), cost, state.ap, guardianBeam.chargeTicks(),
                    guardianBeam.settleTick(), guardianBeam.deadlineTick());
        }
        sendState();
        return true;
    }

    /**
     * Advance the running beam by exactly one server tick: one real {@code tick()} of that body's own goal.
     *
     * <p>The beam holds the turn ({@link #isBusy()} reports it), so no other unit is planned, no queue entry advances
     * and nothing else may act while it charges. Every tick re-proves the same facts the launch proved - the session
     * and turn generation, the exact bound opponent, the water node, vanilla's own line of sight and distance band,
     * and that the very goal object this action launched is still the one installed in that body - and settles at
     * most once. A goal that was removed or replaced, a target that leaves, dies or hides, a drained body, an actor
     * that dies or an expired deadline all end the beam with no charge and no leftover goal state; no substitute goal
     * is ever driven in its place.</p>
     */
    private void tickGuardianBeam() {
        GuardianBeam beam = guardianBeam;
        if (beam == null) return;
        BeamBinding binding = beamBinding;
        EnemyState state = enemies.get(beam.actorId());
        if (state == null || binding == null || state.mob != binding.actor()
                || !(state.mob instanceof net.minecraft.world.entity.monster.Guardian guardian)) {
            stopGuardianBeam(beam);
            if (!finished && !ending) advanceTurn();
            return;
        }
        boolean sameTurn = !ending && !finished && state.mob.isAlive() && !state.mob.isRemoved()
                && state.mob.level() == level && beam.actorId().toString().equals(queue.current())
                && beam.epoch() == turnEpoch();
        LivingEntity target = binding.target();
        boolean targetHolds = target.isAlive() && !target.isRemoved() && target.level() == level
                && target.getUUID().equals(beam.targetId()) && opposed(state.mob, target);
        if (!sameTurn || !targetHolds || guardian.getTarget() != target
                || !NativeBeamBridge.stillInstalled(guardian, binding.goal())) {
            // The turn the beam was launched in is over, the opponent is gone, the native goal no longer reads this
            // turn's target, or the goal this action launched is no longer the one installed: stop at once, charge
            // nothing and hand the turn on. A beam is never re-aimed at somebody else, and never continues on a
            // replacement goal object.
            stopGuardianBeam(beam);
            if (!finished && !ending) advanceTurn();
            return;
        }
        if (beam.expired(ticks)) {
            // The abnormal ceiling: a goal that stopped advancing must not hold the turn forever. It is above every
            // ordinary flow (pre-heat + 80 or 60 + slack), so it can never shorten a real charge.
            Tactical.LOGGER.warn("[Tactical] guardian beam did not settle within {} ticks; ending it for {}",
                    GuardianBeam.DEADLINE_TICKS, state.mob.getUUID());
            stopGuardianBeam(beam);
            advanceTurn();
            return;
        }
        if (state.ap < beam.price()) {
            // The frozen quote is re-checked before the settlement tick: a body that can no longer pay does not land
            // the hit, and nothing is charged. The goal is stopped before its damage branch runs.
            Tactical.LOGGER.warn("[Tactical] guardian beam became unaffordable for {}; stopping it before settlement",
                    state.mob.getUUID());
            stopGuardianBeam(beam);
            advanceTurn();
            return;
        }
        if (!guardianFiresFrom(state, state.guardian)) {
            // The water, the zone geometry, the native line of sight or the distance band changed under the charge.
            stopGuardianBeam(beam);
            advanceTurn();
            return;
        }
        NativeBeamBridge.Receipt receipt = NativeBeamBridge.tick(guardian, binding.goal(), target);
        if (receipt.attempted()) {
            settleGuardianBeam(state, binding, beam, receipt.hurt());
        }
    }

    /**
     * Settle the beam exactly once: the frozen price is committed for a real hit, then every borrowed transient is
     * given back, and finally the turn is handed on.
     *
     * <p>The two native calls are vanilla's, in vanilla's order, with their own difficulty scaling, armour, immunity
     * window and listeners. This method never writes a damage number and never infers success from health: the
     * receipt's two booleans are the very returns of those calls. One hit charges the frozen price once and advances
     * the paid counter once; two refusals charge nothing. The commit happens <em>before</em> any cleanup, so a
     * listener throwing from the native {@code stop()} can neither refund a real hit nor lose its price, and the
     * mod's borrowed transients are returned in a {@code finally} either way.</p>
     */
    private void settleGuardianBeam(EnemyState state, BeamBinding binding, GuardianBeam beam, boolean reallyHurt) {
        boolean owes = beam.settle(reallyHurt);
        guardianBeam = null;
        beamBinding = null;
        guardianBeamSettlements++;
        // One resource commit, first and unconditionally: a native stop listener may throw later, and a real hit is
        // never refunded because of it.
        if (owes) {
            int cost = beam.price();
            if (state.ap >= cost) {
                state.ap -= cost;
                state.paidActions++;
                journal.record("attack", BattleText.translatable(BattleText.KEY_ATTACK_ENEMY_BEAM,
                        BattleText.name(state.mob), BattleText.name(binding.target())));
            } else {
                // The only way here is a pool changed by something outside this held turn; the damage already
                // happened, so it is reported and the balance is never pushed below zero.
                Tactical.LOGGER.error("[Tactical] guardian beam settled for {} with only {} of {} AP; charging nothing "
                                + "and never a negative balance", state.mob.getUUID(), state.ap, cost);
            }
        } else {
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_NO_BEAM,
                    BattleText.name(state.mob)));
        }
        releaseBeamNative(binding, true);
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace guardian beam settled session={} tick={} uuid={} target={} "
                            + "hurt={} owed={} cost={} ap={} paid={}", session.sessionId(), ticks,
                    state.mob.getUUID(), binding.target().getUUID(), reallyHurt, owes, beam.price(), state.ap,
                    state.paidActions);
        }
        sendState();
        if (!finished && !ending) advanceTurn();
    }

    /** End the running beam and give the native goal back; the caller decides whether the turn is handed on. */
    private void stopGuardianBeam(GuardianBeam beam) {
        if (beam == null) return;
        if (guardianBeam == beam) guardianBeam = null;
        BeamBinding binding = beamBinding;
        beamBinding = null;
        if (binding != null) releaseBeamNative(binding, false);
    }

    /**
     * Hand the borrowed native attack state back, and never let a listener decide whether that happens.
     *
     * <p>The native {@code stop()} is still the one that ends the charge, as vanilla's selector would, but a target
     * listener is allowed to throw - and when it does, this mod's own borrowed transients (the swimming bit) are
     * still returned, and the encounter is still not left holding the body's pose. A thrown failure is logged, never
     * reported as success.</p>
     *
     * @param deliver whether the synched attack target must also be cleared, for a beam that ended itself
     */
    private void releaseBeamNative(BeamBinding binding, boolean deliver) {
        if (binding == null) return;
        net.minecraft.world.entity.monster.Guardian actor = binding.actor();
        try {
            NativeBeamBridge.stop(actor, binding.goal());
        } catch (RuntimeException failure) {
            guardianBeamStopFailures++;
            Tactical.LOGGER.error("[Tactical] the native goal of {} failed to stop after its beam; the charge already "
                    + "committed and the borrowed state is still returned", actor.getUUID(), failure);
        } finally {
            try {
                GuardianMotion.moving(actor, false);
            } catch (RuntimeException failure) {
                Tactical.LOGGER.error("[Tactical] could not clear the swimming bit of {} after its beam",
                        actor.getUUID(), failure);
            }
            if (deliver) {
                try {
                    if (actor.hasActiveAttackTarget()) {
                        ((com.tactical.neoforge.mixin.GuardianNativeInvoker) actor).tactical$setActiveAttackTarget(0);
                    }
                } catch (RuntimeException failure) {
                    Tactical.LOGGER.error("[Tactical] could not clear the synched attack target of {} after its beam",
                            actor.getUUID(), failure);
                }
            }
        }
    }

    /**
     * End this encounter's beam for that exact body, wherever the exit came from.
     *
     * <p>Takes the body itself, not its id: the death scan and the roster exit both release a unit <em>after</em>
     * removing its roster entry, so a lookup by id would find nothing and quietly skip the native stop. A unit that
     * leaves keeps its real position, damage and remaining effects; only the borrowed native attack state is given
     * back.</p>
     */
    private void dropGuardianBeamFor(Mob actor) {
        GuardianBeam beam = guardianBeam;
        if (beam == null || actor == null || !beam.actorId().equals(actor.getUUID())) return;
        guardianBeam = null;
        BeamBinding binding = beamBinding;
        beamBinding = null;
        if (binding != null) {
            releaseBeamNative(binding, true);
            return;
        }
        if (actor instanceof net.minecraft.world.entity.monster.Guardian guardian) {
            try {
                GuardianNativePose.clearOldAttack(guardian);
            } catch (RuntimeException failure) {
                Tactical.LOGGER.error("[Tactical] could not clear the old attack of {}", actor.getUUID(), failure);
            }
        }
    }

    /** End the running beam using whatever object this encounter still holds. */
    private void dropGuardianBeamOnExit() {
        GuardianBeam beam = guardianBeam;
        if (beam == null) return;
        Mob actor = beamBinding != null ? beamBinding.actor() : null;
        if (actor == null) {
            EnemyState state = enemies.get(beam.actorId());
            actor = state == null ? null : state.mob;
        }
        dropGuardianBeamFor(actor);
    }

    // ------------------------------------------------------------------
    // evoker fangs: one native spell, driven on vanilla's own cadence
    // ------------------------------------------------------------------

    /** Whether this encounter is currently driving a native fang cast, or waiting out the fangs it placed. */
    private boolean evokerFangsBusy() {
        return evokerCast != null;
    }

    /**
     * Quoted price of one native fang cast this own turn, or 0 for a body whose real spell goal cannot be reached.
     *
     * <p>The base price is configuration; the surcharge is this actor's own count of successful paid actions, exactly
     * like every other main action. The same number is frozen into the running cast, so planning, admission and
     * settlement can never disagree.</p>
     */
    private int evokerFangsCost(EnemyState state) {
        if (state == null || !(state.mob instanceof net.minecraft.world.entity.monster.Evoker evoker)) return 0;
        if (EvokerFangsBridge.installedGoal(evoker) == null) return 0;
        return quote(intConfig(TacticalConfig.INSTANCE.evokerFangsApCost, BattleRules.EVOKER_FANGS_COST),
                state.paidActions);
    }

    /**
     * Whether this body may really start its one native fang cast right now.
     *
     * <p>Every gate at one moment: this exact family and a captured native goal, a body that really stands on the
     * floor it was admitted on, the acting turn with nothing in flight, no cast already running, an affordable frozen
     * quote, a locked opposed opponent inside the native reach, and a spell area whose chunks are already loaded.
     * A refusal leaves the world exactly as it was.</p>
     */
    private boolean evokerFangsReady(EnemyState state) {
        if (state == null || evokerCast != null || evokerSummonCast != null || finished || ending) return false;
        // The exact vanilla type only: a derived species that merely extends the class keeps its own cooldown, its
        // own spell table and its own pose, and this encounter never rewrites them.
        if (state.mob.getType() != EntityType.EVOKER) return false;
        if (!(state.mob instanceof net.minecraft.world.entity.monster.Evoker evoker)) return false;
        if (EvokerFangsBridge.installedGoal(evoker) == null) return false;
        if (!isActorTurn(state.mob) || isBusy()) return false;
        int cost = evokerFangsCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        LivingEntity opponent = actionOpponent(state);
        if (opponent == null || !opponent.isAlive() || opponent.isRemoved()) return false;
        if (opponent.level() != level || !isParticipant(opponent) || !opposed(state.mob, opponent)) return false;
        // A caster casts from the floor it really stands on, proved the same way every other support question is
        // proved here: the real whole body over its real blocks, not a flag.
        if (!evokerStandsOnRealFloor(evoker)) return false;
        // Both bodies have to be really inside this battlefield right now, on their actual cells.
        if (!zone.contains(cellOf(evoker)) || !zone.contains(cellOf(opponent))) return false;
        // The native reach is horizontal: the far branch walks 1.25 * (l + 1) blocks along the ray it computed.
        double dx = opponent.getX() - evoker.getX();
        double dz = opponent.getZ() - evoker.getZ();
        double reach = BattleRules.EVOKER_FANGS_RANGE;
        return dx * dx + dz * dz <= reach * reach;
    }

    /**
     * Whether this whole caster body really rests on a floor right now.
     *
     * <p>The integer question "is the block under the cell solid" answers something else entirely, and vanilla's own
     * {@code onGround} flag is a contact flag, not a floor. The real support of the whole footprint is asked here
     * instead, exactly as the forced-fall rule asks it: no floor found, or a surface below the feet, is not a body a
     * spell can be placed under.</p>
     */
    private boolean evokerStandsOnRealFloor(net.minecraft.world.entity.monster.Evoker evoker) {
        Vec3 feet = evoker.position();
        RealSupport support = realSupportBelow(evoker, feet);
        if (support == null) return false;
        if (!support.floorFound()) return false;
        return support.surface() >= feet.y - SUPPORT_CONTACT;
    }

    /**
     * Start that body's own native fang spell: point it at the locked opponent, start the goal vanilla installed,
     * charge nothing yet.
     *
     * <p>Nothing is invented here. The target is set through the native setter and re-read afterwards, because a
     * target change is an event and a listener may cancel it; the goal is the exact object captured from that body's
     * own constructor; the warmup, the spell-casting pose, the ground scan, the placement and the sound are all
     * vanilla's. A launch that could not keep its target gives the borrowed spell state back.</p>
     *
     * @return true when this own turn now owns a running native cast
     */
    private boolean startEvokerFangs(EnemyState state) {
        if (!evokerFangsReady(state)) return false;
        net.minecraft.world.entity.monster.Evoker evoker =
                (net.minecraft.world.entity.monster.Evoker) state.mob;
        LivingEntity target = actionOpponent(state);
        if (target == null) return false;
        int cost = evokerFangsCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        net.minecraft.world.entity.ai.goal.Goal goal = EvokerFangsBridge.installedGoal(evoker);
        if (goal == null) return false;
        // The target this cast borrows, so it can be given back exactly, and the turn it is frozen in, so a
        // synchronous target or sound callback cannot let this cast steal somebody else's turn.
        LivingEntity borrowed = evoker.getTarget();
        long epoch = turnEpoch();
        evokerCast = new EvokerFangsCast(state.mob.getUUID(), target.getUUID(), epoch, cost, ticks);
        evokerBinding = new EvokerCastBinding(evoker, goal, target, borrowed);
        evokerFangs.clear();
        evokerPendingFangs.clear();
        // Vanilla's own order: the selector pass starts the goal and ticks its first frame in one pass. This decision
        // is not that pass, so the frozen request waits for the next full-update tick and nothing is started here.
        evokerPendingStart = true;
        // A charging caster is a stationary body from the moment this turn's action is spent.
        state.mob.getNavigation().stop();
        state.mob.setDeltaMovement(Vec3.ZERO);
        state.mob.fallDistance = 0.0F;
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_EVOKER_FANGS_CHARGE,
                BattleText.name(state.mob), BattleText.name(target)));
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace evoker fangs frozen session={} tick={} uuid={} target={} "
                            + "cost={} ap={} parity={} deferredStart=true", session.sessionId(),
                    ticks, state.mob.getUUID(), target.getUUID(), cost, state.ap,
                    (evoker.tickCount + evoker.getId()) % 2);
        }
        sendState();
        return true;
    }

    /**
     * Advance the running cast by exactly one server tick, on the cadence vanilla's own selector uses.
     *
     * <p>The cast holds the turn ({@link #isBusy()} reports it), so no other unit is planned and nothing else may
     * act while it charges. Before the release every tick re-proves the same facts the launch proved - the session
     * and turn generation, the exact bound opponent, the still-installed goal and the visible frozen quote - and the
     * one native goal tick is driven on the ticks where {@code (tickCount + id)} is even, exactly as
     * {@code Mob.serverAiStep} ticks a reduced-cadence goal. The price is committed once, at the release, and only
     * for a release that really placed at least one fang; the fangs that release placed then keep the turn until
     * their own native timeline is over.</p>
     */
    private void tickEvokerFangs() {
        EvokerFangsCast cast = evokerCast;
        if (cast == null) return;
        EvokerCastBinding binding = evokerBinding;
        EnemyState state = enemies.get(cast.actorId());
        if (state == null || binding == null || state.mob != binding.actor()
                || !(state.mob instanceof net.minecraft.world.entity.monster.Evoker evoker)) {
            stopEvokerCast(cast, true);
            handBackEvokerTurn(cast);
            return;
        }
        boolean sameTurn = !ending && !finished && state.mob.isAlive() && !state.mob.isRemoved()
                && state.mob.level() == level && cast.actorId().toString().equals(queue.current())
                && cast.epoch() == turnEpoch() && isParticipant(state.mob);
        if (!sameTurn || !EvokerFangsBridge.stillInstalled(evoker, binding.goal())) {
            // The turn the cast was launched in is over, or the goal this action launched is no longer the one
            // installed: stop at once. A cast that never released charges nothing; a released one keeps the price it
            // already earned and its remaining fangs are withdrawn and removed.
            Tactical.LOGGER.debug("[Tactical] evoker fang cast ended for {}: turn or goal no longer holds",
                    state.mob.getUUID());
            stopEvokerCast(cast, true);
            handBackEvokerTurn(cast);
            return;
        }
        // The borrowed pose is this encounter's countdown: under NoAI vanilla's own customServerAiStep never runs,
        // so the 40 tick gesture this launch started is counted here and cleared when it is over.
        EvokerFangsBridge.tickCastingPose(evoker);
        // The native casting goal's own look step. Under NoAI the body never runs Mob.serverAiStep, which is the
        // only driver the look control has, so the request alone would not turn the head at all: the exact control
        // vanilla would have ticked is ticked here, once per encounter tick.
        LivingEntity locked = binding.target();
        if (locked.isAlive() && !locked.isRemoved()) {
            evoker.getLookControl().setLookAt(locked, evoker.getMaxHeadYRot(), evoker.getMaxHeadXRot());
            evoker.getLookControl().tick();
        }
        if (cast.released()) {
            // The one release already happened and was settled. What still holds the turn is the real timeline of
            // the fangs it placed: their startup delay, their damage pass and their own removal.
            pruneEvokerFangs();
            if (cast.releaseExpired(ticks)) {
                Tactical.LOGGER.warn("[Tactical] evoker fangs of {} outlived the native timeline by {} ticks; ending "
                                + "the cast", state.mob.getUUID(), ticks - cast.releaseDeadlineTick());
                stopEvokerCast(cast, true);
                handBackEvokerTurn(cast);
                return;
            }
            if (evokerFangs.isEmpty()) {
                stopEvokerCast(cast, false);
                handBackEvokerTurn(cast);
            }
            return;
        }
        LivingEntity target = binding.target();
        // While the frozen request is still waiting for the selector's full-update tick the body has not borrowed its
        // target yet: the mob's own target cannot be demanded before the native start writes it. Waiting re-proves the
        // roster, the relation and the body; the exact native target is demanded only after the start has returned.
        boolean nativeTargetHolds = evokerPendingStart || evoker.getTarget() == target;
        boolean targetHolds = target.isAlive() && !target.isRemoved() && target.level() == level
                && target.getUUID().equals(cast.targetId()) && isParticipant(target)
                && opposed(state.mob, target) && nativeTargetHolds;
        // The ground and the reach are asked again before the release, on the live cells both bodies really hold: a
        // body that walked, was pushed or fell out of this battlefield - or an opponent that left the native range
        // while the cast charged - is not what this spell may place fangs for.
        double dx = target.getX() - evoker.getX();
        double dz = target.getZ() - evoker.getZ();
        double reach = BattleRules.EVOKER_FANGS_RANGE;
        boolean cellsHold = zone.contains(cellOf(evoker)) && zone.contains(cellOf(target))
                && evokerStandsOnRealFloor(evoker) && dx * dx + dz * dz <= reach * reach;
        if (!targetHolds || !cellsHold) {
            // The opponent this cast was planned against is gone, hides or is no longer opposed, the native target no
            // longer reads it, or either body left the battlefield: a spell is never re-aimed at somebody else, and
            // nothing was released, so nothing is charged.
            Tactical.LOGGER.debug("[Tactical] evoker fang cast abandoned for {}: the locked opponent or the ground it "
                    + "was planned on no longer holds", state.mob.getUUID());
            stopEvokerCast(cast, true);
            handBackEvokerTurn(cast);
            return;
        }
        if (cast.chargeExpired(ticks)) {
            // The abnormal ceiling: a goal that stopped advancing must not hold the turn forever. It is above the
            // native warmup with slack, so it can never shorten a real charge.
            Tactical.LOGGER.warn("[Tactical] evoker fang cast did not release within {} ticks; ending it for {}",
                    EvokerFangsCast.CHARGE_DEADLINE_TICKS, state.mob.getUUID());
            stopEvokerCast(cast, true);
            handBackEvokerTurn(cast);
            return;
        }
        if (state.ap < cast.price()) {
            // The frozen quote is re-checked before the release: a body that can no longer pay does not place a
            // paid batch, and nothing is charged.
            Tactical.LOGGER.warn("[Tactical] evoker fang cast became unaffordable for {}; ending it before release",
                    state.mob.getUUID());
            stopEvokerCast(cast, true);
            handBackEvokerTurn(cast);
            return;
        }
        // One cadence for both sides of this cast: a reduced-cadence goal is only ever started and only ever ticked
        // on the selector's own full-update pass. Nothing is rewritten after this gate, so an odd tick can never
        // advance a warmup it must not touch.
        if (!evokerGoalTickDue(evoker)) return;
        if (evokerPendingStart) {
            // The selector's own pass, reproduced: start that exact goal object and drive its first frame in this
            // same tick. A launch that cannot keep its target gives back exactly what it borrowed and charges
            // nothing.
            boolean started;
            try {
                started = EvokerFangsBridge.start(evoker, binding.goal(), target);
            } catch (RuntimeException failure) {
                Tactical.LOGGER.error("[Tactical] native evoker fang cast could not start for {}", evoker.getUUID(),
                        failure);
                started = false;
            }
            boolean launchHolds = started && evokerCast == cast && evokerBinding == binding
                    && enemies.get(cast.actorId()) == state && !finished && !ending
                    && state.mob.isAlive() && !state.mob.isRemoved()
                    && cast.actorId().toString().equals(queue.current()) && cast.epoch() == turnEpoch()
                    && evoker.getTarget() == target
                    && EvokerFangsBridge.stillInstalled(evoker, binding.goal());
            if (!launchHolds) {
                if (evoker.getTarget() == target) evoker.setTarget(binding.previousTarget());
                journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_EVOKER_FANGS_CANCELLED,
                        BattleText.name(state.mob)));
                stopEvokerCast(cast, true);
                handBackEvokerTurn(cast);
                return;
            }
            evokerPendingStart = false;
            if (DeveloperTrace.enabled()) {
                Tactical.LOGGER.info("[Tactical] dev-trace evoker fangs start session={} tick={} uuid={} parity={} "
                                + "warmup={} firstFrameSameTick=true", session.sessionId(), ticks, state.mob.getUUID(),
                        (evoker.tickCount + evoker.getId()) % 2, EvokerFangsBridge.spellWarmup(evoker));
            }
        }
        EvokerFangsBridge.Receipt receipt = EvokerFangsBridge.tick(evoker, binding.goal(), target,
                evokerFangSink(cast, state, evoker));
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace evoker fangs frame session={} tick={} uuid={} warmup={} "
                            + "outcome={} accepted={}", session.sessionId(), ticks, state.mob.getUUID(),
                    EvokerFangsBridge.spellWarmup(evoker), receipt.outcome(), receipt.accepted());
        }
        switch (receipt.outcome()) {
            case CHARGING -> {
                // Still charging: the native warmup counted down by one goal tick.
            }
            case RELEASED -> settleEvokerRelease(state, cast, receipt);
            case FAILED, ABORTED, REENTERED, NOT_INSTALLED -> {
                // An uncommittable batch: the withdrawal comes first, then the exact entities this release already
                // placed are removed, and nothing is charged. This own turn is never retried.
                Tactical.LOGGER.warn("[Tactical] evoker fang cast of {} abandoned as {} (offered={}, accepted={}); "
                        + "charging nothing", state.mob.getUUID(), receipt.outcome(), receipt.offered(),
                        receipt.accepted());
                journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_EVOKER_FANGS_CANCELLED,
                        BattleText.name(state.mob)));
                stopEvokerCast(cast, true);
                handBackEvokerTurn(cast);
            }
        }
    }

    /**
     * Whether vanilla's own selector would tick this reduced-cadence goal on this server tick.
     *
     * <p>{@code Mob.serverAiStep} ticks a running goal only when {@code (tickCount + id)} is even (and only after the
     * body has really ticked once), which is what turns the goal's ten native warmup units into twenty server
     * ticks.</p>
     */
    private static boolean evokerGoalTickDue(net.minecraft.world.entity.monster.Evoker evoker) {
        int stamp = evoker.tickCount + evoker.getId();
        return stamp % 2 == 0 || evoker.tickCount <= 1;
    }

    /**
     * Hand the turn back on, but only when it is still this cast's own turn.
     *
     * <p>A listener inside the native placement may have ended the encounter or moved the queue past this actor
     * before the drive returned, and withdrawing a cast must never consume the next actor's own turn. The queue entry
     * and the turn epoch are therefore re-proved here, once, for every exit path.</p>
     */
    private void handBackEvokerTurn(EvokerFangsCast cast) {
        if (cast == null || finished || ending) return;
        if (cast.epoch() != turnEpoch()) return;
        if (!cast.actorId().toString().equals(queue.current())) return;
        advanceTurn();
    }

    /**
     * The encounter's own admission question for each fang candidate of this running cast.
     *
     * <p>Asked before the entity may join the world, so a refusal leaves no fang and no placement event behind. It
     * binds the encounter's authority to that exact object at the same moment, which is what makes an entity that
     * joined the world but never reached the accounting still harmless.</p>
     */
    private EvokerFangsBridge.FangSink evokerFangSink(EvokerFangsCast cast, EnemyState state,
                                                      net.minecraft.world.entity.monster.Evoker evoker) {
        return new EvokerFangsBridge.FangSink() {
            @Override
            public boolean admit(net.minecraft.world.entity.projectile.EvokerFangs fang) {
                // The real owner of the entity is the caster itself: a candidate owned by anybody else is never this
                // encounter's business, and vanilla keeps it.
                if (fang == null || fang.getOwner() != evoker) return false;
                if (fang.level() != level) return false;
                double dx = fang.getX() - evoker.getX();
                double dz = fang.getZ() - evoker.getZ();
                double reach = BattleRules.EVOKER_FANGS_RANGE + 0.05D;
                if (dx * dx + dz * dz > reach * reach) return false;
                if (!zone.contains(cellOf(fang))) return false;
                if (!level.isLoaded(BlockPos.containing(fang.position()))) return false;
                ((TacticalEvokerFangsAccess) fang)
                        .tactical$bindFangHitGuard(victim -> evokerFangMayHit(cast, fang, victim));
                // Held from this instant until the world confirms it: a placement that throws after NeoForge has
                // already registered the entity must still be found, withdrawn and removed by this cast.
                evokerPendingFangs.add(fang);
                return true;
            }

            @Override
            public void refused(net.minecraft.world.entity.projectile.EvokerFangs fang) {
                // The native call refused it, so nothing entered the world and nothing is counted.
                evokerPendingFangs.remove(fang);
                try {
                    ((TacticalEvokerFangsAccess) fang).tactical$releaseFangHitGuard();
                } catch (RuntimeException ignored) {
                    // Nothing was placed; a withdrawn mark on a body outside the world harms nobody.
                }
            }

            @Override
            public boolean accepted(net.minecraft.world.entity.projectile.EvokerFangs fang) {
                evokerPendingFangs.remove(fang);
                // A native placement listener may have ended this cast - or this whole encounter - before the world
                // returned from addFreshEntity. Such a fang must never be appended to a batch that no longer owns
                // anything, so it is made harmless and removed right here.
                if (!cast.active() || evokerCast != cast) {
                    try {
                        ((TacticalEvokerFangsAccess) fang).tactical$releaseFangHitGuard();
                    } catch (RuntimeException failure) {
                        Tactical.LOGGER.error("[Tactical] could not withdraw the authority of a late fang of {}",
                                cast.actorId(), failure);
                    } finally {
                        try {
                            fang.discard();
                        } catch (RuntimeException failure) {
                            Tactical.LOGGER.error("[Tactical] could not remove a late fang of {}", cast.actorId(),
                                    failure);
                        }
                    }
                    return false;
                }
                evokerFangs.add(fang);
                cast.accept();
                return true;
            }

            @Override
            public boolean columnLoaded(double x, double z, double lowest, double highest) {
                // The exact column the native scan is about to read, asked before it reads one block.
                BlockPos low = new BlockPos(Mth.floor(x), Mth.floor(lowest), Mth.floor(z));
                BlockPos high = new BlockPos(Mth.floor(x), Mth.floor(highest), Mth.floor(z));
                return level.isLoaded(low) && level.isLoaded(high);
            }

            @Override
            public boolean aborted() {
                // The native callback is the one moment the caster can die, be removed or lose its side. A cast whose
                // body is gone half way through the batch is abandoned instead of being settled for part of it.
                EnemyState live = enemies.get(cast.actorId());
                if (live == null || live != state) return true;
                if (finished || ending || !cast.active()) return true;
                if (!live.mob.isAlive() || live.mob.isRemoved() || live.mob.level() != level) return true;
                return !isParticipant(live.mob);
            }
        };
    }

    /**
     * The one question every marked fang asks before a native damage pass.
     *
     * <p>The answer is re-resolved from the same authoritative state the turn is priced on: the cast really paid
     * its price, the caster is still this encounter's live participant, the victim is still alive and still a
     * member of this same encounter, the two are still opposed, the victim is still inside this battlefield and the
     * fang is still one of this cast's own. A same-side companion, a spectator, a bystander outside the roster,
     * another encounter's unit and a body that left the zone all answer "no" - and a refused answer cancels the
     * native call instead of rewriting it.</p>
     */
    private boolean evokerFangMayHit(EvokerFangsCast cast,
                                     net.minecraft.world.entity.projectile.EvokerFangs fang, LivingEntity victim) {
        if (cast == null || !cast.active() || !cast.committed() || evokerCast != cast) return false;
        if (victim == null || fang == null) return false;
        if (!evokerFangs.contains(fang)) return false;
        if (finished || ending) return false;
        EnemyState actorState = enemies.get(cast.actorId());
        if (actorState == null || actorState.mob.level() != level) return false;
        Mob actor = actorState.mob;
        if (!actor.isAlive() || actor.isRemoved() || victim == actor) return false;
        if (!victim.isAlive() || victim.isRemoved() || victim.level() != level) return false;
        if (!isParticipant(victim) || !opposed(actor, victim)) return false;
        return zone.contains(cellOf(victim));
    }

    /**
     * Settle the one release: the frozen price is committed for a batch that really placed at least one fang.
     *
     * <p>The whole batch is re-proved immediately before the deduction - the same running cast, the exact bound
     * bodies and goal, the same own turn and epoch, at least one really accepted fang and a balance that can still
     * pay - and only a successful deduction closes the settlement as paid. A batch that cannot pay is withdrawn and
     * destroyed in the same tick, so no free fang is ever left behind; and because {@link EvokerFangsCast#committed()}
     * means "really paid", the fangs are harmless until that moment arrives.</p>
     */
    private void settleEvokerRelease(EnemyState state, EvokerFangsCast cast, EvokerFangsBridge.Receipt receipt) {
        if (!cast.release(ticks)) return;
        EvokerCastBinding binding = evokerBinding;
        if (binding != null) {
            try {
                EvokerFangsBridge.stop(binding.actor(), binding.goal());
            } catch (RuntimeException failure) {
                Tactical.LOGGER.error("[Tactical] the native fang goal of {} failed to stop after its release",
                        state.mob.getUUID(), failure);
            }
        }
        int cost = cast.price();
        boolean payable = !cast.closed() && !finished && !ending
                && evokerCast == cast && evokerBinding == binding
                && binding != null && state.mob == binding.actor() && state.mob.isAlive() && !state.mob.isRemoved()
                && cast.actorId().toString().equals(queue.current()) && cast.epoch() == turnEpoch()
                && cast.accepted() > 0 && state.ap >= cost;
        LivingEntity placedAt = binding == null ? null : binding.target();
        if (payable) {
            state.ap -= cost;
            state.paidActions++;
            cast.commit(true);
            journal.record("attack", BattleText.translatable(BattleText.KEY_ATTACK_EVOKER_FANGS,
                    BattleText.name(state.mob),
                    placedAt == null ? BattleText.literal("?") : BattleText.name(placedAt)));
        } else {
            // Nothing of this release may stay if it could not be paid for: withdraw, destroy, charge nothing.
            cast.commit(false);
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_EVOKER_FANGS_CANCELLED,
                    BattleText.name(state.mob)));
            if (cast.accepted() > 0) {
                Tactical.LOGGER.error("[Tactical] evoker fang cast of {} could not be settled (ap={}, cost={}, "
                        + "accepted={}); withdrawing and destroying the batch", state.mob.getUUID(), state.ap, cost,
                        cast.accepted());
            }
        }
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace evoker fangs released session={} tick={} uuid={} offered={} "
                            + "accepted={} payable={} committed={} cost={} ap={} paid={} releaseDeadline={}",
                    session.sessionId(), ticks, state.mob.getUUID(), receipt.offered(), receipt.accepted(), payable,
                    cast.committed(), cost, state.ap, state.paidActions, cast.releaseDeadlineTick());
        }
        sendState();
        if (!cast.committed()) {
            // Nothing is owed, nothing may stay, and the batch is over: the turn goes back.
            stopEvokerCast(cast, true);
            handBackEvokerTurn(cast);
        }
    }

    /** Drop the fangs whose own native timeline has ended, so the held turn is only waiting for real entities. */
    private void pruneEvokerFangs() {
        evokerPendingFangs.removeIf(net.minecraft.world.entity.Entity::isRemoved);
        evokerFangs.removeIf(fang -> {
            if (fang.isRemoved() || !fang.isAlive()) {
                try {
                    ((TacticalEvokerFangsAccess) fang).tactical$releaseFangHitGuard();
                } catch (RuntimeException ignored) {
                    // The entity is already gone; its guard dies with it.
                }
                return true;
            }
            return false;
        });
    }

    /**
     * End this encounter's cast, wherever the exit came from. Authority first, entities second.
     *
     * <p>The order is the whole point: every fang of this cast is made harmless <em>before</em> any of them is
     * removed, so there is no tick in which a withdrawn mark could leave a fang that still hurts somebody. The
     * native goal is stopped and the borrowed pose given back afterwards, and the borrowed goal state is cleared
     * exactly as a caster that never cast would hold it.</p>
     *
     * @param discard whether the exact entities this cast placed must also be removed now
     */
    private void stopEvokerCast(EvokerFangsCast cast, boolean discard) {
        if (cast == null || evokerCast != cast) return;
        EvokerCastBinding binding = evokerBinding;
        // Detach from this controller first: a listener that this very cleanup triggers (an entity removal, a
        // target event) then sees no running cast of this encounter and can never re-clean this batch.
        evokerCast = null;
        evokerBinding = null;
        cast.end();
        List<net.minecraft.world.entity.projectile.EvokerFangs> batch = new ArrayList<>(evokerFangs);
        batch.addAll(evokerPendingFangs);
        evokerFangs.clear();
        evokerPendingFangs.clear();
        evokerPendingStart = false;
        for (net.minecraft.world.entity.projectile.EvokerFangs fang : batch) {
            try {
                ((TacticalEvokerFangsAccess) fang).tactical$releaseFangHitGuard();
            } catch (RuntimeException failure) {
                Tactical.LOGGER.error("[Tactical] could not withdraw the authority of a fang of {}", cast.actorId(),
                        failure);
            }
        }
        if (discard) {
            for (net.minecraft.world.entity.projectile.EvokerFangs fang : batch) {
                if (fang.isRemoved()) continue;
                try {
                    fang.discard();
                } catch (RuntimeException failure) {
                    Tactical.LOGGER.error("[Tactical] could not remove a fang of {}", cast.actorId(), failure);
                }
            }
        }
        if (binding == null) return;
        net.minecraft.world.entity.monster.Evoker actor = binding.actor();
        try {
            EvokerFangsBridge.stop(actor, binding.goal());
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] the native fang goal of {} failed to stop after its cast",
                    actor.getUUID(), failure);
        } finally {
            EvokerFangsBridge.clearSpellPose(actor);
            // The borrowed target goes back only when this body still holds the very target this cast wrote; a
            // target something else has since rewritten is never clobbered by this cleanup.
            try {
                if (actor.getTarget() == binding.target()) actor.setTarget(binding.previousTarget());
            } catch (RuntimeException failure) {
                Tactical.LOGGER.error("[Tactical] could not give the target of {} back after its cast",
                        actor.getUUID(), failure);
            }
        }
    }

    /**
     * End this encounter's cast for that exact body, wherever the exit came from.
     *
     * <p>Takes the body itself, not its id: the death scan and the roster exit both release a unit <em>after</em>
     * removing its roster entry, so a lookup by id would find nothing and quietly leave the batch marked. A unit that
     * leaves keeps its real position and its real damage; only the borrowed spell state and the fangs are given up.</p>
     */
    private void dropEvokerCastFor(Mob actor) {
        EvokerFangsCast cast = evokerCast;
        if (cast == null || actor == null) return;
        // The exact instance, not an id: a same-UUID respawn or another encounter's body of the same type is a
        // different creature and its own cast is not this one's to drop.
        EvokerCastBinding binding = evokerBinding;
        if (binding != null && binding.actor() != actor) return;
        if (binding == null && !cast.actorId().equals(actor.getUUID())) return;
        stopEvokerCast(cast, true);
    }

    /** End the running cast using whatever object this encounter still holds. */
    private void dropEvokerCastOnExit() {
        EvokerFangsCast cast = evokerCast;
        if (cast == null) return;
        Mob actor = evokerBinding != null ? evokerBinding.actor() : null;
        stopEvokerCast(cast, true);
        if (actor != null && actor instanceof net.minecraft.world.entity.monster.Evoker evoker) {
            EvokerFangsBridge.clearCastState(evoker);
        }
    }

    /**
     * The one commit point for this family's borrowed spell: a wild caster admitted mid-spell is taken out of it here.
     *
     * <p>The pose counter and the synched spell id are cleared, and both goals' own warmup counters are returned to
     * zero, so a body that joins this fight half way through somebody else's spell really starts this encounter's
     * timeline - and its own animation is never inherited.</p>
     */
    private void installEvokerState(EnemyState state) {
        if (state == null || state.mob.getType() != EntityType.EVOKER) return;
        if (!(state.mob instanceof net.minecraft.world.entity.monster.Evoker evoker)) return;
        EvokerFangsBridge.clearCastState(evoker);
        EvokerSummonBridge.clearCastState(evoker);
    }

    /**
     * Give a caster back to its own vanilla tick and drop every transient of this family.
     *
     * <p>Idempotent, and it never moves, heals or re-positions the unit: a normal exit keeps its real final position
     * and only the borrowed spell state is given back, with the fang batch withdrawn and removed first. A summoned
     * child that leaves this encounter is temporary by construction, so it is also removed here - a temporary body
     * released into the world would be a vex nobody's turn can end.</p>
     */
    private void releaseEvokerState(EnemyState state) {
        if (state == null) return;
        dropEvokerCastFor(state.mob);
        dropEvokerSummonFor(state.mob);
        if (isEncounterSummon(state.mob) && state.mob instanceof net.minecraft.world.entity.monster.Vex vex) {
            // Its own roster entry is going away with this call, so the child itself goes too.
            discardSummonChild(vex);
        }
        if (state.mob.getType() != EntityType.EVOKER) return;
        if (state.mob instanceof net.minecraft.world.entity.monster.Evoker evoker) {
            EvokerFangsBridge.clearCastState(evoker);
            EvokerSummonBridge.clearCastState(evoker);
        }
    }

    // ------------------------------------------------------------------
    // evoker summon: one native batch of children, admitted one by one
    // ------------------------------------------------------------------

    /** Whether this encounter is currently driving a native vex summon. */
    private boolean evokerSummonBusy() {
        return evokerSummonCast != null;
    }

    /** Whether that exact body is one of this encounter's own temporary summons. */
    private static boolean isEncounterSummon(Mob mob) {
        return mob instanceof com.tactical.neoforge.battle.TacticalSummonedVexAccess marked
                && marked.tactical$isEncounterSummon();
    }

    /**
     * Quoted price of one vex summon this own turn, or 0 for a body whose real summon goal cannot be reached.
     *
     * <p>The base price is configuration; the surcharge is this actor's own count of successful paid actions, exactly
     * like every other main action. The same number is frozen into the running summon, so planning, admission and
     * settlement can never disagree.</p>
     */
    private int evokerSummonCost(EnemyState state) {
        if (state == null || !(state.mob instanceof net.minecraft.world.entity.monster.Evoker evoker)) return 0;
        if (EvokerSummonBridge.installedGoal(evoker) == null) return 0;
        return quote(intConfig(TacticalConfig.INSTANCE.evokerSummonVexApCost,
                BattleRules.EVOKER_SUMMON_VEX_COST), state.paidActions);
    }

    /**
     * How many living children of that exact parent this encounter really holds right now.
     *
     * <p>Three facts have to agree before a child counts: the body is alive in this level, the roster holds that
     * exact instance and the world holds it too. A child whose roster entry, claim or entity disappeared no longer
     * occupies its parent's batch.</p>
     */
    private int livingSummonsOf(Mob parent) {
        if (parent == null) return 0;
        int living = 0;
        for (net.minecraft.world.entity.monster.Vex child : summonedVexes) {
            if (child == null || child.isRemoved() || !child.isAlive() || child.level() != level) continue;
            if (child.getOwner() != parent) continue;
            EnemyState roster = enemies.get(child.getUUID());
            if (roster == null || roster.mob != child) continue;
            if (level.getEntity(child.getUUID()) != child) continue;
            living++;
        }
        return living;
    }

    /** Whether that caster's own side still has a real free roster seat for one more child. */
    private boolean summonSeatFree(EnemyState parent) {
        if (parent == null) return false;
        if (parent.side == BattleSide.PLAYER) return friendlyCount() < BattleParticipation.MAX_FRIENDLIES;
        return hostileCount() < participantCap;
    }

    /**
     * Whether this body may really start its one native vex summon right now.
     *
     * <p>Every gate at one moment: this exact family and a captured native summon goal, the acting turn with nothing
     * in flight and no other spell of this body running, a free hostile seat in this encounter, no living batch of
     * children of its own still standing, a body that really stands on the floor it was admitted on, an affordable
     * frozen quote and a locked opposed opponent both bodies of which are inside this battlefield. A refusal leaves
     * the world exactly as it was.</p>
     */
    private boolean evokerSummonReady(EnemyState state) {
        if (state == null || evokerSummonCast != null || evokerCast != null || finished || ending) return false;
        if (state.mob.getType() != EntityType.EVOKER) return false;
        if (!(state.mob instanceof net.minecraft.world.entity.monster.Evoker evoker)) return false;
        if (EvokerSummonBridge.installedGoal(evoker) == null) return false;
        if (!isActorTurn(state.mob) || isBusy()) return false;
        // The exact claim, the world's own entity and this roster entry have to be the same body before anything is
        // planned: a stale roster entry is not a caster.
        if (BattleManager.findFor(state.mob.getUUID()) != this) return false;
        if (level.getEntity(state.mob.getUUID()) != state.mob) return false;
        // A real free seat on that body's own side has to exist before anything is planned: a release that could
        // take no child in would only spend this body's own turn.
        if (!summonSeatFree(state)) return false;
        // One batch per parent turn is this ruleset's ceiling: any living child of this exact parent still standing
        // in the field means the summon is simply not planned this turn.
        if (livingSummonsOf(evoker) > 0) return false;
        int cost = evokerSummonCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        LivingEntity opponent = actionOpponent(state);
        if (opponent == null || !opponent.isAlive() || opponent.isRemoved()) return false;
        if (opponent.level() != level || !isParticipant(opponent) || !opposed(state.mob, opponent)) return false;
        if (!evokerStandsOnRealFloor(evoker)) return false;
        return zone.contains(cellOf(evoker)) && zone.contains(cellOf(opponent));
    }

    /**
     * Start that body's own native vex summon: point it at the locked opponent, start the goal vanilla installed,
     * charge nothing yet.
     *
     * <p>Nothing is invented here. The target is set through the native setter and re-read afterwards, because a
     * target change is an event and a listener may cancel it; the goal is the exact object captured from that body's
     * own constructor; the warmup, the spell-casting pose, the birth points, the difficulty, the owner, the limited
     * life, the team entry, the placement and the sound are all vanilla's. A launch that could not keep its target
     * gives the borrowed spell state back.</p>
     *
     * @return true when this own turn now owns a running native summon
     */
    private boolean startEvokerSummon(EnemyState state) {
        if (!evokerSummonReady(state)) return false;
        net.minecraft.world.entity.monster.Evoker evoker =
                (net.minecraft.world.entity.monster.Evoker) state.mob;
        LivingEntity target = actionOpponent(state);
        if (target == null) return false;
        int cost = evokerSummonCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        net.minecraft.world.entity.ai.goal.Goal goal = EvokerSummonBridge.installedGoal(evoker);
        if (goal == null) return false;
        LivingEntity borrowed = evoker.getTarget();
        long epoch = turnEpoch();
        evokerSummonCast = new EvokerSummonCast(state.mob.getUUID(), target.getUUID(), epoch, cost, ticks);
        evokerSummonBinding = new EvokerCastBinding(evoker, goal, target, borrowed);
        evokerSummons.clear();
        evokerSummonPending.clear();
        evokerSummonUnits.clear();
        evokerSummonTeams.clear();
        summonBirths.clear();
        summonMarkFailed = false;
        // Vanilla's own order: the selector pass starts the goal and ticks its first frame in one pass. This decision
        // is not that pass, so the frozen request waits for the next full-update tick and nothing is started here.
        evokerSummonPendingStart = true;
        state.mob.getNavigation().stop();
        state.mob.setDeltaMovement(Vec3.ZERO);
        state.mob.fallDistance = 0.0F;
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_EVOKER_SUMMON_CHARGE,
                BattleText.name(state.mob), BattleText.name(target)));
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace evoker summon frozen session={} tick={} uuid={} target={} "
                            + "cost={} ap={} parity={} free={} livingChildren={} deferredStart=true",
                    session.sessionId(), ticks, state.mob.getUUID(), target.getUUID(), cost, state.ap,
                    (evoker.tickCount + evoker.getId()) % 2, participantCap - hostileCount(), livingSummonsOf(evoker));
        }
        sendState();
        return true;
    }

    /**
     * Advance the running summon by exactly one server tick, on the cadence vanilla's own selector uses.
     *
     * <p>The summon holds the turn ({@link #isBusy()} reports it), so no other unit is planned and nothing else may
     * act while it charges. Before the release every tick re-proves the same facts the launch proved - the session
     * and turn generation, the exact bound opponent, the still-installed goal and the frozen quote - and the one
     * native goal tick is driven on the ticks where {@code (tickCount + id)} is even. The price is committed once, at
     * the release, and only for a release that really registered at least one child; the children that release
     * registered then keep their own roster seats and their own native clocks.</p>
     */
    private void tickEvokerSummon() {
        EvokerSummonCast cast = evokerSummonCast;
        if (cast == null) return;
        EvokerCastBinding binding = evokerSummonBinding;
        EnemyState state = enemies.get(cast.actorId());
        if (state == null || binding == null || state.mob != binding.actor()
                || !(state.mob instanceof net.minecraft.world.entity.monster.Evoker evoker)) {
            stopEvokerSummon(cast, true);
            handBackEvokerSummonTurn(cast);
            return;
        }
        boolean sameTurn = !ending && !finished && state.mob.isAlive() && !state.mob.isRemoved()
                && state.mob.level() == level && cast.actorId().toString().equals(queue.current())
                && cast.epoch() == turnEpoch() && isParticipant(state.mob);
        if (!sameTurn || !EvokerSummonBridge.stillInstalled(evoker, binding.goal())) {
            // The turn the summon was launched in is over, or the goal this action launched is no longer the one
            // installed: stop at once. A summon that never released charges nothing, and the children it never
            // committed are removed.
            Tactical.LOGGER.debug("[Tactical] evoker summon ended for {}: turn or goal no longer holds",
                    state.mob.getUUID());
            stopEvokerSummon(cast, true);
            handBackEvokerSummonTurn(cast);
            return;
        }
        // The borrowed pose is this encounter's countdown: under NoAI vanilla's own customServerAiStep never runs,
        // so the 100 tick gesture this launch started is counted here and cleared when it is over.
        EvokerSummonBridge.tickCastingPose(evoker);
        LivingEntity locked = binding.target();
        if (locked.isAlive() && !locked.isRemoved()) {
            evoker.getLookControl().setLookAt(locked, evoker.getMaxHeadYRot(), evoker.getMaxHeadXRot());
            evoker.getLookControl().tick();
        }
        boolean targetHolds = evokerSummonTargetHolds(state, locked, cast.targetId())
                && (evokerSummonPendingStart || evoker.getTarget() == locked);
        boolean cellsHold = evokerSummonCellsHold(evoker, locked);
        if (!targetHolds || !cellsHold) {
            // The opponent this summon was planned against is gone, hides, is no longer opposed or left the
            // battlefield, or the caster no longer stands on the floor it was planned on: a spell is never re-aimed
            // at somebody else, and nothing was released, so nothing is charged.
            Tactical.LOGGER.debug("[Tactical] evoker summon abandoned for {}: the locked opponent or the ground it was "
                    + "planned on no longer holds", state.mob.getUUID());
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_EVOKER_SUMMON_CANCELLED,
                    BattleText.name(state.mob)));
            stopEvokerSummon(cast, true);
            handBackEvokerSummonTurn(cast);
            return;
        }
        if (cast.chargeExpired(ticks)) {
            // The abnormal ceiling: a goal that stopped advancing must not hold the turn forever. It is above the
            // native warmup with slack, so it can never shorten a real charge.
            Tactical.LOGGER.warn("[Tactical] evoker summon did not release within {} ticks; ending it for {}",
                    EvokerSummonCast.CHARGE_DEADLINE_TICKS, state.mob.getUUID());
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_EVOKER_SUMMON_CANCELLED,
                    BattleText.name(state.mob)));
            stopEvokerSummon(cast, true);
            handBackEvokerSummonTurn(cast);
            return;
        }
        if (state.ap < cast.price()) {
            // The frozen quote is re-checked before the release: a body that can no longer pay does not summon a paid
            // batch, and nothing is charged.
            Tactical.LOGGER.warn("[Tactical] evoker summon became unaffordable for {}; ending it before release",
                    state.mob.getUUID());
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_EVOKER_SUMMON_CANCELLED,
                    BattleText.name(state.mob)));
            stopEvokerSummon(cast, true);
            handBackEvokerSummonTurn(cast);
            return;
        }
        if (!evokerGoalTickDue(evoker)) return;
        if (evokerSummonPendingStart) {
            boolean started;
            try {
                started = EvokerSummonBridge.start(evoker, binding.goal(), locked);
            } catch (RuntimeException failure) {
                Tactical.LOGGER.error("[Tactical] native evoker summon could not start for {}", evoker.getUUID(),
                        failure);
                started = false;
            }
            boolean launchHolds = started && evokerSummonCast == cast && evokerSummonBinding == binding
                    && enemies.get(cast.actorId()) == state && !finished && !ending
                    && state.mob.isAlive() && !state.mob.isRemoved()
                    && cast.actorId().toString().equals(queue.current()) && cast.epoch() == turnEpoch()
                    && evoker.getTarget() == locked
                    && EvokerSummonBridge.stillInstalled(evoker, binding.goal());
            if (!launchHolds) {
                if (evoker.getTarget() == locked) evoker.setTarget(binding.previousTarget());
                journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_EVOKER_SUMMON_CANCELLED,
                        BattleText.name(state.mob)));
                stopEvokerSummon(cast, true);
                handBackEvokerSummonTurn(cast);
                return;
            }
            evokerSummonPendingStart = false;
            if (DeveloperTrace.enabled()) {
                Tactical.LOGGER.info("[Tactical] dev-trace evoker summon start session={} tick={} uuid={} parity={} "
                                + "warmup={} firstFrameSameTick=true", session.sessionId(), ticks, state.mob.getUUID(),
                        (evoker.tickCount + evoker.getId()) % 2, EvokerSummonBridge.spellWarmup(evoker));
            }
        }
        EvokerSummonBridge.Receipt receipt = EvokerSummonBridge.tick(evoker, binding.goal(), locked,
                evokerSummonSink(cast, state, evoker));
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace evoker summon frame session={} tick={} uuid={} warmup={} "
                            + "free={} outcome={} offered={} accepted={} placements={}", session.sessionId(), ticks,
                    state.mob.getUUID(), EvokerSummonBridge.spellWarmup(evoker), participantCap - hostileCount(),
                    receipt.outcome(), receipt.offered(), receipt.accepted(), receipt.placements().size());
        }
        switch (receipt.outcome()) {
            case CHARGING -> {
                // Still charging: the native warmup counted down by one goal tick.
            }
            case RELEASED -> settleEvokerSummonRelease(state, cast, receipt);
            case FAILED, ABORTED, REENTERED, NOT_INSTALLED -> {
                // An uncommittable batch: the withdrawal comes first, then the exact children this release already
                // admitted are removed, and nothing is charged. This own turn is never retried.
                Tactical.LOGGER.warn("[Tactical] evoker summon of {} abandoned as {} (offered={}, accepted={}); "
                                + "charging nothing", state.mob.getUUID(), receipt.outcome(), receipt.offered(),
                        receipt.accepted());
                journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_EVOKER_SUMMON_CANCELLED,
                        BattleText.name(state.mob)));
                stopEvokerSummon(cast, true);
                handBackEvokerSummonTurn(cast);
            }
        }
    }

    /** Whether that child is still exactly the roster unit this encounter registered and the queue holds. */
    private boolean summonChildRegistered(net.minecraft.world.entity.monster.Vex child) {
        if (child == null || child.isRemoved() || !child.isAlive() || child.level() != level) return false;
        EnemyState state = enemies.get(child.getUUID());
        if (state == null || state.mob != child) return false;
        if (level.getEntity(child.getUUID()) != child) return false;
        if (BattleManager.findFor(child.getUUID()) != this) return false;
        return queue.order().contains(child.getUUID().toString());
    }

    /**
     * The locked opponent of one summon, re-proved from the live world.
     *
     * <p>The same answer is used every driven tick and once more at the commit, so an opponent that left, died or
     * stopped being opposed inside the native callback cannot be charged for.</p>
     */
    private boolean evokerSummonTargetHolds(EnemyState state, LivingEntity locked, UUID expectedTarget) {
        if (state == null || locked == null || expectedTarget == null) return false;
        EnemyState live = enemies.get(state.mob.getUUID());
        if (live == null || live != state) return false;
        if (!expectedTarget.equals(locked.getUUID())) return false;
        if (!locked.isAlive() || locked.isRemoved() || locked.level() != level) return false;
        return isParticipant(locked) && opposed(state.mob, locked);
    }

    /** Both bodies of one summon really inside this battlefield, on the floor it was planned from. */
    private boolean evokerSummonCellsHold(net.minecraft.world.entity.monster.Evoker evoker, LivingEntity locked) {
        if (evoker == null || locked == null) return false;
        return zone.contains(cellOf(evoker)) && zone.contains(cellOf(locked))
                && evokerStandsOnRealFloor(evoker);
    }

    /**
     * Settle the one release: the frozen price is committed for a batch that really registered at least one child.
     *
     * <p>The whole batch is re-proved immediately before the deduction - the same running summon, the exact bound
     * bodies and goal, the same own turn and epoch, at least one child really admitted and a balance that can still
     * pay - and only a successful deduction closes the settlement as paid. Vanilla's own placement events are replayed
     * here, after the money, and only for the exact children this settlement kept. A batch that cannot pay is
     * withdrawn and its children removed in the same tick, so no free child is ever left behind.</p>
     */
    private void settleEvokerSummonRelease(EnemyState state, EvokerSummonCast cast,
                                           EvokerSummonBridge.Receipt receipt) {
        if (!cast.release(ticks)) return;
        EvokerCastBinding binding = evokerSummonBinding;
        if (binding != null) {
            try {
                EvokerSummonBridge.stop(binding.actor(), binding.goal());
            } catch (RuntimeException failure) {
                Tactical.LOGGER.error("[Tactical] the native summon goal of {} failed to stop after its release",
                        state.mob.getUUID(), failure);
            }
        }
        int cost = cast.price();
        // The commit re-proves the same facts every driven tick proved, and it proves the batch itself once more:
        // every child this release registered still has to be the same live entity, in this exact roster entry, under
        // this encounter's own claim and inside the real turn queue. A batch that any synchronous callback made
        // incomplete is not a batch this encounter may charge for.
        boolean batchComplete = !evokerSummons.isEmpty();
        for (net.minecraft.world.entity.monster.Vex child : evokerSummons) {
            if (!summonChildRegistered(child)) {
                batchComplete = false;
                break;
            }
        }
        boolean bindingGone = binding == null || binding.actor() != state.mob;
        boolean payable = !cast.closed() && !finished && !ending
                && evokerSummonCast == cast && evokerSummonBinding == binding && !bindingGone
                && state.mob.isAlive() && !state.mob.isRemoved()
                && state.mob.level() == level && BattleManager.findFor(state.mob.getUUID()) == this
                && level.getEntity(state.mob.getUUID()) == state.mob
                && cast.actorId().toString().equals(queue.current()) && cast.epoch() == turnEpoch()
                && EvokerSummonBridge.stillInstalled((net.minecraft.world.entity.monster.Evoker) state.mob,
                        binding.goal())
                && evokerSummonTargetHolds(state, binding.target(), cast.targetId())
                && batchComplete && state.ap >= cost;
        if (payable) {
            state.ap -= cost;
            state.paidActions++;
            cast.commit(true);
            // The children are this encounter's now: their marks stay, their roster seats stay and their own native
            // limited life keeps running from the lifetime vanilla gave them.
            for (net.minecraft.world.entity.monster.Vex child : evokerSummons) {
                if (!summonedVexes.contains(child)) summonedVexes.add(child);
            }
            journal.record("attack", BattleText.translatable(BattleText.KEY_ATTACK_EVOKER_SUMMON,
                    BattleText.name(state.mob), BattleText.literal(Integer.toString(evokerSummons.size()))));
            java.util.Set<UUID> committedChildren = new java.util.HashSet<>();
            for (net.minecraft.world.entity.monster.Vex child : evokerSummons) {
                committedChildren.add(child.getUUID());
            }
            EvokerSummonBridge.announcePlacements(level, receipt, committedChildren::contains);
        } else {
            // Nothing of this release may stay if it could not be paid for: withdraw, remove, charge nothing.
            cast.commit(false);
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_EVOKER_SUMMON_CANCELLED,
                    BattleText.name(state.mob)));
            if (!evokerSummons.isEmpty()) {
                Tactical.LOGGER.error("[Tactical] evoker summon of {} could not be settled (ap={}, cost={}, "
                                + "children={}, complete={}); withdrawing and removing the batch", state.mob.getUUID(),
                        state.ap, cost, evokerSummons.size(), batchComplete);
            }
        }
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace evoker summon released session={} tick={} uuid={} offered={} "
                            + "accepted={} placements={} payable={} committed={} cost={} ap={} paid={}",
                    session.sessionId(), ticks, state.mob.getUUID(), receipt.offered(), receipt.accepted(),
                    receipt.placements().size(), payable, cast.committed(), cost, state.ap, state.paidActions);
        }
        // The cast is over either way: committed children live on as roster units, an uncommitted batch is removed.
        stopEvokerSummon(cast, !cast.committed());
        sendState();
        handBackEvokerSummonTurn(cast);
    }

    /**
     * Hand the turn back on, but only when it is still this summon's own turn.
     *
     * <p>A listener inside the native release may have ended the encounter or moved the queue past this actor before
     * the drive returned, and withdrawing a summon must never consume the next actor's own turn.</p>
     */
    private void handBackEvokerSummonTurn(EvokerSummonCast cast) {
        if (cast == null || finished || ending) return;
        if (cast.epoch() != turnEpoch()) return;
        if (!cast.actorId().toString().equals(queue.current())) return;
        advanceTurn();
    }

    /**
     * The encounter's own admission questions for each child of this running summon.
     *
     * <p>Asked before anything is created (the candidate's own column and zone), before the child may join the world
     * (the exact native birth point, the real static body box at it, the live seat count on the caster's own side and
     * the caster's own still valid standing) and after the world really registered it (the ordinary admission
     * transaction, one queue entry and its own resources, re-proved once more after every synchronous callback
     * returned). A candidate this encounter could not mark is never placed at all, and a batch whose mark could not be
     * written is abandoned as a whole.</p>
     */
    private EvokerSummonBridge.SummonSink evokerSummonSink(EvokerSummonCast cast, EnemyState state,
            net.minecraft.world.entity.monster.Evoker evoker) {
        return new EvokerSummonBridge.SummonSink() {
            @Override
            public boolean candidateAllowed(BlockPos candidate) {
                // The pre-create gate: this candidate's own column and zone, asked before the entity is created and
                // therefore before the difficulty roll, the owner and the lifetime are written.
                if (!cast.active() || evokerSummonCast != cast) return false;
                if (candidate == null) return false;
                if (candidate.getY() < level.getMinBuildHeight() || candidate.getY() >= level.getMaxBuildHeight()) {
                    return false;
                }
                if (!AmphibiousMovement.loaded(level, candidate)) return false;
                if (!zone.contains(new GridPos(candidate.getX(), candidate.getY(), candidate.getZ()))) return false;
                // The candidate block itself has to be part of a loaded column, which the birth box below proves
                // again; asking here keeps an unloaded column from being read at all.
                return level.hasChunkAt(candidate);
            }

            @Override
            public void created(net.minecraft.world.entity.monster.Vex vex, BlockPos candidate) {
                // Marked before it can join: from this instant the body is battle-transient, so a child that joins
                // and is then abandoned can still be found and removed, and no save can keep it. A candidate whose
                // exact mark could not be written is never added - and because nobody could prove it, the whole
                // batch is abandoned instead of being partly committed.
                if (vex == null) return;
                if (!(vex instanceof com.tactical.neoforge.battle.TacticalSummonedVexAccess marked)) {
                    summonMarkFailed = true;
                    Tactical.LOGGER.error("[Tactical] a summon candidate of {} carries no mark seam",
                            state.mob.getUUID());
                    return;
                }
                try {
                    marked.tactical$bindSummonMark(session.sessionId());
                } catch (RuntimeException failure) {
                    summonMarkFailed = true;
                    Tactical.LOGGER.error("[Tactical] could not mark a summon candidate of {}",
                            state.mob.getUUID(), failure);
                    return;
                }
                if (candidate == null) {
                    summonMarkFailed = true;
                    Tactical.LOGGER.error("[Tactical] a summon candidate of {} has no provable birth point",
                            state.mob.getUUID());
                    return;
                }
                // The exact native birth this candidate was decided for, kept until the child is placed.
                // The exact native birth this candidate was decided for, kept until the child is placed. Vanilla's
                // own moveTo(BlockPos) uses getBottomCenter() - the block's bottom centre - so that is the feet point
                // this encounter proves, not the block's middle.
                summonBirths.put(vex, candidate.getBottomCenter());
                evokerSummonPending.add(vex);
            }

            @Override
            public boolean admit(net.minecraft.world.entity.monster.Vex vex) {
                // The live re-checks, at the very moment the native body is about to add this child: the same cast,
                // the same caster, a real free seat on that caster's side, an owned claim that belongs to nobody yet,
                // the exact native birth point, and a real body box the world holds there.
                if (vex == null || !cast.active() || evokerSummonCast != cast) return false;
                if (summonMarkFailed || !isEncounterSummon(vex)) return false;
                if (!summonBirths.containsKey(vex)) return false;
                EnemyState live = enemies.get(cast.actorId());
                if (live == null || live != state) return false;
                if (finished || ending || !live.mob.isAlive() || live.mob.isRemoved() || live.mob.level() != level) {
                    return false;
                }
                if (BattleManager.findFor(live.mob.getUUID()) != ServerBattle.this) return false;
                if (level.getEntity(live.mob.getUUID()) != live.mob) return false;
                if (!isParticipant(live.mob)) return false;
                if (vex.getOwner() != live.mob) return false;
                if (vex.level() != level || vex.isRemoved() || !vex.isAlive()) return false;
                if (enemies.containsKey(vex.getUUID())) return false;
                if (BattleManager.findFor(vex.getUUID()) != null) return false;
                if (!summonSeatFree(live)) return false;
                return summonBirthBoxHolds(vex, summonBirths.get(vex));
            }

            @Override
            public boolean birthBoxHolds(net.minecraft.world.entity.monster.Vex vex) {
                return summonBirthBoxHolds(vex, summonBirths.get(vex));
            }
            @Override
            public boolean accepted(net.minecraft.world.entity.monster.Vex vex) {
                if (vex == null) return false;
                if (!cast.active() || evokerSummonCast != cast) {
                    // A listener may have ended this cast before the world returned; such a child must never be
                    // appended to a batch that no longer owns anything.
                    evokerSummonPending.remove(vex);
                    summonBirths.remove(vex);
                    admitResidue(vex);
                    return false;
                }
                Vec3 birth = summonBirths.get(vex);
                if (birth == null || !summonSeatFree(state)) {
                    evokerSummonPending.remove(vex);
                    admitResidue(vex);
                    return false;
                }
                GridPos cell = new GridPos(Mth.floor(birth.x), Mth.floor(birth.y), Mth.floor(birth.z));
                EnemyState admitted;
                try {
                    admitted = ServerBattle.this.admit(vex, cell, birth, state.side, true);
                } catch (RuntimeException failure) {
                    // An exception inside the admission callback makes this batch uncommittable: the controller
                    // reports ABORTED/FAILED and withdraws everything, so nothing of it is ever charged.
                    if (!enemies.containsKey(vex.getUUID())) BattleManager.releaseActor(ServerBattle.this, vex.getUUID());
                    evokerSummonPending.remove(vex);
                    summonBirths.remove(vex);
                    admitResidue(vex);
                    throw failure;
                }
                if (admitted == null) {
                    evokerSummonPending.remove(vex);
                    admitResidue(vex);
                    return false;
                }
                try {
                    queue.add(vex.getUUID().toString(), TacticalAttributes.chargeRate(vex, admitted.initiative));
                    refreshTacticalAttributes();
                } catch (RuntimeException failure) {
                    // The same rule for the queue and the attribute refresh: this unit is given back and the whole
                    // batch is abandoned, because a half-registered child is not a registered child.
                    dropSummonUnit(admitted);
                    evokerSummonPending.remove(vex);
                    summonBirths.remove(vex);
                    throw failure;
                }
                // Every synchronous callback the admission and the refresh ran has returned: the same running cast,
                // the same exact child and its live roster seat are re-proved once more before it counts.
                boolean holds = cast.active() && evokerSummonCast == cast && !finished && !ending
                        && enemies.get(cast.actorId()) == state && state.mob.isAlive() && !state.mob.isRemoved()
                        && level.getEntity(vex.getUUID()) == vex && !vex.isRemoved() && vex.isAlive()
                        && enemies.get(vex.getUUID()) == admitted && admitted.mob == vex
                        && BattleManager.findFor(vex.getUUID()) == ServerBattle.this
                        && queue.order().contains(vex.getUUID().toString());
                if (!holds) {
                    dropSummonUnit(admitted);
                    evokerSummonPending.remove(vex);
                    summonBirths.remove(vex);
                    summonMarkFailed = true;
                    Tactical.LOGGER.error("[Tactical] a summon of {} lost its registration inside the native callback",
                            state.mob.getUUID());
                    return false;
                }
                evokerSummonPending.remove(vex);
                summonBirths.remove(vex);
                evokerSummons.add(vex);
                evokerSummonUnits.add(admitted);
                cast.accept();
                if (DeveloperTrace.enabled()) {
                    Tactical.LOGGER.info("[Tactical] dev-trace evoker summon child session={} tick={} uuid={} "
                                    + "parent={} cell={} ap={} seatsLeft={}", session.sessionId(), ticks,
                            vex.getUUID(), state.mob.getUUID(), cell, admitted.ap,
                            state.side == BattleSide.PLAYER
                                    ? BattleParticipation.MAX_FRIENDLIES - friendlyCount()
                                    : participantCap - hostileCount());
                }
                return true;
            }

            @Override
            public void teamJoined(net.minecraft.world.entity.monster.Vex vex,
                                   net.minecraft.world.scores.PlayerTeam assigned,
                                   net.minecraft.world.scores.PlayerTeam previous) {
                // The exact membership vanilla wrote for this child, kept so an abandoned batch gives back exactly
                // that one entry and restores exactly the membership it replaced.
                if (vex == null) return;
                evokerSummonTeams.put(vex, new net.minecraft.world.scores.PlayerTeam[]{assigned, previous});
            }

            @Override
            public void refused(net.minecraft.world.entity.monster.Vex vex) {
                // The current candidate never became a roster unit: the ordinary residue path is what a body that
                // really joined before the world answered leaves behind, so it is used for both.
                if (vex != null) {
                    evokerSummonPending.remove(vex);
                    summonBirths.remove(vex);
                    evokerSummons.remove(vex);
                }
                admitResidue(vex);
            }

            @Override
            public boolean aborted() {
                if (summonMarkFailed) return true;
                EnemyState live = enemies.get(cast.actorId());
                if (live == null || live != state) return true;
                if (finished || ending || !cast.active()) return true;
                if (!live.mob.isAlive() || live.mob.isRemoved() || live.mob.level() != level) return true;
                if (BattleManager.findFor(live.mob.getUUID()) != ServerBattle.this) return true;
                return !isParticipant(live.mob);
            }
        };
    }

    /**
     * The real static body box of that child at the exact native birth point vanilla computed for it.
     *
     * <p>Nothing is moved to make a candidate fit: the born point is the point this encounter either takes or
     * refuses. The box is proved with the same static swept rule this encounter's own flight uses - world bounds,
     * world border, loaded columns first, then blocks, liquid, hazards, the battlefield and every other living body's
     * real box, the caster's included and the child itself excluded - so a child born inside a wall, a pool, a
     * hazard, the caster's own body or another unit is refused instead of being a body this encounter has to
     * explain later.</p>
     */
    private boolean summonBirthBoxHolds(net.minecraft.world.entity.monster.Vex vex, Vec3 birth) {
        if (vex == null || birth == null) return false;
        AABB box = BodyGeometry.bodyAt(vex, birth);
        if (box == null) return false;
        // The same static rule a flight leg is proved with: chunk/zone/border first, nothing read before that.
        if (box.minY < level.getMinBuildHeight() || box.maxY > level.getMaxBuildHeight()) return false;
        if (!level.getWorldBorder().isWithinBounds(box)) return false;
        if (!BodyGeometry.loaded(level, box)) return false;
        if (!BodyGeometry.boxInsideZone(box, zone::contains)) return false;
        // BodyGeometry.sliceClear is the encounter's own static sweep: blocks, liquid, every hazard, every other
        // living body's real box (this child is the excluded actor) and the battlefield boundary.
        return BodyGeometry.sliceClear(level, vex, birth, birth, zone::contains);
    }

    /**
     * Drop this candidate from the encounter without ever trusting a removal.
     *
     * <p>The mark is never withdrawn: it keeps this exact body out of any save and out of every other path's
     * recruitment for the rest of its life, so a removal that fails leaves a marked, harmless child rather than a
     * savable one. The team entry vanilla wrote for it goes back only where it is still exactly that entry, and only
     * after the entity itself was really removed.</p>
     */
    private void admitResidue(net.minecraft.world.entity.monster.Vex vex) {
        if (vex == null) return;
        summonBirths.remove(vex);
        summonedVexes.remove(vex);
        net.minecraft.world.scores.PlayerTeam[] teams = evokerSummonTeams.remove(vex);
        boolean removed = discardSummonChild(vex);
        if (teams != null) EvokerSummonBridge.giveBackTeamEntry(level, vex, teams[0], teams[1]);
        if (!removed && DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace a refused summon of this encounter is still in the world "
                    + "uuid={} marked=true", vex.getUUID());
        }
    }

    /** Remove one child this encounter summoned; the mark stays on the instance until the entity is really gone. */
    private boolean discardSummonChild(net.minecraft.world.entity.monster.Vex vex) {
        if (vex == null) return true;
        if (vex.isRemoved()) return true;
        try {
            // Authority is not withdrawn here on purpose: a saving rule released before a removal that could still
            // fail would leave a body this encounter can no longer name but the world would happily save.
            vex.discard();
            return true;
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] could not remove a summon of this encounter {}", vex.getUUID(), failure);
            return false;
        }
    }

    /**
     * Remove one uncommitted child from the roster, the queue and the world, giving nothing back to vanilla.
     *
     * <p>Every step is driven from that unit's exact state, and every step that can run a callback is isolated: a
     * target event that throws must not leave the rest of the batch registered. The team membership this cast really
     * wrote is restored from the snapshot taken <em>before</em> the entry is forgotten, and only after the entity was
     * really removed - a native removal of the body itself is what clears the current membership on the server's
     * scoreboard.</p>
     */
    private void dropSummonUnit(EnemyState state) {
        if (state == null || state.mob == null) return;
        Mob body = state.mob;
        net.minecraft.world.scores.PlayerTeam[] teams = null;
        if (body instanceof net.minecraft.world.entity.monster.Vex vex) {
            teams = evokerSummonTeams.get(vex);
            evokerSummons.remove(vex);
            summonedVexes.remove(vex);
            summonBirths.remove(vex);
        }
        enemies.remove(body.getUUID());
        queue.remove(body.getUUID().toString());
        try {
            terrainFall.end(body.getUUID());
            BattleEffects.forget(body);
            motion.release(body.getUUID());
            ai.remove(body);
            BattleManager.releaseActor(this, body.getUUID());
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] could not detach a summon of this encounter cleanly {}",
                    body.getUUID(), failure);
        }
        try {
            body.setTarget(null);
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] could not clear the target of a summon of this encounter {}",
                    body.getUUID(), failure);
        }
        if (body instanceof net.minecraft.world.entity.monster.Vex vex) {
            evokerSummonTeams.remove(vex);
            boolean removed = discardSummonChild(vex);
            if (removed && teams != null) {
                EvokerSummonBridge.giveBackTeamEntry(level, vex, teams[0], teams[1]);
            }
        }
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace evoker summon withdrawn session={} tick={} uuid={}",
                    session.sessionId(), ticks, body.getUUID());
        }
    }

    /**
     * End this encounter's summon, wherever the exit came from. Detach first, roster second, entities third.
     *
     * <p>The order is the whole point: the controller stops owning the cast before anything it holds is touched, so a
     * listener this cleanup triggers can never re-enter it; the exact children this release admitted leave the roster
     * before their entities are removed; and no child is ever unmarked, so a removal that fails leaves a
     * battle-transient body instead of a savable one.</p>
     *
     * @param discard whether the exact children and candidates this summon produced must also be removed now
     */
    private void stopEvokerSummon(EvokerSummonCast cast, boolean discard) {
        if (cast == null || evokerSummonCast != cast) return;
        // A settled, paid batch can never be undone from here: the children of a committed summon outlive any later
        // exit of their caster, so a placement listener that ends the parent may not take them with it.
        if (cast.committed()) discard = false;
        EvokerCastBinding binding = evokerSummonBinding;
        evokerSummonCast = null;
        evokerSummonBinding = null;
        cast.end();
        java.util.List<net.minecraft.world.entity.monster.Vex> batch = new ArrayList<>(evokerSummons);
        batch.addAll(evokerSummonPending);
        java.util.List<EnemyState> units = new ArrayList<>(evokerSummonUnits);
        evokerSummons.clear();
        evokerSummonPending.clear();
        evokerSummonUnits.clear();
        evokerSummonPendingStart = false;
        summonBirths.clear();
        if (discard) {
            for (EnemyState unit : units) dropSummonUnit(unit);
            for (net.minecraft.world.entity.monster.Vex child : batch) admitResidue(child);
        } else {
            // A committed batch keeps its children and their native team membership; only the transient bookkeeping
            // of the cast goes.
            evokerSummonTeams.clear();
        }
        if (binding == null) return;
        net.minecraft.world.entity.monster.Evoker actor = binding.actor();
        try {
            EvokerSummonBridge.stop(actor, binding.goal());
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] the native summon goal of {} failed to stop after its cast",
                    actor.getUUID(), failure);
        } finally {
            EvokerSummonBridge.clearSpellPose(actor);
            // The borrowed target goes back only when this body still holds the very target this summon wrote.
            try {
                if (actor.getTarget() == binding.target()) actor.setTarget(binding.previousTarget());
            } catch (RuntimeException failure) {
                Tactical.LOGGER.error("[Tactical] could not give the target of {} back after its summon",
                        actor.getUUID(), failure);
            }
        }
    }

    /**
     * End this encounter's summon for that exact body, wherever the exit came from.
     *
     * <p>Takes the body itself, not its id: the death scan and the roster exit both release a unit <em>after</em>
     * removing its roster entry, so a lookup by id would find nothing and quietly leave the batch running.</p>
     */
    private void dropEvokerSummonFor(Mob actor) {
        EvokerSummonCast cast = evokerSummonCast;
        if (cast == null || actor == null) return;
        EvokerCastBinding binding = evokerSummonBinding;
        if (binding != null && binding.actor() != actor) return;
        if (binding == null && !cast.actorId().equals(actor.getUUID())) return;
        stopEvokerSummon(cast, true);
    }

    /** End the running summon using whatever object this encounter still holds. */
    private void dropEvokerSummonOnExit() {
        EvokerSummonCast cast = evokerSummonCast;
        if (cast == null) return;
        Mob actor = evokerSummonBinding != null ? evokerSummonBinding.actor() : null;
        stopEvokerSummon(cast, true);
        if (actor instanceof net.minecraft.world.entity.monster.Evoker evoker) {
            EvokerSummonBridge.clearCastState(evoker);
        }
    }

    // ------------------------------------------------------------------
    // vex charge: one native flight, driven frame by frame
    // ------------------------------------------------------------------

    /** Whether this encounter is currently flying a native vex charge. */
    private boolean vexChargeBusy() {
        return vexCharge != null;
    }

    /**
     * Quoted price of one charge this own turn, or 0 for a body whose real charge goal cannot be reached.
     *
     * <p>The base price is configuration; the surcharge is this actor's own count of successful paid actions, exactly
     * like every other main action. The same number is frozen into the flight, so planning, admission and the one
     * take-off can never disagree.</p>
     */
    private int vexChargeCost(EnemyState state) {
        if (state == null || !(state.mob instanceof net.minecraft.world.entity.monster.Vex vex)) return 0;
        if (state.mob.getType() != EntityType.VEX) return 0;
        if (VexChargeBridge.installedGoal(vex) == null) return 0;
        return quote(intConfig(TacticalConfig.INSTANCE.vexChargeApCost,
                BattleRules.VEX_CHARGE_COST), state.paidActions);
    }

    /**
     * Whether that exact body may really launch its one native charge right now.
     *
     * <p>Every gate at one moment: the exact vanilla vex type and a captured native charge goal, the acting turn with
     * nothing in flight and no charge already running, this own turn's one-charge quota unused, an affordable frozen
     * quote, a locked opposed opponent at more than two and at most eight blocks of real distance, both bodies inside
     * this battlefield, and an open three-dimensional channel to the first point where this body's own box would
     * really touch the opponent. A refusal leaves the world exactly as it was.</p>
     */
    private boolean vexChargeReady(EnemyState state) {
        if (state == null || vexCharge != null || finished || ending) return false;
        if (state.mob.getType() != EntityType.VEX) return false;
        if (!(state.mob instanceof net.minecraft.world.entity.monster.Vex vex)) return false;
        if (VexChargeBridge.installedGoal(vex) == null) return false;
        if (!isActorTurn(state.mob) || isBusy()) return false;
        // One charge per own turn: the epoch it was last launched in cannot be the epoch it is planned in now.
        if (state.vexChargeEpoch == turnEpoch()) return false;
        int cost = vexChargeCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        LivingEntity opponent = actionOpponent(state);
        if (opponent == null || !opponent.isAlive() || opponent.isRemoved() || opponent.level() != level) return false;
        if (!isParticipant(opponent) || !opposed(state.mob, opponent)) return false;
        if (!zone.contains(cellOf(vex)) || !zone.contains(cellOf(opponent))) return false;
        double distance = vex.position().distanceTo(opponent.position());
        if (distance <= BattleRules.VEX_CHARGE_MIN_RANGE || distance > BattleRules.VEX_CHARGE_MAX_RANGE) return false;
        return vexChargeChannelClear(vex, opponent);
    }

    /**
     * Whether this body can really reach the first contact point through open air.
     *
     * <p>Resolved along the same ray the native goal aims down - this body's own position to the opponent's eyes -
     * and stopped at the first sample where the two real body boxes would touch: what has to be open is the way to
     * that contact, never the room behind the opponent. The same sweep proof the flight itself uses is asked here,
     * so planning and execution cannot disagree about the channel.</p>
     */
    private boolean vexChargeChannelClear(net.minecraft.world.entity.monster.Vex vex, LivingEntity target) {
        Vec3 from = vex.position();
        Vec3 eyes = target.getEyePosition();
        Vec3 direction = eyes.subtract(from);
        double length = direction.length();
        if (length <= 1.0E-6D) return false;
        Vec3 unit = direction.scale(1.0D / length);
        if (BodyGeometry.bodyAt(vex, from) == null) return false;
        AABB victim = target.getBoundingBox();
        // The channel is proved leg by leg up to the first sample whose whole body box really touches the opponent,
        // and that last leg is included: the 0.2 blocks before the contact are part of the way there. Nothing behind
        // the opponent is asked about, and the whole channel stays inside this charge's own reach from its start.
        double limit = Math.min(length, BattleRules.VEX_CHARGE_MAX_RANGE);
        double step = 0.2D;
        Vec3 previous = from;
        for (double travelled = step; ; travelled += step) {
            double at = Math.min(travelled, limit);
            Vec3 point = from.add(unit.scale(at));
            if (!vexChargeSweepAllowed(vex, previous, point, target)) return false;
            AABB box = BodyGeometry.bodyAt(vex, point);
            if (box == null) return false;
            if (box.intersects(victim)) return true;
            if (at >= limit) return false;
            previous = point;
        }
    }

    /**
     * The real swept body of this flight between those feet, as this battlefield holds it.
     *
     * <p>Chunk columns and the battlefield first, then solid blocks, every liquid, every hazard and every other
     * living body's real box. The one body this flight may enter is the opponent it is aimed at, and only for the
     * single native contact at the end of it - every other unit, member or bystander, is a collision.</p>
     */
    private boolean vexChargeSweepAllowed(net.minecraft.world.entity.monster.Vex vex, Vec3 from, Vec3 to,
                                          LivingEntity target) {
        AABB box = BodyGeometry.swept(vex, from, to);
        if (box == null) return false;
        if (box.minY < level.getMinBuildHeight() || box.maxY > level.getMaxBuildHeight()) return false;
        if (!level.getWorldBorder().isWithinBounds(box)) return false;
        if (!BodyGeometry.loaded(level, box)) return false;
        if (!BodyGeometry.boxInsideZone(box, zone::contains)) return false;
        // Real block collisions only: the world's own collision query for this body, so a collidable opponent is never
        // counted once as a block and once as a body.
        if (!blockCollisionsEmpty(vex, box)) return false;
        if (BodyGeometry.wetted(level, box)) return false;
        if (BodyGeometry.hazardous(level, box)) return false;
        return level.getEntities(vex, box, other -> other != target && !other.isSpectator() && other.isAlive()
                && (other instanceof LivingEntity || other.canBeCollidedWith())).isEmpty();
    }

    /** Whether no block shape really collides with that whole body box. */
    private boolean blockCollisionsEmpty(net.minecraft.world.entity.Entity body, AABB box) {
        for (net.minecraft.world.phys.shapes.VoxelShape shape : level.getBlockCollisions(body, box)) {
            if (!shape.isEmpty()) return false;
        }
        return true;
    }

    /**
     * Start that body's own native charge: point it at the locked opponent, start the goal vanilla installed, charge
     * nothing yet.
     *
     * <p>Nothing is invented here. The target is set through the native setter and re-read afterwards, the goal is the
     * exact object captured from that body's own constructor, and the wanted eye point, the acceleration, the charge
     * pose and sound and the native body-box contact are all vanilla's. The frozen price is only committed by the
     * first legal real displacement of the flight.</p>
     *
     * @return true when this own turn now owns a running native charge
     */
    private boolean startVexCharge(EnemyState state) {
        if (!vexChargeReady(state)) return false;
        net.minecraft.world.entity.monster.Vex vex = (net.minecraft.world.entity.monster.Vex) state.mob;
        LivingEntity target = actionOpponent(state);
        if (target == null) return false;
        int cost = vexChargeCost(state);
        if (cost <= 0 || state.ap < cost) return false;
        net.minecraft.world.entity.ai.goal.Goal goal = VexChargeBridge.installedGoal(vex);
        if (goal == null) return false;
        LivingEntity borrowed = vex.getTarget();
        long epoch = turnEpoch();
        boolean started;
        try {
            started = VexChargeBridge.start(vex, goal, target);
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] native vex charge could not start for {}", vex.getUUID(), failure);
            started = false;
        }
        // The native setter and the goal's own start may have run listeners: the launch only counts if this very
        // turn, this very body, this very goal object and this very opponent still hold afterwards.
        boolean launchHolds = started && !finished && !ending && state.mob.isAlive() && !state.mob.isRemoved()
                && state.mob.level() == level && state.mob.getUUID().toString().equals(queue.current())
                && epoch == turnEpoch() && isParticipant(state.mob) && vex.getTarget() == target
                && VexChargeBridge.stillInstalled(vex, goal);
        if (!launchHolds) {
            if (vex.getTarget() == target) vex.setTarget(borrowed);
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_NO_VEX_CHARGE,
                    BattleText.name(state.mob)));
            sendState();
            return false;
        }
        vexCharge = new VexChargeCast(state.mob.getUUID(), target.getUUID(), epoch, cost, ticks);
        vexChargeBinding = new VexChargeBinding(vex, goal, target, borrowed, vex.position());
        vexChargeLastLegalFeet = vex.position();
        vexChargeVelocity = Vec3.ZERO;
        state.vexChargeEpoch = epoch;
        // The flight owns the body for its whole duration: no navigation, no inherited velocity, no fall.
        state.mob.getNavigation().stop();
        state.mob.setDeltaMovement(Vec3.ZERO);
        state.mob.fallDistance = 0.0F;
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_VEX_CHARGE,
                BattleText.name(state.mob), BattleText.name(target)));
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace vex charge launch session={} tick={} uuid={} target={} cost={} "
                            + "ap={} epoch={} distance={} feet={}", session.sessionId(), ticks, state.mob.getUUID(),
                    target.getUUID(), cost, state.ap, epoch, vex.position().distanceTo(target.position()),
                    vex.position());
        }
        sendState();
        return true;
    }

    /**
     * Advance the running charge by exactly one real native frame: the slide controller, the native travel and the
     * goal's own contact branch, in vanilla's own effective order.
     *
     * <p>The charge holds the turn ({@link #isBusy()} reports it), so nothing else is planned while it flies. Every
     * frame re-proves the same facts the launch proved - the session and turn generation, the exact bound opponent
     * and body, that the very goal object this action launched is still the one installed, both bodies inside the
     * battlefield - and every frame's own displacement is proved before the body may move. The price is committed
     * once, by the first legal real displacement; a flight interrupted afterwards keeps it, and a charge refused
     * before it left its own feet costs nothing.</p>
     */
    private void tickVexCharge() {
        VexChargeCast cast = vexCharge;
        if (cast == null) return;
        VexChargeBinding binding = vexChargeBinding;
        EnemyState state = enemies.get(cast.actorId());
        if (state == null || binding == null || state.mob != binding.actor()
                || !(state.mob instanceof net.minecraft.world.entity.monster.Vex vex)) {
            abandonVexCharge(cast, true);
            handBackVexChargeTurn(cast);
            return;
        }
        boolean sameTurn = !ending && !finished && state.mob.isAlive() && !state.mob.isRemoved()
                && state.mob.level() == level && cast.actorId().toString().equals(queue.current())
                && cast.epoch() == turnEpoch() && isParticipant(state.mob);
        LivingEntity target = binding.target();
        boolean targetHolds = target.isAlive() && !target.isRemoved() && target.level() == level
                && target.getUUID().equals(cast.targetId()) && isParticipant(target)
                && opposed(state.mob, target);
        if (!sameTurn || !targetHolds || vex.getTarget() != target
                || !VexChargeBridge.stillInstalled(vex, binding.goal())) {
            // The turn the charge was launched in is over, the opponent left, the native target no longer reads it,
            // or the goal this action launched is no longer the one installed: give it up at once and hand the turn
            // back. A charge is never re-aimed at somebody else and never continues on a replacement goal.
            Tactical.LOGGER.debug("[Tactical] vex charge ended for {}: turn, target or goal no longer holds",
                    state.mob.getUUID());
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_VEX_CHARGE_CANCELLED,
                    BattleText.name(state.mob)));
            abandonVexCharge(cast, true);
            handBackVexChargeTurn(cast);
            return;
        }
        if (motionOwns(state.mob.getUUID())) {
            // Some forced displacement already owns this body: the charge gives it up and leaves the body exactly
            // where that other authority really put it.
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_VEX_CHARGE_CANCELLED,
                    BattleText.name(state.mob)));
            abandonVexCharge(cast, true);
            handBackVexChargeTurn(cast);
            return;
        }
        if (cast.expired(ticks)) {
            Tactical.LOGGER.warn("[Tactical] vex charge did not settle within {} ticks; ending it for {}",
                    VexChargeCast.MAX_TICKS, state.mob.getUUID());
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_VEX_CHARGE_CANCELLED,
                    BattleText.name(state.mob)));
            abandonVexCharge(cast, true);
            handBackVexChargeTurn(cast);
            return;
        }
        if (!cast.tookOff() && state.ap < cast.price()) {
            // A flight that has not left its own feet yet and cannot pay does not take off, and nothing is charged.
            Tactical.LOGGER.warn("[Tactical] vex charge became unaffordable for {}; ending it before take-off",
                    state.mob.getUUID());
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_VEX_CHARGE_CANCELLED,
                    BattleText.name(state.mob)));
            abandonVexCharge(cast, true);
            handBackVexChargeTurn(cast);
            return;
        }
        VexChargeBridge.Frame frame = VexChargeBridge.frame(vex, binding.goal(), vexChargeVelocity,
                vexChargeSink(state, cast, vex, binding));
        if (vexCharge != cast || vexChargeBinding != binding) return;
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace vex charge frame session={} tick={} uuid={} outcome={} moved={} "
                            + "refused={} tookOff={} paid={} contact={} landed={}", session.sessionId(), ticks,
                    state.mob.getUUID(), frame.outcome(), frame.moved(), frame.refused(), cast.tookOff(),
                    cast.paid(), frame.hurtAttempted(), frame.hurtLanded());
        }
        if (frame.outcome() != VexChargeBridge.Outcome.FRAME) {
            Tactical.LOGGER.warn("[Tactical] ending vex charge of {} after native frame outcome {}",
                    state.mob.getUUID(), frame.outcome());
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_VEX_CHARGE_CANCELLED,
                    BattleText.name(state.mob)));
            abandonVexCharge(cast, true);
            handBackVexChargeTurn(cast);
            return;
        }
        // The native velocity of this frame is the encounter's own command state: the body itself carries none.
        vexChargeVelocity = frame.velocity();
        if (!cast.paid() && cast.tookOff()) {
            // The take-off could not be paid for inside this very frame: the flight is given up at once, the body
            // goes back to the feet this frame started from, and no contact of it is ever allowed.
            Tactical.LOGGER.error("[Tactical] vex charge of {} took off without its price; giving it up",
                    state.mob.getUUID());
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_VEX_CHARGE_CANCELLED,
                    BattleText.name(state.mob)));
            abandonVexCharge(cast, true);
            handBackVexChargeTurn(cast);
            return;
        }
        if (cast.hurtAttempted()) {
            // The one native contact happened: the body converges to the last feet that were really its own alone,
            // then this charge ends. A real hit keeps the price, a refused one already kept nothing.
            settleVexCharge(state, cast, frame.hurtLanded());
            return;
        }
        if (frame.refused()) {
            // The requested sweep was refused: before take-off that is a free refusal, after it the flight is
            // interrupted but the take-off it already made is never refunded.
            Tactical.LOGGER.debug("[Tactical] vex charge of {} was refused a real displacement at {}",
                    state.mob.getUUID(), vex.position());
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_VEX_CHARGE_CANCELLED,
                    BattleText.name(state.mob)));
            abandonVexCharge(cast, true);
            handBackVexChargeTurn(cast);
            return;
        }
        if (cast.tookOff() && !vex.isCharging()) {
            // The native goal stopped continuing on its own (its own target or its charge flag): the flight is over,
            // what it already paid for is kept, and an interrupted flight is published as one.
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_VEX_CHARGE_CANCELLED,
                    BattleText.name(state.mob)));
            abandonVexCharge(cast, false);
            handBackVexChargeTurn(cast);
        }
    }

    /** The locked opponent of one charge, re-proved from the live world at the one commit and at every frame. */
    private boolean vexChargeTargetHolds(EnemyState state, LivingEntity locked, UUID expectedTarget) {
        if (state == null || locked == null || expectedTarget == null) return false;
        EnemyState live = enemies.get(state.mob.getUUID());
        if (live == null || live != state) return false;
        if (!expectedTarget.equals(locked.getUUID())) return false;
        if (!locked.isAlive() || locked.isRemoved() || locked.level() != level) return false;
        return isParticipant(locked) && opposed(state.mob, locked);
    }

    /**
     * The encounter's own questions about each frame of this flight.
     *
     * <p>Asked before vanilla's own move (the real swept body has to pass), after a real displacement (the first is
     * this charge's take-off and the one commit), before the native contact (only this exact opponent, only a paid
     * flight, only a real box intersection) and after it (the native call's own return value).</p>
     */
    private VexChargeBridge.ChargeSink vexChargeSink(EnemyState state, VexChargeCast cast,
            net.minecraft.world.entity.monster.Vex vex, VexChargeBinding binding) {
        return new VexChargeBridge.ChargeSink() {
            @Override
            public boolean segmentAllowed(Vec3 from, Vec3 to) {
                if (!cast.active() || vexCharge != cast) return false;
                // The whole flight stays inside this charge's own reach from the feet it started at.
                if (to.distanceTo(binding.startFeet()) > BattleRules.VEX_CHARGE_MAX_RANGE) return false;
                return vexChargeSweepAllowed(vex, from, to, binding.target());
            }

            @Override
            public void displaced(Vec3 from, Vec3 to) {
                if (!cast.active() || vexCharge != cast) return;
                if (!cast.tookOff()) {
                    // The first legal real displacement is the one take-off, and the price is settled in this same
                    // server tick. Everything the launch proved is re-proved here, once, immediately before the
                    // deduction - including the very turn and the balance it is paid from.
                    cast.takeoff(ticks);
                    int cost = cast.price();
                    boolean payable = !finished && !ending && vexCharge == cast && cast.active()
                            && enemies.get(cast.actorId()) == state
                            && state.mob.isAlive() && !state.mob.isRemoved() && state.mob.level() == level
                            && BattleManager.findFor(state.mob.getUUID()) == ServerBattle.this
                            && level.getEntity(state.mob.getUUID()) == state.mob
                            && isParticipant(state.mob)
                            && cast.actorId().toString().equals(queue.current()) && cast.epoch() == turnEpoch()
                            && vex.getTarget() == binding.target()
                            && VexChargeBridge.stillInstalled(vex, binding.goal())
                            && vexChargeTargetHolds(state, binding.target(), cast.targetId())
                            && state.ap >= cost;
                    if (payable) {
                        state.ap -= cost;
                        state.paidActions++;
                        cast.commit(true);
                        journal.record("attack", BattleText.translatable(BattleText.KEY_ATTACK_VEX_CHARGE,
                                BattleText.name(state.mob), BattleText.name(binding.target())));
                    } else {
                        // The flight left its feet but can no longer be paid for: it is reported, the balance is never
                        // pushed below zero, and the body goes back to the exact feet this frame started from - this
                        // frame's own displacement is undone so no contact of it can ever count.
                        cast.commit(false);
                        Tactical.LOGGER.error("[Tactical] vex charge of {} took off without a payable price "
                                        + "(ap={}, cost={}); restoring its own feet", state.mob.getUUID(), state.ap,
                                cost);
                        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_VEX_CHARGE_CANCELLED,
                                BattleText.name(state.mob)));
                        try {
                            vex.setPos(from.x, from.y, from.z);
                        } catch (RuntimeException failure) {
                            Tactical.LOGGER.error("[Tactical] could not restore the feet of an unpaid charge of {}",
                                    state.mob.getUUID(), failure);
                        }
                        return;
                    }
                    if (DeveloperTrace.enabled()) {
                        Tactical.LOGGER.info("[Tactical] dev-trace vex charge take-off session={} tick={} uuid={} "
                                        + "from={} to={} cost={} ap={} paid={} tookOffTick={}", session.sessionId(),
                                ticks, state.mob.getUUID(), from, to, cost, state.ap, cast.paid(),
                                cast.takeoffTick());
                    }
                }
                // The last feet this whole body really held alone: the point a contact converges back to. Only an
                // endpoint that is outside the opponent's own box is kept, so the memory never contains the contact.
                LivingEntity locked = binding.target();
                boolean insideTarget = locked.isAlive() && !locked.isRemoved()
                        && vex.getBoundingBox().intersects(locked.getBoundingBox());
                if (!insideTarget) vexChargeLastLegalFeet = to;
                adoptVexChargeFeet(state, vex, to);
            }

            @Override
            public boolean mayHurt(LivingEntity victim) {
                // One native contact, only by a flight that really paid for it, only against the exact locked
                // opponent of this charge, only in the very turn and epoch it was launched in, and only while the
                // two real body boxes really touch.
                if (!cast.active() || !cast.paid() || vexCharge != cast) return false;
                if (finished || ending) return false;
                if (enemies.get(cast.actorId()) != state) return false;
                if (!state.mob.isAlive() || state.mob.isRemoved() || !isParticipant(state.mob)) return false;
                if (!cast.actorId().toString().equals(queue.current()) || cast.epoch() != turnEpoch()) return false;
                if (victim != binding.target()) return false;
                if (!victim.isAlive() || victim.isRemoved() || victim.level() != level) return false;
                if (!isParticipant(victim) || !opposed(state.mob, victim)) return false;
                if (!zone.contains(cellOf(victim))) return false;
                return vex.getBoundingBox().intersects(victim.getBoundingBox());
            }

            @Override
            public void hurt(boolean landed) {
                cast.contact(landed);
                if (DeveloperTrace.enabled()) {
                    Tactical.LOGGER.info("[Tactical] dev-trace vex charge contact session={} tick={} uuid={} "
                                    + "target={} landed={} feet={}", session.sessionId(), ticks, state.mob.getUUID(),
                            binding.target().getUUID(), landed, vex.position());
                }
            }
        };
    }

    /**
     * Settle the one contact: converge the body, give back everything this flight borrowed, then hand the turn on.
     *
     * <p>The damage already happened through vanilla's own {@code doHurtTarget}, so the price it paid for the
     * take-off is never revisited here. What is left is the authority: the body converges to the last feet that were
     * really its own alone (the contact is the one moment it may enter the opponent's box), the encounter's cell and
     * fractional offset are updated to what it really holds, and the native goal, its charge pose and its target are
     * given back in one place.</p>
     */
    private void settleVexCharge(EnemyState state, VexChargeCast cast, boolean landed) {
        VexChargeBinding binding = vexChargeBinding;
        net.minecraft.world.entity.monster.Vex vex = binding == null ? null : binding.actor();
        if (vex != null) convergeVexCharge(state, vex, binding);
        abandonVexCharge(cast, true);
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace vex charge settled session={} tick={} uuid={} landed={} "
                            + "paid={} feet={} cell={}", session.sessionId(), ticks, state.mob.getUUID(), landed,
                    cast.paid(), state.mob.position(), state.cell);
        }
        sendState();
        handBackVexChargeTurn(cast);
    }

    /**
     * Pull the body back out of the one box it was allowed to enter, and adopt where it really is.
     *
     * <p>After a contact the flight may have ended inside the opponent's body. The last feet this charge proved
     * exclusive are the answer: the body is put back exactly there, and its cell, fractional offset and authoritative
     * feet are then read from that real position - never from a guess.</p>
     */
    private void convergeVexCharge(EnemyState state, net.minecraft.world.entity.monster.Vex vex,
                                   VexChargeBinding binding) {
        // Only this exact charge's own body, in its own turn, may be converged here: a body another authority has
        // already moved is left exactly where that authority really put it.
        if (state == null || binding == null || vexChargeBinding != binding) return;
        if (motionOwns(vex.getUUID())) return;
        Vec3 feet = vex.position();
        LivingEntity target = binding.target();
        boolean insideTarget = target.isAlive() && !target.isRemoved()
                && vex.getBoundingBox().intersects(target.getBoundingBox());
        boolean insideOther = !level.getEntities(vex, vex.getBoundingBox(), other -> other != target
                && !other.isSpectator() && other.isAlive()
                && (other instanceof LivingEntity || other.canBeCollidedWith())).isEmpty();
        Vec3 candidate = vexChargeLastLegalFeet;
        if (insideTarget || insideOther || candidate == null) {
            // The frame that was allowed to enter the opponent's box may not leave the body in it: the last feet that
            // were really its own alone are re-proved before they are used, and a bounded search of nearby points is
            // the fallback when that point itself no longer holds.
            Vec3 rescued = candidate != null && vexChargePointExclusive(vex, candidate)
                    ? candidate : vexChargeNearestExclusiveFeet(vex, feet);
            if (rescued != null) {
                try {
                    vex.setPos(rescued.x, rescued.y, rescued.z);
                    vex.setDeltaMovement(Vec3.ZERO);
                    feet = vex.position();
                } catch (RuntimeException failure) {
                    Tactical.LOGGER.error("[Tactical] could not converge the charge of {} to {}", vex.getUUID(),
                            rescued, failure);
                }
            } else {
                // Nothing provable was found: the body keeps the place it really has and the anomaly is reported, so
                // a released unit is never silently left sharing a box with somebody else.
                Tactical.LOGGER.error("[Tactical] no exclusive feet found for the settled charge of {} at {}",
                        vex.getUUID(), feet);
            }
        }
        adoptVexChargeFeet(state, vex, feet);
    }

    /** Whether that whole body at those feet is alone: loaded, inside the battlefield, no block, no hazard, no body. */
    private boolean vexChargePointExclusive(net.minecraft.world.entity.monster.Vex vex, Vec3 feet) {
        AABB box = BodyGeometry.bodyAt(vex, feet);
        if (box == null) return false;
        if (box.minY < level.getMinBuildHeight() || box.maxY > level.getMaxBuildHeight()) return false;
        if (!level.getWorldBorder().isWithinBounds(box)) return false;
        if (!BodyGeometry.loaded(level, box)) return false;
        if (!BodyGeometry.boxInsideZone(box, zone::contains)) return false;
        if (!blockCollisionsEmpty(vex, box)) return false;
        if (BodyGeometry.wetted(level, box)) return false;
        if (BodyGeometry.hazardous(level, box)) return false;
        return level.getEntities(vex, box, other -> !other.isSpectator() && other.isAlive()
                && (other instanceof LivingEntity || other.canBeCollidedWith())).isEmpty();
    }

    /** The nearest real point of that body around those feet where it would really be alone, or null. */
    private Vec3 vexChargeNearestExclusiveFeet(net.minecraft.world.entity.monster.Vex vex, Vec3 feet) {
        double[] offsets = {0.5D, -0.5D, 1.0D, -1.0D, 0.25D, -0.25D};
        for (double offset : offsets) {
            for (double dy : new double[]{0.0D, 0.5D, -0.5D}) {
                Vec3 candidate = feet.add(offset, dy, offset);
                if (vexChargePointExclusive(vex, candidate)) return candidate;
                candidate = feet.add(offset, dy, -offset);
                if (vexChargePointExclusive(vex, candidate)) return candidate;
            }
        }
        return null;
    }

    /** Keep this encounter's cell, fractional offset and authoritative feet in step with the body's real position. */
    private void adoptVexChargeFeet(EnemyState state, net.minecraft.world.entity.monster.Vex vex, Vec3 feet) {
        if (state == null || feet == null) return;
        GridPos cell = new GridPos(Mth.floor(feet.x), Mth.floor(feet.y + 1.0E-6D), Mth.floor(feet.z));
        if (zone.contains(cell)) state.cell = cell;
        state.airOffset = feet.subtract(centerOf(state.cell));
        retainFeet(vex.getUUID(), feet);
    }

    /**
     * Hand the turn back on, but only when it is still this charge's own turn.
     *
     * <p>A listener inside the native contact may have ended the encounter or moved the queue past this actor before
     * the frame returned, and giving a charge up must never consume the next actor's own turn.</p>
     */
    private void handBackVexChargeTurn(VexChargeCast cast) {
        if (cast == null || finished || ending) return;
        if (cast.epoch() != turnEpoch()) return;
        if (!cast.actorId().toString().equals(queue.current())) return;
        advanceTurn();
    }

    /**
     * Give this flight up: movement first, goal second, target third.
     *
     * <p>Everything this charge borrowed is returned in one place and in one order: the slide controller is stopped
     * where the body really is and its accumulated velocity cleared, the native goal is stopped (which is exactly
     * what clears its own charge pose and sound state), and the target it wrote goes back only when the body still
     * holds that very target. A charge that really took off was already paid for and is never refunded; one that
     * never left its feet owes nothing.</p>
     */
    private void abandonVexCharge(VexChargeCast cast, boolean discardFlight) {
        if (cast == null || vexCharge != cast) return;
        VexChargeBinding binding = vexChargeBinding;
        vexCharge = null;
        vexChargeBinding = null;
        vexChargeLastLegalFeet = null;
        vexChargeVelocity = Vec3.ZERO;
        cast.end();
        net.minecraft.world.entity.monster.Vex actor = binding == null ? null : binding.actor();
        if (actor == null) return;
        try {
            VexChargeBridge.releaseMovement(actor);
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] could not release the charge movement of {}", actor.getUUID(), failure);
        }
        try {
            VexChargeBridge.stop(actor, binding.goal());
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] the native charge goal of {} failed to stop", actor.getUUID(), failure);
        }
        try {
            if (actor.getTarget() == binding.target()) actor.setTarget(binding.previousTarget());
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] could not give the target of {} back after its charge",
                    actor.getUUID(), failure);
        }
        if (DeveloperTrace.enabled() && discardFlight) {
            Tactical.LOGGER.info("[Tactical] dev-trace vex charge released session={} tick={} uuid={}",
                    session.sessionId(), ticks, actor.getUUID());
        }
    }

    /** End this encounter's charge for that exact body, wherever the exit came from. */
    private void dropVexChargeFor(Mob actor) {
        VexChargeCast cast = vexCharge;
        if (cast == null || actor == null) return;
        VexChargeBinding binding = vexChargeBinding;
        if (binding != null && binding.actor() != actor) return;
        if (binding == null && !cast.actorId().equals(actor.getUUID())) return;
        abandonVexCharge(cast, true);
    }

    /** End the running charge using whatever object this encounter still holds. */
    private void dropVexChargeOnExit() {
        VexChargeCast cast = vexCharge;
        if (cast == null) return;
        abandonVexCharge(cast, true);
    }

    /**
     * The one commit point for admission: a wild vex may already be mid-charge with a slide command of its own.
     *
     * <p>From here until release this encounter owns that body's charge pose, its wanted point and its velocity, so
     * they are taken out of the entity at admission exactly as a body that never charged would hold them.</p>
     */
    private void installVexChargeState(EnemyState state) {
        if (state == null || state.mob.getType() != EntityType.VEX) return;
        if (!(state.mob instanceof net.minecraft.world.entity.monster.Vex vex)) return;
        try {
            if (vex.isCharging()) vex.setIsCharging(false);
            VexChargeBridge.releaseMovement(vex);
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] could not take a charge out of an admitted vex {}", vex.getUUID(),
                    failure);
        }
    }

    /** Give a released body back to its own vanilla tick and drop every transient of this family. */
    private void releaseVexChargeState(EnemyState state) {
        if (state == null) return;
        dropVexChargeFor(state.mob);
        if (state.mob.getType() != EntityType.VEX) return;
        if (!(state.mob instanceof net.minecraft.world.entity.monster.Vex vex)) return;
        try {
            if (vex.isCharging()) vex.setIsCharging(false);
            VexChargeBridge.releaseMovement(vex);
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] could not clear the charge state of {}", vex.getUUID(), failure);
        }
    }

    /**
     * One elder guardian's own fatigue pulse, on its own turn start only.
     *
     * <p>The interval is expressed in that unit's own complete cycles - the 1st, 7th, 13th own turn - so another
     * unit's turn, a real-time wait or another elder's counter can never advance it. The pulse itself is vanilla's:
     * the same predicate, the same effect, the same {@code addEffect} chain and the same client event, narrowed to
     * this encounter's opposed living members. A pulse nobody really took logs nothing.</p>
     */
    private void pulseElderFatigue(EnemyState state) {
        if (state == null || !(state.mob instanceof net.minecraft.world.entity.monster.ElderGuardian elder)) return;
        if (!GuardianFatigue.dueOnOwnTurn(state.ownTurns)) return;
        GuardianFatigue.Pulse pulse = GuardianFatigue.pulse(level, elder, player ->
                isParticipant(player) && opposed(elder, player) && player.isAlive() && !player.isRemoved());
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace elder fatigue pulse session={} tick={} uuid={} ownTurns={} "
                            + "candidates={} applied={}", session.sessionId(), ticks, elder.getUUID(),
                    state.ownTurns, pulse.candidates(), pulse.appliedCount());
        }
        if (!pulse.tookEffect()) return;
        journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_ELDER_FATIGUE,
                BattleText.name(elder), BattleText.literal(Integer.toString(pulse.appliedCount()))));
        sendState();
    }

    /** Quoted price of one native contact this own turn; zero for a body that cannot damage anything. */
    private int slimeContactCost(EnemyState state) {        if (state == null || !SlimeGround.supports(state.mob) || !SlimeContact.sizeCanHurt(state.mob)) return 0;
        return quote(intConfig(TacticalConfig.INSTANCE.meleeApCost, ApCalculator.MELEE_COST), state.paidActions);
    }

    /**
     * How many hop edges this body can still pay for while keeping one native contact affordable.
     *
     * <p>A size-1 slime reserves nothing because it can never hurt anything; a magma cube of any size reserves
     * one contact, because that is exactly what vanilla lets it do.</p>
     */
    private int slimeEdgeBudget(EnemyState state) {
        if (state == null || state.slime == null) return 0;
        int move = Math.max(1, state.moveCost);
        int reserve = slimeContactCost(state);
        return Math.max(0, Math.min(SlimeGround.MAX_SEARCH_NODES, (state.ap - reserve) / move));
    }

    /**
     * Whether this body's native attack box at that node really reaches the locked opponent.
     *
     * <p>Three separate facts, asked together because a paid contact needs all of them: the exact type and size
     * may damage at all, the native box (the body widened by vanilla's own reach) intersects the target's
     * hitbox, and the line of sight from this body's real eye is clear. None of them is grid adjacency.</p>
     */
    private boolean slimeContactReaches(EnemyState state, SlimeGround.Node node) {
        if (state == null || node == null) return false;
        LivingEntity target = actionOpponent(state);
        if (target == null || !opposed(state.mob, target)) return false;
        if (target.level() != level || !target.isAlive() || target.isRemoved()) return false;
        if (!SlimeContact.sizeCanHurt(state.mob)) return false;
        if (!SlimeContact.attackBoxReaches(state.mob, node.feet(), target)) return false;
        return SlimeContact.eyeLineOfSight(level, state.mob, node.feet(), target);
    }

    /**
     * Every gate a hop route has to pass, asked once against the live world.
     *
     * <p>A real stand for every node, a real provable arc for every edge, the whole body inside the battlefield
     * and no cell another participant holds. A refused route charges nothing and is never walked halfway.</p>
     */
    private boolean slimeRouteHolds(EnemyState state, List<SlimeGround.Node> route) {
        if (state == null || state.slime == null || route == null || route.isEmpty()) return false;
        if (route.size() > SlimeGround.MAX_SEARCH_NODES) return false;
        if (!SlimeGround.legal(level, state.mob, state.slime)) return false;
        SlimeGround.Node previous = state.slime;
        for (SlimeGround.Node node : route) {
            if (occupiedByOthers(state, node.cell()) || !zone.contains(node.cell())) return false;
            if (!SlimeGround.legal(level, state.mob, node)) return false;
            if (!SlimeGround.bodyInsideZone(state.mob, node, zone::contains)) return false;
            if (!SlimeGround.adjacent(previous.cell(), node.cell())) return false;
            if (SlimeGround.leg(level, state.mob, previous, node, zone::contains).isEmpty()) return false;
            previous = node;
        }
        return true;
    }

    /**
     * The one bounded approach proposal of this own turn, resolved once and then only re-checked.
     *
     * <p>The bounded search is the expensive part, so planning, validation and the commit all read the same
     * immutable answer; a new own turn - or a new turn generation - resolves a fresh one.</p>
     */
    private List<SlimeGround.Node> slimeApproach(EnemyState state) {
        if (state == null || state.slime == null || finished || ending) return List.of();
        if (!isActorTurn(state.mob) || isBusy()) return List.of();
        long epoch = turnEpoch();
        if (state.slimeRouteDone && state.slimeRouteEpoch == epoch
                && state.slimeRouteTurn == state.ownTurns) {
            return state.slimeRoute == null ? List.of() : state.slimeRoute;
        }
        state.slimeRouteDone = true;
        state.slimeRouteEpoch = epoch;
        state.slimeRouteTurn = state.ownTurns;
        LivingEntity target = actionOpponent(state);
        GridPos targetCell = participantCell(target);
        int budget = slimeEdgeBudget(state);
        SlimeGround.Route route = targetCell == null || budget <= 0 ? null
                : SlimeGround.approach(level, state.mob, state.slime, targetCell, budget,
                        cell -> occupiedByOthers(state, cell), zone::contains,
                        node -> slimeContactReaches(state, node)).orElse(null);
        state.slimeRoute = route == null ? null : route.nodes();
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace slime approach session={} tick={} uuid={} here={} "
                            + "budget={} route={}", session.sessionId(), ticks, state.mob.getUUID(),
                    state.slime.cell(), budget, state.slimeRoute);
        }
        return state.slimeRoute == null ? List.of() : state.slimeRoute;
    }

    /**
     * One native contact, at the frozen price, with the real result of vanilla's own {@code hurt}.
     *
     * <p>Nothing is charged unless that exact call reported a hit: an absorbed hit whose health does not drop is
     * still a hit, and a cancelled one is still not. The damage number, the difficulty scaling of the damage
     * type, armour, the enchantment post-effects and the sound are all vanilla's, because the entry that runs
     * them is vanilla's. {@code NoAI} stays exactly as it is: the gate vanilla's own {@code isDealsDamage} uses
     * is never asked here, which is the whole reason a controlled body can still touch anything.</p>
     */
    private boolean slimeContact(EnemyState state) {
        int cost = slimeContactCost(state);
        LivingEntity target = actionOpponent(state);
        SlimeGround.Node here = state.slime;
        if (DeveloperTrace.enabled()) {
            // Development trace: which gate refused a native contact. Needed because a silent refusal and a
            // silent "no plan at all" look identical from the journal.
            boolean legal = here != null && SlimeGround.legal(level, state.mob, here);
            boolean standable = here != null && BattleDeployment.isStandable(level, state.mob, here.feet());
            Tactical.LOGGER.info("[Tactical] dev-trace slime contact gates session={} tick={} uuid={} cost={} ap={} "
                            + "target={} here={} legal={} standable={} loaded={} bodies={} reaches={} actorTurn={}",
                    session.sessionId(), ticks, state.mob.getUUID(), cost, state.ap,
                    target == null ? "none" : target.getUUID(), here == null ? "none" : here.cell(), legal,
                    standable,
                    here != null && BodyGeometry.loaded(level, BodyGeometry.bodyAt(state.mob, here.feet())),
                    here == null ? "-" : level.getEntities(state.mob, BodyGeometry.bodyAt(state.mob, here.feet()),
                            o -> !o.isSpectator() && o.isAlive()
                                    && (o instanceof LivingEntity || o.canBeCollidedWith())).toString(),
                    here != null && slimeContactReaches(state, here), isActorTurn(state.mob));
        }
        if (cost <= 0 || state.ap < cost || target == null || here == null) return false;
        if (!isActorTurn(state.mob)) return false;
        // The standing half only: a wide body that really stands next to the opponent it touches would fail a
        // placement rule ("nobody else in the box") that has nothing to say about a native contact.
        if (!SlimeGround.holds(level, state.mob, here)) return false;
        if (!slimeContactReaches(state, here)) return false;
        GridPos targetCell = participantCell(target);
        if (targetCell != null) faceDirection(state.mob, targetCell);
        journal.record("attack", BattleText.translatable(BattleText.KEY_ATTACK_ENEMY_MELEE,
                BattleText.name(state.mob), BattleText.name(target)));
        state.mob.setTarget(target);
        boolean hurt = SlimeContact.strike((Slime) state.mob, target);
        if (!hurt) {
            if (DeveloperTrace.enabled()) {
                Tactical.LOGGER.info("[Tactical] dev-trace slime contact refused session={} tick={} uuid={} "
                                + "target={} at={}", session.sessionId(), ticks, state.mob.getUUID(),
                        target.getUUID(), here.cell());
            }
            return false;
        }
        state.ap -= cost;
        state.paidActions++;
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace slime contact paid session={} tick={} uuid={} target={} "
                            + "cost={} ap={} paid={}", session.sessionId(), ticks, state.mob.getUUID(),
                    target.getUUID(), cost, state.ap, state.paidActions);
        }
        sendState();
        return true;
    }

    /**
     * One frame of a hop: the same bounded, re-proved animation every other movement here uses.
     *
     * <p>Before the body is displaced at all, the frame it is about to fly is re-proved as a full body sweep -
     * a block placed in the arc, a pool, another body, an unloaded column or a shrunken battlefield stops it -
     * and so is the landing. If the edge has not started, the whole remaining route is refused and its unwalked
     * edges are given back; once the body really moved, the edge stays paid and the body stops exactly where it
     * is. The body is never pulled back to a cell centre or to its take-off point, and a body left in the air is
     * handed to the existing fall rule - establishing that fall <em>before</em> the turn is handed on.</p>
     */
    private void stepSlimeHop(EnemyState enemy) {
        HopRun run = enemy.hop;
        if (run == null) {
            enemyMoving = false;
            advanceTurn();
            return;
        }
        if (finished || ending) {
            // The encounter is over: no turn is advanced and no fall is started from here.
            enemy.hop = null;
            enemyMoving = false;
            enemyStepping = false;
            return;
        }
        if (enemy.slime == null || run.epoch != turnEpoch() || !isActorTurn(enemy.mob)) {
            abandonSlimeHop(enemy);
            return;
        }
        if (run.edge == null) {
            if (run.index >= run.route.size()) {
                finishSlimeHop(enemy);
                return;
            }
            SlimeGround.Node from = enemy.slime;
            SlimeGround.Node to = run.route.get(run.index);
            java.util.Optional<SlimeMotion.Leg> leg = SlimeGround.legal(level, enemy.mob, from)
                    && SlimeGround.legal(level, enemy.mob, to)
                    && !occupiedByOthers(enemy, to.cell())
                    ? SlimeGround.leg(level, enemy.mob, from, to, zone::contains)
                    : java.util.Optional.empty();
            if (leg.isEmpty() || !SlimeGround.bodyInsideZone(enemy.mob, to, zone::contains)) {
                abandonSlimeHop(enemy);
                return;
            }
            // The body has to really be standing on the node this edge starts from. Adopting that node's feet
            // here would be an unswept jump no frame of this route ever proved; a body that is not on its node
            // belongs to the same interruption every other lost support uses.
            if (!SlimeGround.holds(level, enemy.mob, from)) {
                abandonSlimeHop(enemy);
                return;
            }
            run.edge = leg.get();
            run.to = to;
            run.frames = 0;
            run.edgeStarted = false;
            // The body really leaves the floor on this edge; saying so keeps the native landing presentation
            // (squish, particles, sound) reading the truth while the movement step stays cancelled.
            enemy.mob.setOnGround(false);
            enemy.mob.setDeltaMovement(Vec3.ZERO);
            faceDirection(enemy.mob, to.cell());
        }
        int next = run.frames + 1;
        // Before the body is displaced at all, the frame it is about to fly and the landing it is flying to are
        // re-proved against the live world. A sweep that only gets emptier - a floor dug out of the landing cell
        // mid-edge - would otherwise be flown into an empty box and called a landing on the last frame.
        if (!SlimeMotion.nextFrameHolds(level, enemy.mob, run.edge, next, zone::contains)
                || !BodyGeometry.bodyInsideZone(enemy.mob, run.edge.point(next), zone::contains)
                || run.to == null
                || !SlimeGround.legal(level, enemy.mob, run.to)
                || occupiedByOthers(enemy, run.to.cell())
                || !SlimeGround.bodyInsideZone(enemy.mob, run.to, zone::contains)) {
            abandonSlimeHop(enemy);
            return;
        }
        Vec3 point = run.edge.point(next);
        enemy.mob.setPos(point);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        run.frames = next;
        run.edgeStarted = true;
        if (next >= run.edge.frames()) {
            // The edge landed on its own node, with the exact feet that node holds.
            enemy.slime = run.to;
            enemy.cell = run.to.cell();
            enemy.mob.setPos(run.to.feet());
            enemy.mob.setDeltaMovement(Vec3.ZERO);
            enemy.mob.setOnGround(true);
            run.edge = null;
            run.to = null;
            run.frames = 0;
            run.edgeStarted = false;
            run.index++;
            if (run.index >= run.route.size()) finishSlimeHop(enemy);
        }
    }

    /** The route really arrived: the same hand-back every other movement uses. */
    private void finishSlimeHop(EnemyState enemy) {
        enemy.hop = null;
        enemyMoving = false;
        enemyStepping = false;
        enemyPath = List.of();
        enemyPathIndex = 0;
        if (enemy.companionAdapter != null) {
            sendState();
            return;
        }
        if (!targetLost(enemy)) resolveAiAction(enemy, ai.afterMovement(aiContext(enemy)));
        else if (!replanAfterLostTarget(enemy)) advanceTurn();
    }

    /**
     * Stop a hop that can no longer be flown and give the body back cleanly.
     *
     * <p>Every normal interruption settles at the per-edge quote frozen when the route was committed: the edges
     * the body really completed and the one it really began moving on stay paid, and every edge it never began
     * is given back exactly once. A route refused on its first frame therefore costs nothing at all. The quote
     * is never re-read from a {@code moveCost} that changed after the commit, and the same run can never refund
     * twice because the run is dropped before anything is returned. The body keeps the position it really
     * reached: a real, legal stand at its own feet is re-adopted where it stands, and anything else starts a
     * real fall - established first, so the encounter is already busy when the turn is handed on.</p>
     */
    private void abandonSlimeHop(EnemyState enemy) {
        HopRun run = enemy.hop;
        enemy.hop = null;
        enemyMoving = false;
        enemyStepping = false;
        enemyPath = List.of();
        enemyPathIndex = 0;
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        if (run != null && !run.route.isEmpty()) {
            // The frozen route was quoted as one price per edge, so its own per-edge share is exact and does not
            // depend on anything that may have changed since.
            int perEdge = run.cost / run.route.size();
            int charged = run.index + (run.edgeStarted ? 1 : 0);
            int unused = Math.max(0, run.route.size() - charged);
            int refund = unused * perEdge;
            if (refund > 0) enemy.ap = Math.min(enemy.maxAp, enemy.ap + refund);
        }
        Vec3 real = enemy.mob.position();
        GridPos cell = new GridPos(Mth.floor(real.x), Mth.floor(real.y), Mth.floor(real.z));
        // The held point is the real sample, and the cell it really occupies is derived from it: rebuilding a
        // node on the cell centre and moving the body there would be a lateral snap nothing swept.
        SlimeGround.Node held = new SlimeGround.Node(cell, real);
        if (SlimeGround.legal(level, enemy.mob, held)) {
            // The body really stands where it is: adopt that exact point, with the feet it really has.
            enemy.slime = held;
            enemy.cell = cell;
            enemy.mob.setPos(real);
            enemy.mob.setDeltaMovement(Vec3.ZERO);
            enemy.mob.fallDistance = 0.0F;
            enemy.mob.setOnGround(true);
            sendState();
            advanceTurn();
            return;
        }
        // Anything else - a fractional height, a lost support, a body inside a cell whose floor is refused -
        // is a fall, and it is established before the turn is handed on.
        startSlimeFall(enemy);
        advanceTurn();
    }

    /**
     * Start the real descent for a body this encounter had to let go of.
     *
     * <p>The existing fall owns the cells, the landing, the deadline and the damage; this only establishes it and
     * remembers the real feet, exactly like the spider slot. It is deliberately unconditional about the support
     * below: a body interrupted half a block above its own floor has a floor under it and still is not standing.
     * </p>
     */
    private void startSlimeFall(EnemyState enemy) {
        if (enemy == null || enemy.mob == null || finished || ending) return;
        if (!enemy.mob.isAlive() || enemy.mob.isRemoved() || enemy.mob.level() != level) return;
        if (terrainFall.unit(enemy.mob.getUUID()) != null) return;
        // The fall starts from the cell the body really occupies, not from the node it took off from: an
        // interrupted hop can be several tenths of a block past its own cell boundary.
        GridPos cell = new GridPos(Mth.floor(enemy.mob.getX()), Mth.floor(enemy.mob.getY()),
                Mth.floor(enemy.mob.getZ()));
        enemy.cell = cell;
        TerrainFall.Unit unit = terrainFall.begin(enemy.mob.getUUID(), false, cell);
        slimeFallFeet.put(enemy.mob.getUUID(), enemy.mob.position());
        // The descent really starts in the air, and the body says so from this moment.
        enemy.mob.setOnGround(false);
        refreshFallLanding(unit);
        journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_FALL_BEGIN,
                BattleText.name(enemy.mob), BattleText.literal(cell.toString())));
        try {
            sendState();
        } catch (RuntimeException ignored) {
            // The fall is authoritative even when one broadcast fails.
        }
    }

    /**
     * One tick of this family's descent: the real fractional height first, then the ordinary cells.
     *
     * <p>The sub-block part is the whole point. A body interrupted in the air above its own floor already has a
     * solid block under its cell, so the ordinary rule would call that a landing and snap it down a fraction of
     * a block - a move nothing swept and nothing proved. Here the real Y is descended in bounded slices, sweeping
     * the whole body between the two positions it really occupies, and only when it reaches the real foot surface
     * does the ordinary column rule get to decide.</p>
     */
    private void stepFallingSlime(TerrainFall.Unit unit, EnemyState enemy, Vec3 held) {
        if (enemy == null || !enemy.mob.isAlive() || enemy.mob.isRemoved()) {
            terrainFall.end(unit.id());
            slimeFallFeet.remove(unit.id());
            return;
        }
        double x = held.x;
        double z = held.z;
        double surfaceY = unit.cell().y();
        double realY = enemy.mob.getY();
        if (realY > surfaceY + 1.0E-4D) {
            double target = Math.max(surfaceY, realY - subCellDescent());
            if (!slimeFallSliceClear(enemy.mob, x, realY, target, z)) {
                // Something is in the way of the fraction it is about to fall through: keep the real position
                // and re-plan next tick, exactly as every other falling unit does.
                return;
            }
            enemy.mob.setPos(x, target, z);
            enemy.mob.setDeltaMovement(Vec3.ZERO);
            enemy.mob.fallDistance = 0.0F;
            if (target > surfaceY + 1.0E-4D) return;
        }
        if (unit.stepTo() == null) {
            refreshFallLanding(unit);
            com.tactical.neoforge.battle.terrain.FallPlanner.Step step =
                    com.tactical.neoforge.battle.terrain.FallPlanner.next(unit.cell(), this::hasSupportBelow,
                            cell -> enterableForFall(cell, unit.id()));
            if (step == com.tactical.neoforge.battle.terrain.FallPlanner.Step.LAND) {
                settleSlimeFall(unit, enemy, x, z);
                return;
            }
            if (step == com.tactical.neoforge.battle.terrain.FallPlanner.Step.STUCK) return;
            GridPos next = below(unit.cell());
            if (!zone.contains(next)) { abandonTerrainFall(unit); return; }
            unit.beginStep(unit.cell(), next, fallStepTicks());
        }
        double from = enemy.mob.getY();
        double target = unit.stepFrom().y() + (unit.stepTo().y() - unit.stepFrom().y())
                * fallFraction(unit, unit.progress() + 1);
        if (!slimeFallSliceClear(enemy.mob, x, from, target, z)) {
            unit.endStep();
            return;
        }
        unit.progress(unit.progress() + 1);
        enemy.mob.setPos(x, target, z);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        if (unit.fraction() >= 1.0D) {
            GridPos arrived = unit.stepTo();
            unit.stepLanded(arrived);
            enemy.cell = arrived;
        }
    }

    /** One bounded slice of the sub-block descent, at the same speed the cell ladder uses. */
    private double subCellDescent() {
        return 1.0D / Math.max(1, fallStepTicks());
    }

    /** The whole body between the two real heights it occupies, cleared as one box. */
    private boolean slimeFallSliceClear(LivingEntity body, double x, double fromY, double toY, double z) {
        AABB swept = BodyGeometry.swept(body, new Vec3(x, fromY, z), new Vec3(x, toY, z));
        if (swept == null) return false;
        if (!BodyGeometry.loaded(level, swept)) return false;
        if (!level.noCollision(body, swept)) return false;
        return !AmphibiousMovement.overlapsBody(level, body, swept);
    }

    /**
     * Land this body where it really is.
     *
     * <p>The ordinary landing snaps the body onto the centre of its cell; only the real, legal feet can settle
     * this family's fall. An invalid stand keeps the deadline running instead of being repaired by an unswept
     * snap.</p>
     */
    private void settleSlimeFall(TerrainFall.Unit unit, EnemyState enemy, double x, double z) {
        GridPos landing = unit.cell();
        Vec3 feet = new Vec3(x, landing.y(), z);
        SlimeGround.Node node = new SlimeGround.Node(landing, feet);
        if (!SlimeGround.legal(level, enemy.mob, node)) return;
        terrainFall.end(unit.id());
        slimeFallFeet.remove(unit.id());
        enemy.cell = landing;
        enemy.slime = node;
        enemy.mob.setPos(feet);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        enemy.mob.setOnGround(true);
        settleFallDamage(enemy.mob, landing, unit.cells());
        journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_FALL,
                BattleText.name(enemy.mob), BattleText.literal(unit.origin().toString()),
                BattleText.literal(landing.toString()), unit.cells()));
        if (!finished) sendState();
    }

    /**
     * One frame of a swim: the same bounded, re-proved animation every other movement here uses.
     *
     * <p>Before the body is displaced at all, the frame it is about to travel and the landing it is travelling to
     * are re-proved against the live world - a block placed into the swept body, drained water, another body
     * stepping in, an unloaded column or a shrunken battlefield stops it - and so is the water medium of both
     * ends. If the edge has not started, the whole remaining route is refused and its unwalked edges are given
     * back; once the body really moved, the edge stays paid and the body stops exactly where it is. The body is
     * never pulled back to a cell centre or to its take-off point, and a body left without legal water is handed
     * to the existing fall rule <em>before</em> the turn is handed on.</p>
     */
    private void stepGuardianSwim(EnemyState enemy) {
        SwimRun run = enemy.swim;
        if (run == null) {
            enemyMoving = false;
            advanceTurn();
            return;
        }
        if (finished || ending) {
            // The encounter is over: no turn is advanced and no fall is started from here.
            enemy.swim = null;
            enemyMoving = false;
            enemyStepping = false;
            GuardianMotion.moving(enemy.mob, false);
            return;
        }
        if (enemy.guardian == null || run.epoch != turnEpoch() || !isActorTurn(enemy.mob)) {
            abandonGuardianSwim(enemy);
            return;
        }
        if (run.index >= run.route.size()) {
            finishGuardianSwim(enemy);
            return;
        }
        GuardianMovement.Node from = enemy.guardian;
        if (run.to == null) {
            GuardianMovement.Node next = run.route.get(run.index);
            // The body has to really hold the node this edge starts from. Adopting that node here would be an
            // unswept jump no frame of this route ever proved; a body that is not on its node belongs to the same
            // interruption every other lost hold uses.
            boolean step = GuardianMovement.holds(level, enemy.mob, from)
                    && GuardianMovement.legal(level, enemy.mob, next)
                    && !occupiedByOthers(enemy, next.cell())
                    && GuardianMovement.bodyInsideZone(enemy.mob, next, zone::contains)
                    && GuardianMovement.canStep(level, enemy.mob, from, next, zone::contains);
            if (!step) {
                abandonGuardianSwim(enemy);
                return;
            }
            run.to = next;
            run.frames = 0;
            run.edgeStarted = false;
            enemy.mob.setDeltaMovement(Vec3.ZERO);
            enemy.mob.fallDistance = 0.0F;
            faceDirection(enemy.mob, next.cell());
            // The native swimming bit says what really happens: the tail sweeps and the spikes retract only while
            // this body is on its way somewhere.
            GuardianMotion.moving(enemy.mob, true);
        }
        int steps = Math.max(1, stepTicks);
        int next = run.frames + 1;
        double progress = Math.min(1.0D, next / (double) steps);
        Vec3 current = enemy.mob.position();
        Vec3 point = from.feet().lerp(run.to.feet(), progress);
        // The medium is asked of the frame itself, not only of the two ends: the water under the body may have been
        // taken away while it was already moving, and the leg it is about to fly may cross a corner of air.
        if (!GuardianMovement.waterThroughout(level, enemy.mob, current, point)
                || !GuardianMovement.sweepClear(level, enemy.mob, current, point, zone::contains)
                || !BodyGeometry.bodyInsideZone(enemy.mob, point, zone::contains)
                || !GuardianMovement.legal(level, enemy.mob, run.to)
                || occupiedByOthers(enemy, run.to.cell())
                || !GuardianMovement.bodyInsideZone(enemy.mob, run.to, zone::contains)) {
            abandonGuardianSwim(enemy);
            return;
        }
        enemy.mob.setPos(point);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        run.frames = next;
        run.edgeStarted = true;
        if (next >= steps) {
            // The edge arrived on its own node, with the exact real feet that node holds.
            enemy.guardian = run.to;
            enemy.cell = run.to.cell();
            enemy.mob.setPos(run.to.feet());
            enemy.mob.setDeltaMovement(Vec3.ZERO);
            enemy.mob.fallDistance = 0.0F;
            run.to = null;
            run.frames = 0;
            run.edgeStarted = false;
            run.index++;
            if (run.index >= run.route.size()) finishGuardianSwim(enemy);
        }
    }

    /** The route really arrived: the same hand-back every other movement uses. */
    private void finishGuardianSwim(EnemyState enemy) {
        enemy.swim = null;
        enemyMoving = false;
        enemyStepping = false;
        enemyPath = List.of();
        enemyPathIndex = 0;
        GuardianMotion.moving(enemy.mob, false);
        if (enemy.companionAdapter != null) {
            sendState();
            return;
        }
        if (!targetLost(enemy)) resolveAiAction(enemy, ai.afterMovement(aiContext(enemy)));
        else if (!replanAfterLostTarget(enemy)) advanceTurn();
    }

    /**
     * Stop a swim that can no longer be made and give the body back cleanly.
     *
     * <p>Every normal interruption settles at the per-edge quote frozen when the route was committed: the edges
     * the body really completed and the one it really began moving on stay paid, and every edge it never began is
     * given back exactly once. A route refused on its first frame therefore costs nothing at all. The quote is
     * never re-read from a {@code moveCost} that changed after the commit, and the same run can never refund twice
     * because the run is dropped before anything is returned. The body keeps the position it really reached: a
     * legal water point is re-adopted exactly where it stands, and anything else starts the real fall - established
     * first, so the encounter is already busy when the turn is handed on.</p>
     */
    private void abandonGuardianSwim(EnemyState enemy) {
        SwimRun run = enemy.swim;
        enemy.swim = null;
        enemyMoving = false;
        enemyStepping = false;
        enemyPath = List.of();
        enemyPathIndex = 0;
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        GuardianMotion.moving(enemy.mob, false);
        if (run != null && !run.route.isEmpty()) {
            int perEdge = run.cost / run.route.size();
            int charged = run.index + (run.edgeStarted ? 1 : 0);
            int unused = Math.max(0, run.route.size() - charged);
            int refund = unused * perEdge;
            if (refund > 0) enemy.ap = Math.min(enemy.maxAp, enemy.ap + refund);
        }
        GuardianMovement.Node real = GuardianMovement.heldNode(level, enemy.mob).orElse(null);
        if (real != null) {
            // The body really holds that water point: adopt it with the exact feet it has, not the cell centre.
            enemy.guardian = real;
            enemy.cell = real.cell();
            enemy.mob.setPos(real.feet());
            enemy.mob.setDeltaMovement(Vec3.ZERO);
            enemy.mob.fallDistance = 0.0F;
            sendState();
            advanceTurn();
            return;
        }
        // Anything else - drained water, a body inside a cell the water no longer covers - is the fall rule's
        // unit, and it is established before the turn is handed on.
        startGuardianFall(enemy);
        advanceTurn();
    }

    /**
     * Hand a guardian this encounter can no longer hold under water to the existing fall.
     *
     * <p>The deadline, the damage, the landing reservation and the abnormal release are the shared ones. What is
     * this family's own is the descent itself: the body keeps the real horizontal position it reached and its
     * continuous height, and every slice of the way down is proved as the whole body it really is - the ordinary
     * cell ladder would move a fractional body onto a cell centre, which is exactly the "pull it back" this batch
     * forbids. The real feet are remembered here, before the descent starts, the same way the spider and slime
     * slots work.</p>
     */
    private void startGuardianFall(EnemyState enemy) {
        if (enemy == null || enemy.mob == null || finished || ending) return;
        if (!enemy.mob.isAlive() || enemy.mob.isRemoved() || enemy.mob.level() != level) return;
        if (terrainFall.unit(enemy.mob.getUUID()) != null) return;
        GridPos cell = new GridPos(Mth.floor(enemy.mob.getX()), Mth.floor(enemy.mob.getY()), Mth.floor(enemy.mob.getZ()));
        enemy.guardian = null;
        enemy.cell = cell;
        TerrainFall.Unit unit = terrainFall.begin(enemy.mob.getUUID(), false, cell);
        // The real feet are the descent's own start sample: a guardian interrupted inside a cell keeps its real X/Z
        // and its fractional height instead of being rebuilt on the cell centre.
        guardianFallFeet.put(enemy.mob.getUUID(), enemy.mob.position());
        refreshFallLanding(unit);
        enemy.mob.setOnGround(false);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_FALL_BEGIN,
                BattleText.name(enemy.mob), BattleText.literal(cell.toString())));
        try {
            sendState();
        } catch (RuntimeException ignored) {
            // The fall is authoritative even when one broadcast fails.
        }
    }

    /**
     * One tick of a guardian's real-feet descent: the fractional height first, then the ordinary cells.
     *
     * <p>A body interrupted mid-cell is often less than a whole block above its own floor, and the ordinary ladder
     * would call that a landing and snap it down - and the ordinary landing snaps it onto the cell centre. Here the
     * real X/Z are kept for the whole descent, the real Y is descended in bounded slices, and only when it reaches
     * the real support surface does the shared landing question get asked of the position the body really holds.</p>
     */
    private void stepFallingGuardian(TerrainFall.Unit unit, EnemyState enemy, Vec3 held) {
        if (enemy == null || !enemy.mob.isAlive() || enemy.mob.isRemoved()) {
            terrainFall.end(unit.id());
            guardianFallFeet.remove(unit.id());
            return;
        }
        double x = held.x;
        double z = held.z;
        double surfaceY = unit.cell().y();
        double realY = enemy.mob.getY();
        if (realY > surfaceY + 1.0E-4D) {
            double target = Math.max(surfaceY, realY - subCellDescent());
            if (!GuardianMovement.descentSliceClear(level, enemy.mob, new Vec3(x, realY, z),
                    new Vec3(x, target, z))) {
                // Something is in the way of the fraction it is about to fall through: keep the real position and
                // re-plan next tick, exactly as every other falling unit does.
                return;
            }
            enemy.mob.setPos(x, target, z);
            enemy.mob.setDeltaMovement(Vec3.ZERO);
            enemy.mob.fallDistance = 0.0F;
            if (target > surfaceY + 1.0E-4D) return;
        }
        if (unit.stepTo() == null) {
            refreshFallLanding(unit);
            com.tactical.neoforge.battle.terrain.FallPlanner.Step step =
                    com.tactical.neoforge.battle.terrain.FallPlanner.next(unit.cell(), this::hasSupportBelow,
                            cell -> enterableForFall(cell, unit.id()));
            if (step == com.tactical.neoforge.battle.terrain.FallPlanner.Step.LAND) {
                settleGuardianFall(unit, enemy, x, z);
                return;
            }
            if (step == com.tactical.neoforge.battle.terrain.FallPlanner.Step.STUCK) return;
            GridPos next = below(unit.cell());
            if (!zone.contains(next)) { abandonTerrainFall(unit); return; }
            unit.beginStep(unit.cell(), next, fallStepTicks());
        }
        double from = enemy.mob.getY();
        double target = unit.stepFrom().y() + (unit.stepTo().y() - unit.stepFrom().y())
                * fallFraction(unit, unit.progress() + 1);
        if (!GuardianMovement.descentSliceClear(level, enemy.mob, new Vec3(x, from, z), new Vec3(x, target, z))) {
            unit.endStep();
            return;
        }
        unit.progress(unit.progress() + 1);
        enemy.mob.setPos(x, target, z);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        if (unit.fraction() >= 1.0D) {
            GridPos arrived = unit.stepTo();
            unit.stepLanded(arrived);
            enemy.cell = arrived;
        }
    }

    /**
     * Land this body where it really is, keeping its real horizontal position.
     *
     * <p>A real water point is adopted exactly there, fractional feet included. A body that came down where the
     * water is gone keeps the real position it reached and simply holds no node: it is not snapped onto a cell
     * centre, not teleported back to the node it left, and not given a land walk this ruleset does not have.</p>
     */
    private void settleGuardianFall(TerrainFall.Unit unit, EnemyState enemy, double x, double z) {
        GridPos landing = unit.cell();
        Vec3 feet = new Vec3(x, landing.y(), z);
        if (!GuardianMovement.descentSliceClear(level, enemy.mob, enemy.mob.position(), feet)) return;
        GuardianMovement.Node node = GuardianMovement.landingNode(level, enemy.mob, feet).orElse(null);
        terrainFall.end(unit.id());
        guardianFallFeet.remove(unit.id());
        enemy.cell = landing;
        enemy.mob.setPos(feet);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        settleFallDamage(enemy.mob, landing, unit.cells());
        if (node == null) {
            // The water it came down into is really gone. Holding a body the encounter can no longer place would
            // leave it frozen for the rest of the fight - native travel switched off, no legal position, and only
            // an end-turn every round. This family's named exit returns it to the world instead, with its own
            // flags, its real position and its own presence in the level, and without waiting out a timeout that
            // never applied.
            enemy.guardian = null;
            journal.record("move", BattleText.translatable(BattleText.KEY_ENEMY_RELEASED_NO_WATER,
                    BattleText.name(enemy.mob)));
            boolean acting = leaveRoster(enemy.mob.getUUID());
            if (acting && !finished) advanceTurn();
            else if (!finished) sendState();
            return;
        }
        enemy.guardian = node;
        journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_FALL,
                BattleText.name(enemy.mob), BattleText.literal(unit.origin().toString()),
                BattleText.literal(landing.toString()), unit.cells()));
        removeDeadEnemies();
        if (!finished) sendState();
    }

    /**
     * Re-derive this family's node from where the body really ended up.
     *
     * <p>Asked after a landing and on every maintenance tick: a body that really holds a legal water point gets
     * that point, fractional feet included, and one that does not is left without a node - which is what makes its
     * own turn end instead of inventing a land walk this ruleset does not have.</p>
     */
    private void resyncGuardianHold(EnemyState enemy) {
        if (enemy == null || !GuardianMovement.supports(enemy.mob)) return;
        if (!enemy.mob.isAlive() || enemy.mob.isRemoved()) return;
        GuardianMovement.Node node = GuardianMovement.heldNode(level, enemy.mob).orElse(null);
        enemy.guardian = node;
        if (node != null) enemy.cell = node.cell();
    }

    /**
     * A held guardian that is no longer under water is not a held guardian.
     *
     * <p>The native travel of a controlled body is switched off, so nothing else would ever move it: a drained
     * pool or a closed tunnel would leave it hanging where it was. This runs on the encounter's own tick, which is
     * what makes an idle body react to the world as well as one in the middle of a route - an edge in flight is
     * re-proved by its own executor instead.</p>
     */
    private void maintainGuardianHold() {
        for (EnemyState state : List.copyOf(enemies.values())) {
            if (state.guardian == null) continue;
            if (state.mob.isRemoved() || !state.mob.isAlive()) continue;
            if (state.swim != null) continue;
            if (terrainFall.unit(state.mob.getUUID()) != null) continue;
            if (GuardianMovement.holds(level, state.mob, state.guardian)) {
                GuardianMotion.moving(state.mob, false);
                continue;
            }
            GuardianMovement.Node real = GuardianMovement.heldNode(level, state.mob).orElse(null);
            if (real != null) {
                state.guardian = real;
                state.cell = real.cell();
                continue;
            }
            startGuardianFall(state);
        }
    }

    /**
     * The mixin-facing view of one controlled enderman.
     *
     * <p>Everything it answers is read from the encounter's live state and re-validated against the live world,
     * so a stale handler can never move a released unit or charge a finished encounter.</p>
     */
    private final class EndermanHandler implements EndermanLandingHandler {
        private final EnemyState state;

        private EndermanHandler(EnemyState state) {
            this.state = state;
        }

        /**
         * The landing gate: the point vanilla is about to use, after every event listener re-pointed it.
         *
         * <p>Answers only inside a request the encounter itself opened. The point must still be within this
         * ruleset's range of where the body really stood when the request began, must not be the cell it already
         * occupies, must be a real supported stand, and - when the request exists to leave water or rain - must
         * really be dry. Anything else is refused before the body moves.</p>
         */
        @Override
        public boolean tactical$mayUseLanding(EnderMan enderman, double x, double y, double z) {
            if (!liveEndermanState(state) || state.mob != enderman) return false;
            EndermanRequest request = state.endermanRequest;
            if (request == null || request.attempts >= request.attemptsAllowed) return false;
            request.attempts++;
            EndermanLanding.Landing landing = EndermanLanding.resolve(level, enderman, x, y, z);
            if (landing == null) return false;
            // The upper bound is about the point that will really be used, not about the proposal.
            if (request.originFeet.distanceTo(landing.feet()) > BattleRules.ENDERMAN_TELEPORT_RANGE) return false;
            // A "relocation" onto the cell it already occupies is a paid no-op, and its real feet prove it.
            if (landing.cell().equals(request.originCell)
                    && request.originFeet.distanceTo(landing.feet()) < 0.5D) return false;
            // The purpose the request was opened for has to survive the event's own answer as well.
            if (request.escape && EndermanLanding.exposed(level, enderman, landing.feet())) return false;
            if (!EndermanLanding.legal(level, enderman, landing,
                    cell -> occupiedByOthers(state, cell), zone)) return false;
            request.allowed = landing;
            return true;
        }

        /**
         * One real damage call: vanilla's own path first, then at most the one reaction the native
         * projectile/potion branch is allowed.
         *
         * <p>Vanilla answers the branch with {@code true} exactly when one of its own free teleports succeeded;
         * this ruleset keeps that immunity but replaces the free dodge with one bounded, paid one, so a
         * legitimate projectile or water-bottle hit stays absorbed while the relocation itself may be refused.
         * Everything else - a plain melee, a blast, an unowned environment hit, an invulnerable source - keeps
         * vanilla's own answer and never buys a dodge.</p>
         */
        @Override
        public boolean tactical$hurt(EnderMan enderman, DamageSource source, float amount,
                                     java.util.function.BooleanSupplier vanillaHurt) {
            if (!liveEndermanState(state) || state.mob != enderman) return vanillaHurt.getAsBoolean();
            // One hurt, one reaction: a nested damage call inside this one reuses the outer decision.
            if (state.endermanHurtDepth > 0) return vanillaHurt.getAsBoolean();
            boolean branch = endermanDamageBranch(source);
            boolean invulnerable = enderman.isInvulnerableTo(source);
            state.endermanHurtDepth++;
            state.endermanHurtBranch = branch;
            try {
                // Vanilla's own damage path first: the clean-water hit, the real melee damage and the death
                // handling are vanilla's, and vanilla's own order settles the bottle before any dodge.
                boolean vanilla = vanillaHurt.getAsBoolean();
                if (!branch || invulnerable || !enderman.isAlive() || enderman.isRemoved()) return vanilla;
                boolean moved = endermanReaction(state, enderman, source);
                // A successful paid dodge replaces vanilla's successful teleport answer; a rejected dodge
                // keeps the native hurt result (including false for an immune arrow/trident hit).
                return vanilla || moved;
            } finally {
                state.endermanHurtDepth--;
                state.endermanHurtBranch = false;
            }
        }

        @Override
        public boolean tactical$ownsWaterClock(EnderMan enderman) {
            return liveEndermanState(state) && state.mob == enderman;
        }

        /**
         * A vanilla free relocation was attempted for this unit.
         *
         * <p>The dodge loop of one projectile/potion hit is not an escape request: that hit is answered by the
         * one bounded reaction, and turning every refused attempt into a paid escape next turn would let a
         * bystander's arrow cost this unit AP. Only a genuinely unowned environmental escape survives.</p>
         */
        @Override
        public void tactical$onFreeTeleportRefused(EnderMan enderman) {
            if (!liveEndermanState(state) || state.mob != enderman) return;
            if (state.endermanHurtDepth > 0 && state.endermanHurtBranch) return;
            state.endermanPendingEscape = true;
        }
    }

    /**
     * Vanilla's own projectile/potion branch of {@code EnderMan.hurt}, read from its own condition.
     *
     * <p>That branch is the only place vanilla dodges a hit for free, so it is the only place this ruleset may
     * replace the dodge with its bounded, paid one. A plain melee, a blast or an unowned environment hit never
     * teleports a vanilla enderman and therefore never buys a reaction here.</p>
     */
    private static boolean endermanDamageBranch(DamageSource source) {
        return source != null && (source.is(net.minecraft.tags.DamageTypeTags.IS_PROJECTILE)
                || source.getDirectEntity() instanceof ThrownPotion);
    }

    /** The cells this enderman's real 2.9 high body could really stand in, from the same gate as its landings. */
    private List<GridPos> endermanEdges(EnemyState state, List<GridPos> edges) {
        if (!(state.mob instanceof EnderMan enderman)) return edges;
        List<GridPos> legal = new ArrayList<>(edges.size());
        for (GridPos edge : edges) {
            EndermanLanding.Landing landing = new EndermanLanding.Landing(edge, feetAtCell(state, edge));
            if (EndermanLanding.legal(level, enderman, landing, cell -> false, zone)) legal.add(edge);
        }
        return legal;
    }

    /**
     * A short affordable walk out of water or rain, or an empty path when there is none.
     *
     * <p>The route is the same terrain the movement code validates against, and it is limited by what this own
     * turn can really pay for. Walking toward the opponent is never a substitute for it: the whole point is
     * leaving the exposed cell, so a route that ends anywhere else is not this answer.</p>
     */
    private List<GridPos> dryEscapePath(EnemyState state) {
        if (state == null || !isEndermanActor(state.mob)) return List.of();
        if (!liveEndermanState(state)) return List.of();
        if (!(state.mob instanceof EnderMan enderman) || !isActorTurn(state.mob)) return List.of();
        int moveCost = Math.max(1, state.moveCost);
        int budget = Math.min(state.ap / moveCost, 8);
        if (budget <= 0) return List.of();
        if (!EndermanLanding.exposed(level, enderman, enderman.position())) return List.of();
        java.util.Map<GridPos, GridPos> parent = new LinkedHashMap<>();
        java.util.Map<GridPos, Integer> depth = new LinkedHashMap<>();
        java.util.ArrayDeque<GridPos> frontier = new java.util.ArrayDeque<>();
        parent.put(state.cell, null);
        depth.put(state.cell, 0);
        frontier.add(state.cell);
        int examined = 0;
        GridPos dry = null;
        while (!frontier.isEmpty() && dry == null) {
            GridPos from = frontier.poll();
            int step = depth.get(from);
            if (step >= budget) continue;
            for (GridPos next : endermanEdges(state, navigator.neighbours(from))) {
                if (parent.containsKey(next) || occupiedByOthers(state, next) || !zone.contains(next)) continue;
                parent.put(next, from);
                depth.put(next, step + 1);
                if (++examined > 512) return List.of();
                if (!EndermanLanding.exposed(level, enderman, feetAtCell(state, next))) {
                    dry = next;
                    break;
                }
                frontier.add(next);
            }
        }
        if (dry == null) return List.of();
        java.util.LinkedList<GridPos> path = new java.util.LinkedList<>();
        for (GridPos at = dry; at != null && !at.equals(state.cell); at = parent.get(at)) path.addFirst(at);
        return List.copyOf(path);
    }

    private AiContext aiContext(EnemyState state) {
        LivingEntity opponent = actionOpponent(state);
        GridPos opponentCell = participantCell(opponent);
        // No-op planning is guarded by planEnemyTurn/afterMovement; retain non-null cells for old adapters.
        GridPos selectedCell = opponentCell == null ? state.cell : opponentCell;
        return new AiContext() {
            public Mob actor() { return state.mob; }
            public GridPos actorCell() { return state.cell; }
            public LivingEntity target() { return opponent; }
            public GridPos targetCell() { return selectedCell; }
            public GridPos playerCell() { return targetCell(); }
            public int ap() { return state.ap; }
            public int moveCost() { return state.moveCost; }
            public boolean flying() { return state.flying; }
            public List<SkillAvailability> availableSkills() { return List.copyOf(TacticalSkills.available(ServerBattle.this, state.mob)); }
            public boolean castSkill(ResourceLocation id, SkillTarget target) {
                if (state.skillUsed || !isActorTurn(state.mob) || isBusy()) return false;
                boolean success = TacticalSkills.cast(ServerBattle.this, state.mob, id, target);
                if (success) state.skillUsed = true;
                return success;
            }
            public List<GridPos> airNeighbors(GridPos from) { return AerialMovement.neighbors(level, state.mob, from, state.airOffset, this::occupied, zone::contains); }
            public List<GridPos> pathToPlayer() {
                if (opponent == null) return List.of();
                if (state.flying) return AerialMovement.approach(state.cell, state.ap / Math.max(1, state.moveCost), this::airNeighbors,
                        c -> inMeleeRange(c, selectedCell), c -> c.manhattanDistance(selectedCell));
                // A drowned crosses water: its route comes from the same amphibious edges its steps are
                // validated against, and the opponent's own cell stays a legal final edge so the approach can
                // end in melee exactly as the ground route does.
                if (state.amphibious) return AerialMovement.approach(state.cell,
                        state.ap / Math.max(1, state.moveCost),
                        cell -> {
                            List<GridPos> edges = new java.util.ArrayList<>(
                                    ServerBattle.this.amphibiousNeighbours(state, cell));
                            if (AerialMovement.adjacent(cell, selectedCell)) edges.add(selectedCell);
                            return edges;
                        },
                        c -> inMeleeRange(c, selectedCell), c -> c.manhattanDistance(selectedCell));
                return navigator.path(state.cell, selectedCell, ServerBattle.this::passable, 4096, true);
            }
            public List<GridPos> standableNeighbors(GridPos cell) {
                if (state.flying) return airNeighbors(cell);
                if (state.amphibious) return ServerBattle.this.amphibiousNeighbours(state, cell);
                // A door-capable actor asks the door-aware view, so the cells it was planned through - an
                // already open doorway included - are exactly the cells its movement is validated against.
                DoorRouteTerrain terrain = doorTerrain(state);
                List<GridPos> edges = terrain == null ? navigator.neighbours(cell) : terrain.enterableNeighbours(cell);
                // An enderman is 2.9 blocks tall: the two-block grid view would walk it through a hole its real
                // body cannot pass. Its own walk view is therefore the same full-body gate its landings use.
                if (!isEndermanActor(state.mob)) return edges;
                return endermanEdges(state, edges);
            }
            public boolean occupied(GridPos cell) {
                for (PlayerMember member : members.values())
                    if (member.state.cell().equals(cell)) return true;
                for (EnemyState other : enemies.values())
                    if (other != state && other.mob.isAlive() && !other.mob.isRemoved() && other.cell.equals(cell)) return true;
                return false;
            }
            public boolean inMeleeRange(GridPos from, GridPos to) {
                if (state.flying) return Math.abs(from.x()-to.x())<=1 && Math.abs(from.y()-to.y())<=1 && Math.abs(from.z()-to.z())<=1;
                // A drowned's cell adjacency is not reach: its feet depend on the medium, so the real attack box is
                // evaluated at the position it would really hold on that cell, exactly as the native attack does.
                if (state.amphibious || isEndermanActor(state.mob))
                    return ServerBattle.this.amphibiousMeleeReach(state, from, opponent);
                return ServerBattle.inMeleeRange(from,to);
            }
            public boolean hasLineOfSight(GridPos from, GridPos to) { return ServerBattle.this.hasLineOfSight(from,to,state.mob); }
            // ---- surface policy: only the exact two vanilla spider types answer these ----
            public SpiderSurface.Node surfaceHere() { return state.spider == null ? null : state.spider.node(); }
            public List<SpiderSurface.Node> surfaceNeighbours(SpiderSurface.Node from) {
                if (state.spider == null || from == null) return List.of();
                return SpiderSurface.neighbours(level, state.mob, from, this::occupied, zone::contains);
            }
            public boolean surfaceLegal(SpiderSurface.Node node) {
                return state.spider != null && node != null && SpiderSurface.isLegal(level, state.mob, node);
            }
            public boolean surfaceMeleeReach(SpiderSurface.Node node) {
                return state.spider != null && node != null && spiderMeleeReach(state, node, opponent);
            }
            public boolean surfaceInsideZone(SpiderSurface.Node node) {
                return state.spider != null && node != null && SpiderSurface.bodyInsideZone(state.mob, node, zone::contains);
            }
            public boolean surfaceRouteHolds(List<SpiderSurface.Node> route) {
                return state.spider != null && spiderRouteHolds(state, state.spider.node(), route);
            }
            public int surfaceEdgeBudget() { return spiderEdgeBudget(state); }
            // ---- slime family: real body, real hop edges, native contact ----
            public boolean slimeContext() { return SlimeGround.supports(state.mob) && state.slime != null; }
            public SlimeGround.Node slimeHere() { return state.slime; }
            public List<SlimeGround.Node> slimeNeighbours(SlimeGround.Node from) {
                if (state.slime == null || from == null) return List.of();
                return SlimeGround.neighbours(level, state.mob, from, opponentCell == null ? state.cell : opponentCell,
                        this::occupied, zone::contains);
            }
            public boolean slimeRouteHolds(List<SlimeGround.Node> route) {
                return state.slime != null && ServerBattle.this.slimeRouteHolds(state, route);
            }
            public int slimeEdgeBudget() { return ServerBattle.this.slimeEdgeBudget(state); }
            public List<SlimeGround.Node> slimeApproach() { return ServerBattle.this.slimeApproach(state); }
            public boolean slimeContactReaches(SlimeGround.Node node) {
                return ServerBattle.this.slimeContactReaches(state, node);
            }
            public int slimeContactCost() { return ServerBattle.this.slimeContactCost(state); }
            public boolean slimeContact() { return ServerBattle.this.slimeContact(state); }
            // ---- guardian family: real water body, swept 3D edges, native sight ----
            public boolean guardianContext() { return GuardianMovement.supports(state.mob) && state.guardian != null; }
            public GuardianMovement.Node guardianHere() { return state.guardian; }
            public List<GuardianMovement.Node> guardianNeighbours(GuardianMovement.Node from) {
                if (state.guardian == null || from == null) return List.of();
                return GuardianMovement.neighbours(level, state.mob, from,
                        opponentCell == null ? state.cell : opponentCell, state.airOffset,
                        this::occupied, zone::contains);
            }
            public boolean guardianRouteHolds(List<GuardianMovement.Node> route) {
                return state.guardian != null && ServerBattle.this.guardianRouteHolds(state, route);
            }
            public int guardianEdgeBudget() { return ServerBattle.this.guardianEdgeBudget(state); }
            public List<GuardianMovement.Node> guardianApproach() {
                return ServerBattle.this.guardianApproach(state);
            }
            public boolean guardianFiresFrom(GuardianMovement.Node node) {
                return ServerBattle.this.guardianFiresFrom(state, node);
            }
            public int guardianBeamCost() { return ServerBattle.this.guardianBeamCost(state); }
            public boolean guardianBeamReady() { return ServerBattle.this.guardianBeamReady(state); }
            public boolean guardianBeam() { return ServerBattle.this.startGuardianBeam(state); }
            public int evokerFangsCost() { return ServerBattle.this.evokerFangsCost(state); }
            public boolean evokerFangsReady() { return ServerBattle.this.evokerFangsReady(state); }
            public int evokerSummonCost() { return ServerBattle.this.evokerSummonCost(state); }
            public boolean evokerSummonReady() { return ServerBattle.this.evokerSummonReady(state); }
            public int vexChargeCost() { return ServerBattle.this.vexChargeCost(state); }
            public boolean vexChargeReady() { return ServerBattle.this.vexChargeReady(state); }
            public boolean canLeap() { return spiderCanLeap(state); }
            public int leapCost() { return spiderLeapCost(state); }
            public int meleeCost() { return mobMeleeCost(state); }
            public int rangedCost() { return mobRangedCost(state); }
            public boolean canRangedAttack(GridPos from) { return canShootFrom(state, opponent, from); }
            public void rangedAttackPlayer() { ServerBattle.this.shootOpponent(state); }
            public int fireballCost() { return blazeVolleyCost(state); }
            public boolean canFireballFrom(GridPos from) {
                return ServerBattle.this.canFireballFrom(state, opponent, from);
            }
            public boolean inNativeMeleeReach(GridPos from) {
                return ServerBattle.this.inNativeMeleeReach(state, opponent, from);
            }
            public boolean fireballVolley() { return ServerBattle.this.startBlazeVolley(state); }
            public void attackPlayer() { ServerBattle.this.attackPlayer(state); }
            public WitchState witch() { return witchState(state); }
            public boolean canThrowFrom(GridPos from) { return ServerBattle.this.canThrowFrom(state, opponent, from); }
            public boolean drinkPotion(WitchBrew brew) { return ServerBattle.this.drinkPotion(state, brew); }
            public boolean throwPotion(WitchBrew brew) { return ServerBattle.this.throwPotion(state, brew); }
            public int tridentCost() { return ServerBattle.this.mobTridentCost(state); }
            public boolean canThrowTridentFrom(GridPos from) {
                return ServerBattle.this.canThrowTridentFrom(state, opponent, from);
            }
            public boolean throwTrident() { return ServerBattle.this.throwTrident(state); }
            public ShulkerState shulker() { return shulkerState(state); }
            public boolean shulkerShot() { return ServerBattle.this.shulkerShot(state); }
            public boolean shulkerTeleport() { return ServerBattle.this.shulkerTeleport(state); }
            public BreezeState breeze() { return breezeState(state); }
            public boolean breezeShot() { return ServerBattle.this.breezeShot(state); }
            public boolean breezeJump() { return ServerBattle.this.breezeJump(state); }
            public List<GridPos> breezeSlide() { return ServerBattle.this.breezeSlide(state); }
            public EndermanState enderman() { return endermanState(state); }
            public int teleportCost() { return ServerBattle.this.endermanTeleportCost(state); }
            public boolean canTeleport() { return endermanCanTeleport(state); }
            public boolean teleport() { return ServerBattle.this.teleport(state); }
            public List<GridPos> dryEscapePath() { return ServerBattle.this.dryEscapePath(state); }
            public void clearPendingDrink() { state.pendingDrink = null; }
            public VindicatorRoute vindicator() { return vindicatorRoute(state); }
            public boolean breakDoor(DoorRoutePlanner.Door door) { return ServerBattle.this.breakDoor(state, door); }
            public void log(String text) { journal.record("enemy",text); }

            /**
             * The structured outlet: the row is stored as structure and resolved per client.
             *
             * <p>Preferring this over {@link #log(String)} is what keeps an AI warning out of one language:
             * the producer never turns it into text, so there is nothing to translate back later.</p>
             */
            @Override public boolean logLocalized(Component text) { journal.record("enemy", text); return true; }
        };
    }

    private void resolveAiAction(EnemyState enemy,AiAction action) {
        if(action.kind()==AiAction.Kind.MOVE||action.kind()==AiAction.Kind.DIVE) {
            List<GridPos> steps=action.path();
            if(steps.isEmpty()) {advanceTurn();return;}
            int attackCost=action.kind()==AiAction.Kind.DIVE?mobMeleeCost(enemy):0;
            long total=(long)steps.size()*enemy.moveCost+attackCost;
            if(total>enemy.ap){advanceTurn();return;}
            int cost=(int)total;
            enemy.ap-=cost;
            enemyDiveReservedCost=attackCost;
            enemyDiveAttackIndex=action.kind()==AiAction.Kind.DIVE?action.attackIndex():-1;enemyDiveAttacked=false;
            enemyPath=List.copyOf(steps);enemyPathIndex=0;enemyStepping=false;enemyMoving=true;
            if(enemy.flying)journal.record("enemy",BattleText.translatable(BattleText.KEY_ENEMY_FLIGHT_MOVE,
                    BattleText.name(enemy.mob), cost));
            journal.record("move",BattleText.translatable(BattleText.KEY_ENEMY_MOVE,
                    BattleText.name(enemy.mob), BattleText.literal(steps.get(steps.size()-1).toString())));
            sendState();return;
        }
        if(action.kind()==AiAction.Kind.SURFACE_MOVE) {
            /* One surface route for a spider. The plan is re-proved node by node against the live world and the
               price is charged once, per edge, exactly like an ordinary move: the unwalked edges are given back
               when the world changes under it, and movement never touches the success counter. */
            List<SpiderSurface.Node> nodes=action.surface();
            if(enemy.spider==null||nodes.isEmpty()||!spiderRouteHolds(enemy,enemy.spider.node(),nodes)) {advanceTurn();return;}
            long total=(long)nodes.size()*enemy.moveCost;
            if(total>enemy.ap){advanceTurn();return;}
            enemy.ap-=(int)total;
            if (DeveloperTrace.enabled()) {
                StringBuilder route = new StringBuilder();
                for (SpiderSurface.Node node : nodes) route.append(' ').append(node);
                Tactical.LOGGER.info("[Tactical] dev-trace spider route session={} tick={} uuid={} from={} "
                                + "budget={} cost={} route={}",
                        session.sessionId(), ticks, enemy.mob.getUUID(), enemy.spider.node(),
                        spiderEdgeBudget(enemy), total, route);
            }
            enemy.spider.beginRoute(nodes);
            enemyPath=List.of();enemyPathIndex=0;enemyStepping=false;enemyMoving=true;
            journal.record("move",BattleText.translatable(BattleText.KEY_ENEMY_MOVE,
                    BattleText.name(enemy.mob), BattleText.literal(nodes.get(nodes.size()-1).cell().toString())));
            sendState();return;
        }
        if (action.kind() == AiAction.Kind.SLIME_HOP) {
            /* One hop route for this family. The plan is re-proved edge by edge against the live world before the
               body leaves its node, and the price is charged once, per edge, exactly like an ordinary move: the
               edges it will not walk are given back, and movement never touches the success counter. */
            List<SlimeGround.Node> nodes = action.hop();
            if (enemy.slime == null || nodes.isEmpty() || enemy.hop != null
                    || nodes.size() > slimeEdgeBudget(enemy) || !slimeRouteHolds(enemy, nodes)) {
                advanceTurn();
                return;
            }
            long total = (long) nodes.size() * enemy.moveCost;
            if (total > enemy.ap) { advanceTurn(); return; }
            enemy.ap -= (int) total;
            enemy.hop = new HopRun(nodes, (int) total, turnEpoch());
            enemyPath = List.of();
            enemyPathIndex = 0;
            enemyStepping = false;
            enemyMoving = true;
            enemy.mob.setDeltaMovement(Vec3.ZERO);
            enemy.mob.fallDistance = 0.0F;
            journal.record("move", BattleText.translatable(BattleText.KEY_ENEMY_MOVE,
                    BattleText.name(enemy.mob), BattleText.literal(nodes.get(nodes.size() - 1).cell().toString())));
            if (DeveloperTrace.enabled()) {
                StringBuilder route = new StringBuilder();
                for (SlimeGround.Node node : nodes) route.append(' ').append(node.cell());
                Tactical.LOGGER.info("[Tactical] dev-trace slime hop commit session={} tick={} uuid={} from={} "
                                + "budget={} cost={} route={}", session.sessionId(), ticks, enemy.mob.getUUID(),
                        enemy.slime.cell(), slimeEdgeBudget(enemy), total, route);
            }
            sendState();
            return;
        }
        if (action.kind() == AiAction.Kind.GUARDIAN_SWIM) {
            /* One water route for this family. The plan is re-proved node by node and edge by edge against the live
               world before the body leaves its node, and the price is charged once, per edge, exactly like an
               ordinary move: the edges it will not swim are given back, and movement never touches the success
               counter. The beam itself is its own action, resolved only after the route really arrived and only when
               the water it reached can still fire. */
            List<GuardianMovement.Node> nodes = action.swim();
            if (enemy.guardian == null || nodes.isEmpty() || enemy.swim != null
                    || nodes.size() > guardianEdgeBudget(enemy) || !guardianRouteHolds(enemy, nodes)) {
                advanceTurn();
                return;
            }
            long total = (long) nodes.size() * enemy.moveCost;
            if (total > enemy.ap) { advanceTurn(); return; }
            enemy.ap -= (int) total;
            enemy.swim = new SwimRun(nodes, (int) total, turnEpoch());
            enemyPath = List.of();
            enemyPathIndex = 0;
            enemyStepping = false;
            enemyMoving = true;
            enemy.mob.setDeltaMovement(Vec3.ZERO);
            enemy.mob.fallDistance = 0.0F;
            journal.record("move", BattleText.translatable(BattleText.KEY_ENEMY_MOVE,
                    BattleText.name(enemy.mob), BattleText.literal(nodes.get(nodes.size() - 1).cell().toString())));
            if (DeveloperTrace.enabled()) {
                StringBuilder route = new StringBuilder();
                for (GuardianMovement.Node node : nodes) route.append(' ').append(node.cell());
                Tactical.LOGGER.info("[Tactical] dev-trace guardian swim commit session={} tick={} uuid={} from={} "
                                + "budget={} cost={} route={}", session.sessionId(), ticks, enemy.mob.getUUID(),
                        enemy.guardian.cell(), guardianEdgeBudget(enemy), total, route);
            }
            sendState();
            return;
        }
        if (action.kind() == AiAction.Kind.SLIME_CONTACT) {
            /* One native contact: the server re-proves the locked opponent, the real attack box at those feet, the
               real eye line, the size's own damage ability and the frozen price, and charges only when the hurt
               call inside vanilla's dealDamage really reported a hit. Nothing here writes a damage number. */
            // One contact per own turn, whether it landed or not: this turn's main action is spent either way,
            // exactly like a refused melee. Without this a body whose box no longer reaches would retry the
            // same call on every tick of its own turn.
            slimeContact(enemy);
            advanceTurn();
            return;
        }
        if (action.kind() == AiAction.Kind.SPIDER_LEAP) {
            /* One short leap. The one proposal of this own turn is the only thing it may fly, and it is re-proved
               here against the live world before the body leaves the floor: the take-off node it really holds, the
               landing, the price, the unused quota and every frame of the arc. Nothing is charged here - the price
               is frozen and taken out of the pool on the first frame that really displaces the body. */
            SpiderLeap.Proposal proposal = spiderLeapProposal(enemy);
            int cost = spiderLeapCost(enemy);
            if (enemy.spider == null || enemy.leap != null || cost <= 0 || enemy.ap < cost
                    || enemy.spiderLeapsUsed > 0 || !spiderLeapStillHolds(enemy, proposal)) {
                advanceTurn();
                return;
            }
            enemy.leap = new LeapRun(proposal, enemy.mob.position(), cost, turnEpoch());
            enemyPath = List.of();
            enemyPathIndex = 0;
            enemyStepping = false;
            enemyMoving = true;
            enemy.mob.setDeltaMovement(Vec3.ZERO);
            enemy.mob.fallDistance = 0.0F;
            journal.record("enemy", BattleText.translatable(BattleText.KEY_ENEMY_LEAP,
                    BattleText.name(enemy.mob), BattleText.literal(proposal.landing().cell().toString())));
            if (DeveloperTrace.enabled()) {
                Tactical.LOGGER.info("[Tactical] dev-trace spider leap commit session={} tick={} uuid={} "
                                + "from={} landing={} cost={} ap={}", session.sessionId(), ticks,
                        enemy.mob.getUUID(), proposal.from(), proposal.landing(), cost, enemy.ap);
            }
            sendState();
            return;
        }
        if (action.kind() == AiAction.Kind.BREEZE_JUMP) {
            /* One native long jump. It is not an instant attack and it is not a walk: the body inhales for the
               native ten ticks and then flies one arc this encounter proves frame by frame before every write.
               Nothing is charged before the first real displacement, and the encounter's own step owns the body
               until it lands or the arc stops being real. */
            if (!breezeJump(enemy)) {
                if (DeveloperTrace.enabled()) {
                    Tactical.LOGGER.info("[Tactical] dev-trace breeze jump commit refused session={} tick={} "
                            + "uuid={} ap={} busy={}", session.sessionId(), ticks, enemy.mob.getUUID(), enemy.ap,
                            isBusy());
                }
                advanceTurn();
                return;
            }
            // The adapter's own record of the resolved kind is what restricts the follow-up after the landing to
            // exactly one shot or the end.
            TacticalMobAi adapter = ai.adapter(enemy.mob);
            if (adapter != null) adapter.onActionResolved(action.kind());
            enemyMoving = true;
            enemyStepping = false;
            enemyPath = List.of();
            enemyPathIndex = 0;
            sendState();
            return;
        }
        if (action.kind() == AiAction.Kind.GUARDIAN_BEAM) {
            /* One native charged beam. The server re-proves the locked opponent, the held water node, vanilla's own
               line of sight and distance band, the captured native goal and the frozen quote, then starts that body's
               own goal - a target set through the native setter, the native pre-heat, the native charge, the two
               native hits in vanilla's order. Nothing is charged here: the price is committed once, at settlement,
               and only for a real hit. The beam owns the turn until it hands it back itself. */
            if (!startGuardianBeam(enemy)) advanceTurn();
            return;
        }
        if (action.kind() == AiAction.Kind.EVOKER_SUMMON_VEX) {
            String summonActor = enemy.mob.getUUID().toString();
            long summonEpoch = turnEpoch();
            /* One native vex summon. The server re-proves the locked opponent, the ground the body really stands on,
               the free hostile seat, the captured native goal and the frozen quote, then starts that body's own summon
               goal - a target set through the native setter and the native warmup. Nothing is charged here: the price
               is committed once, at the moment the release really registers at least one child, and a release that
               registers none charges nothing. Every child it really produced is admitted through the one roster
               transaction and leaves the turn with its own seat and its own resources. */
            if (!startEvokerSummon(enemy)
                    && !finished && !ending && summonActor.equals(queue.current()) && summonEpoch == turnEpoch()) {
                // Only this very actor's own turn is spent: a launch that a synchronous callback interrupted must
                // not consume the next unit's action.
                advanceTurn();
            }
            return;
        }
        if (action.kind() == AiAction.Kind.EVOKER_FANGS) {
            String fangActor = enemy.mob.getUUID().toString();
            long fangEpoch = turnEpoch();
            /* One native fang cast. The same shape: the server re-proves the locked opponent, the ground the body
               really stands on, the loaded spell area, the captured native goal and the frozen quote, then starts
               that body's own spell goal - a target set through the native setter and the native warmup. Nothing is
               charged here: the price is committed once, at the moment the release really places at least one fang,
               and a release that places none charges nothing. The cast owns the turn until the fangs it placed are
               gone. */
            if (!startEvokerFangs(enemy)
                    && !finished && !ending && fangActor.equals(queue.current()) && fangEpoch == turnEpoch()) {
                // Only this very actor's own turn is spent: a launch that a synchronous callback interrupted must
                // not consume the next unit's action.
                advanceTurn();
            }
            return;
        }
        if (action.kind() == AiAction.Kind.VEX_CHARGE) {
            String chargeActor = enemy.mob.getUUID().toString();
            long chargeEpoch = turnEpoch();
            /* One native vex charge. The server re-proves the locked opponent, the charge band, both bodies' place in
               this battlefield, the open channel to the first contact point, the captured native goal and the frozen
               quote, then starts that body's own charge goal. Nothing is charged here: the price is committed once, by
               the first legal real displacement of the flight, and a charge refused before it left its feet costs
               nothing. The charge owns the turn until it settles or is given up. */
            if (!startVexCharge(enemy)
                    && !finished && !ending && chargeActor.equals(queue.current()) && chargeEpoch == turnEpoch()) {
                // Only this very actor's own turn is spent: a launch that a callback interrupted must not consume
                // the next unit's action.
                advanceTurn();
            }
            return;
        }
        if (targetedAction(action.kind()) && targetLost(enemy)) {
            // The opponent this action was planned against is gone. One bounded replan is allowed; anything
            // more would be an endless search for a new victim inside one turn.
            if (finished || !enemy.mob.getUUID().toString().equals(queue.current())) return;
            if (replanAfterLostTarget(enemy)) return;
            advanceTurn();
            return;
        }
        AiResolution result=ai.resolveInstant(aiContext(enemy),action);
        if(result==AiResolution.ROSTER_CHANGED) {
            removeDeadEnemies();
            pruneMembers();
            return;
        }
        if (result == AiResolution.RELOCATED) {
            // The same own turn continues after a controlled relocation, with exactly one follow-up and no fresh
            // plan, no second relocation and no new walk inside this turn. Which follow-up is legal depends on
            // which relocation was taken, because the two have different vocabularies:
            //   * an enderman's native teleport continues with a melee or its end;
            //   * a shell's maneuver exists to buy a shot, so it continues with one shot or its end - and that
            //     shot goes through the ordinary SHULKER_SHOT commit, so it is priced and billed exactly once.
            if (finished || !enemy.mob.getUUID().toString().equals(queue.current())) return;
            boolean shellManeuver = action.kind() == AiAction.Kind.SHULKER_TELEPORT;
            AiAction followUp = ai.afterMovement(aiContext(enemy));
            boolean allowed = shellManeuver
                    ? followUp.kind() == AiAction.Kind.SHULKER_SHOT || followUp.kind() == AiAction.Kind.END_TURN
                    : followUp.kind() == AiAction.Kind.MELEE || followUp.kind() == AiAction.Kind.END_TURN;
            if (!allowed) followUp = AiAction.endTurn();
            resolveAiAction(enemy, followUp);
            return;
        }
        if (finished || !enemy.mob.getUUID().toString().equals(queue.current())) return;
        if(pendingEnemyShot!=null && rangedBusy()) return;
        // The salvo owns the turn until it hands back itself; advancing here would cut its own charge short.
        if (blazeVolley != null) return;
        // The presented drink settles itself and only then hands the turn over.
        if (witchDrinking()) return;
        // A breeze's own native charge owns the turn while it runs: inhale, one facing decision, the real
        // projectile, then recovery. The controller hands the turn back itself once that timeline is over.
        if (breezes.busy()) return;
        advanceTurn();
    }

    private void planEnemyTurn() {
        String id=queue.current();
        if(id==null) {finish(BattleText.endReason(BattleText.End.EMPTY_QUEUE));return;}
        EnemyState enemy=enemies.get(UUID.fromString(id));
        // A commanded companion is never played by the AI: its slot waits for its controller's order.
        if(enemy==null || enemy.companionAdapter != null) {if(enemy==null)advanceTurn();return;}
        if(!lockOpponent(enemy)) {advanceTurn();return;}
        AiAction planned = ai.planTurn(aiContext(enemy));
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace planned action session={} tick={} uuid={} kind={} cell={} "
                            + "ap={}", session.sessionId(), ticks, enemy.mob.getUUID(), planned.kind(), enemy.cell,
                    enemy.ap);
        }
        resolveAiAction(enemy, planned);
    }

    // ------------------------------------------------------------------
    // hand-commanded companions
    // ------------------------------------------------------------------

    /** True when this exact entity is a hand-commanded companion of this encounter. */
    public boolean isCompanion(LivingEntity actor) {
        if (actor == null || actor instanceof ServerPlayer || finished) return false;
        EnemyState state = enemies.get(actor.getUUID());
        return state != null && state.mob == actor && state.companionAdapter != null;
    }

    /** The controller of that companion, or null when the actor is not one. */
    public UUID companionOwner(LivingEntity actor) {
        if (actor == null) return null;
        EnemyState state = enemies.get(actor.getUUID());
        return state != null && state.mob == actor ? state.companionOwner : null;
    }

    /** Living companions of one controller, in recruitment order. */
    public List<Mob> companionsOf(UUID ownerId) {
        if (ownerId == null || finished) return List.of();
        List<Mob> result = new ArrayList<>();
        for (EnemyState state : enemies.values()) {
            if (state.companionAdapter == null || !ownerId.equals(state.companionOwner)) continue;
            if (state.mob.isAlive() && !state.mob.isRemoved() && state.mob.level() == level) result.add(state.mob);
        }
        return List.copyOf(result);
    }

    public int companionCount() {
        if (finished) return 0;
        int count = 0;
        for (EnemyState state : enemies.values()) {
            if (state.companionAdapter == null) continue;
            if (state.mob.isAlive() && !state.mob.isRemoved() && state.mob.level() == level) count++;
        }
        return count;
    }

    /**
     * Whether this companion's adapter declares one order right now.
     *
     * <p>Read live on every intent from the adapter, never from a client payload and never from the snapshot
     * the client was shown: a companion that offers fewer orders cannot be talked into one it did not declare,
     * and an adapter that changes its mind takes effect on the next order.</p>
     */
    private boolean companionAllows(EnemyState state, CompanionAbility ability) {
        if (state == null || state.companionAdapter == null || ability == null) return false;
        int abilities;
        try {
            abilities = state.companionAdapter.abilities(state.mob);
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] companion ability query failed for {}; refusing the order",
                    state.mob.getUUID(), failure);
            return false;
        }
        return (abilities & ability.mask()) != 0;
    }

    /** One refusal line per undeclared order, so a player learns why instead of seeing nothing happen. */
    private void rejectUndeclared(EnemyState state, CompanionAbility ability) {
        Tactical.LOGGER.info("[Tactical] companion {} has no {} order", state.mob.getUUID(), ability);
        reject(BattleText.translatable(BattleText.KEY_REJECT_COMPANION_ORDER));
    }

    /** The orders this companion offers, as a {@link CompanionAbility} mask; 0 for anything else. */
    public int companionAbilities(LivingEntity actor) {
        EnemyState state = actor == null ? null : enemies.get(actor.getUUID());
        if (state == null || state.mob != actor || state.companionAdapter == null) return 0;
        return state.companionAdapter.abilities(state.mob);
    }

    /** The companion acting right now, if it is this member's: the only actor that member may order. */
    public LivingEntity commandCompanionOf(ServerPlayer player) {
        if (player == null || finished) return null;
        EnemyState state = actingCompanion();
        return state != null && player.getUUID().equals(state.companionOwner) ? state.mob : null;
    }

    /**
     * True while this player may issue an order at all: their own turn, or the turn of the companion that
     * resolves to them right now. Inventory, growth, blocks and fleeing keep using their own stricter gates.
     */
    public boolean isCommandTurn(ServerPlayer player) {
        if (player == null || finished) return false;
        EnemyState state = actingCompanion();
        if (state != null) return player.getUUID().equals(state.companionOwner);
        return isPlayerTurnNow(player);
    }

    /** The feet cell of whatever actor this player currently commands (their body, or their companion). */
    public GridPos commandCell(ServerPlayer player) {
        LivingEntity companion = commandCompanionOf(player);
        return companion == null ? playerCell(player) : currentActorCell(companion);
    }

    /** Reach of the active command; companion ATTACK is melee-only in this version. */
    public int commandWeaponRange(ServerPlayer player, GridPos target) {
        return commandCompanionOf(player) != null ? 1 : weaponRangeFor(player, target);
    }

    /** Preview exactly the native melee that a companion command can execute, not an unimplemented shot. */
    public boolean commandAttackAllowed(ServerPlayer player, LivingEntity target) {
        LivingEntity companion = commandCompanionOf(player);
        if (companion == null) return weaponAttackAllowed(player, target);
        EnemyState state = enemies.get(companion.getUUID());
        EnemyState victim = target == null ? null : enemies.get(target.getUUID());
        if (state == null || state.mob != companion || victim == null || victim.mob != target
                || victim.side != BattleSide.HOSTILE || !target.isAlive() || target.isRemoved()
                || target.level() != level || !opposed(companion, target)
                || companion.getAttribute(Attributes.ATTACK_DAMAGE) == null
                || !companionAllows(state, CompanionAbility.ATTACK)) return false;
        return (inMeleeRange(state.cell, victim.cell) || targetBodyAdjacent(state.cell, target))
                && meleeLineOfSight(companion, state.cell, victim);
    }

    /** Companion ATTACK is native melee even when an adapter's mob happens to hold a ranged item. */
    public int commandWeaponKind(ServerPlayer player) {
        return commandCompanionOf(player) != null ? 0 : weaponKind(player);
    }

    /** Friendly roster budget: the older automatic friends and the controlled companions share it. */
    int friendlyCount() {
        int count = 0;
        for (EnemyState state : enemies.values()) {
            if (state.side != BattleSide.PLAYER) continue;
            if (state.mob.isAlive() && !state.mob.isRemoved() && state.mob.level() == level) count++;
        }
        return count;
    }

    private boolean friendlySlotsFull() {
        return friendlyCount() >= BattleParticipation.MAX_FRIENDLIES;
    }

    /**
     * Admit one hand-commanded companion. Explicit entry only: the older {@link #tryAddFriendly(Mob)} keeps
     * its automatic behaviour and is never converted into a controlled unit.
     *
     * <p>The controller comes from the adapter, and must already be a member of this encounter, so a
     * companion can never pull its owner into somebody else's battle. Everything the admission commits is
     * rolled back together when a later step throws.</p>
     */
    public boolean tryAddCompanion(Mob mob, CompanionAdapter adapter) {
        if (mob == null || adapter == null || finished || ending || queue.current() == null || members.isEmpty()
                || mob.level() != level || !mob.isAlive() || mob.isRemoved()
                || enemies.containsKey(mob.getUUID()) || departedCompanions.contains(mob.getUUID())
                || friendlySlotsFull()) return false;
        if (!adapter.supports(mob)) return false;
        // Every formal entry point proves the candidate is already inside this encounter's zone: a wolf
        // standing outside the battlefield is never pulled in merely by being admitted.
        if (!zone.contains(cellOf(mob))) return false;
        UUID ownerId = adapter.controllerId(mob);
        if (ownerId == null || !members.containsKey(ownerId) || !adapter.canJoin(level, mob, ownerId)) return false;
        if (BattleManager.ownerOf(mob.getUUID()) != null) return false;
        // The capture happens before anything is mutated, so a throwing adapter cannot leave a half-admitted
        // unit behind: there is nothing to roll back yet.
        Object pose;
        try {
            pose = adapter.capturePose(mob);
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] companion pose capture failed for {}; nothing was admitted",
                    mob.getUUID(), failure);
            return false;
        }
        var safe = deploymentPosition(mob,
                pos -> occupied(new GridPos(pos.getX(), pos.getY(), pos.getZ())),
                pos -> zone.contains(new GridPos(pos.getX(), pos.getY(), pos.getZ())));
        if (safe.isEmpty()) return false;
        Vec3 position = safe.get();
        GridPos cell = new GridPos(net.minecraft.util.Mth.floor(position.x), net.minecraft.util.Mth.floor(position.y), net.minecraft.util.Mth.floor(position.z));
        EnemyState state = admit(mob, cell, position, BattleSide.PLAYER);
        if (state == null) return false;
        // Recorded after the admission transaction succeeded, so a rolled-back admission leaves no record.
        state.companionAdapter = adapter;
        state.companionOwner = ownerId;
        state.companionPose = pose;
        // Durable restore record: written here, after the admission transaction committed and before control
        // changes the entity further, so a save or unload during the fight cannot keep a battle's AI lock.
        CompanionRestoreMarker.write(mob, state.originalNoAi, state.originalPersistenceRequired,
                session.sessionId(), ownerId);
        // END_TURN is part of the contract: without it the companion could never hand its own slot over, and
        // every further order would be refused by the same mask. Reported once, at admission.
        if (!companionAllows(state, CompanionAbility.END_TURN)) {
            Tactical.LOGGER.warn("[Tactical] companion adapter {} declares no end-turn order for {}; that kind "
                    + "cannot leave its own turn", adapter.id(), mob.getUUID());
        }
        try {
            adapter.beginControl(mob);
            queue.add(mob.getUUID().toString(), TacticalAttributes.chargeRate(mob, state.initiative));
            journal.record("battle", BattleText.translatable(BattleText.KEY_BATTLE_COMPANION,
                    BattleText.name(mob), BattleText.name(nameOf(ownerId.toString()))));
            sendState();
            return true;
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] companion admission failed for {}; rolling it back",
                    mob.getUUID(), failure);
            queue.remove(mob.getUUID().toString());
            enemies.remove(mob.getUUID());
            try {
                adapter.restorePose(mob, state.companionPose);
            } catch (RuntimeException ignored) {
                // The admit rollback below still has to run.
            }
            state.companionAdapter = null;
            state.companionOwner = null;
            CompanionRestoreMarker.clear(mob);
            restoreAdmission(state);
            try {
                sendState();
            } catch (RuntimeException ignored) {
                // A failed correction must not block the rollback that already happened.
            }
            return false;
        }
    }

    /**
     * Bring in every eligible companion of the current members that stands inside the zone right now.
     *
     * <p>Runs on the encounter's own bounded cadence (battle start, a member joining, and the existing
     * reinforcement pulse), never on a global scan, and always resolves the candidate against the exact
     * battle its controller belongs to - which is this one by construction.</p>
     */
    private void recruitCompanions() {
        if (finished || ending || members.isEmpty() || queue.current() == null) return;
        if (friendlySlotsFull()) return;
        List<Mob> candidates;
        try {
            candidates = level.getEntitiesOfClass(Mob.class, zoneBounds(),
                    mob -> mob.isAlive() && !mob.isRemoved() && mob.level() == level
                            && zone.contains(cellOf(mob))
                            && !enemies.containsKey(mob.getUUID())
                            && !departedCompanions.contains(mob.getUUID())
                            && CompanionRegistry.find(mob) != null);
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] companion scan failed; keeping the current roster", failure);
            return;
        }
        if (candidates.isEmpty()) return;
        candidates.sort(Comparator.comparingDouble((Mob mob) -> mob.distanceToSqr(centerOf(center)))
                .thenComparing(mob -> mob.getUUID().toString()));
        for (Mob mob : candidates) {
            if (friendlySlotsFull()) return;
            CompanionAdapter adapter = CompanionRegistry.find(mob);
            if (adapter == null) continue;
            UUID ownerId = adapter.controllerId(mob);
            if (ownerId == null || !members.containsKey(ownerId)) continue;
            if (BattleManager.ownerOf(mob.getUUID()) != null) continue;
            try {
                tryAddCompanion(mob, adapter);
            } catch (RuntimeException failure) {
                // One broken candidate or adapter never stops the rest of the scan.
                Tactical.LOGGER.error("[Tactical] companion recruitment failed for {}; continuing",
                        mob.getUUID(), failure);
            }
        }
    }

    /**
     * Give a companion back only what control took over: the AI lock, persistence, its target and its pose.
     *
     * <p>Deliberately not the admission rollback: a normal exit keeps the real final cell, the real damage,
     * the equipment and the fall distance of that moment. Position, target and fall distance are given back
     * only by a transaction that never committed.</p>
     */
    private void restoreControlFlags(EnemyState state) {
        Mob mob = state.mob;
        BattleEffects.forget(mob);
        mob.getNavigation().stop();
        // The salvo and the vanilla charge bit belong to this encounter's control, so releasing the unit gives
        // both back before anything else is restored.
        dropBlazeVolleyFor(mob.getUUID(), state);
        setBlazeCharged(state, false);
        mob.setNoAi(state.originalNoAi);
        // Vanilla has no "set false"; the accessor restores the exact original flag in both directions.
        ((com.tactical.neoforge.mixin.BattleMobPersistenceAccess) mob)
                .tactical$persistenceRequired(state.originalPersistenceRequired);
        // The control relationship ends with the control, so no stale target is left behind.
        mob.setTarget(null);
        mob.setDeltaMovement(Vec3.ZERO);
        // And the durable record of that control goes with it: a unit that is released now needs no restore
        // after its next save.
        CompanionRestoreMarker.clear(mob);
    }

    /** Give one companion back: its control flags and pose, its slot, its claim. Idempotent. */
    private void releaseCompanion(EnemyState state, boolean battleEnd) {
        if (state == null || state.mob == null) return;
        Mob mob = state.mob;
        UUID id = mob.getUUID();
        restoreControlFlags(state);
        if (state.companionAdapter != null) {
            try {
                state.companionAdapter.restorePose(mob, state.companionPose);
            } catch (RuntimeException failure) {
                Tactical.LOGGER.error("[Tactical] companion pose restore failed for {}", id, failure);
            }
        }
        state.companionAdapter = null;
        state.companionOwner = null;
        state.companionPose = null;
        state.defending = false;
        departedCompanions.add(id);
        terrainFall.end(id);
        queue.remove(id.toString());
        BattleEffects.forget(mob);
        motion.release(id);
        ShulkerBullets.forgetActor(id);
        ShulkerBullets.forgetTarget(id);
        ai.remove(mob);
        BattleManager.releaseActor(this, id);
        Tactical.LOGGER.info("[Tactical] companion released {} (battleEnd={})", id, battleEnd);
    }

    /**
     * Release every companion of one controller, because that controller can no longer give orders.
     *
     * @return true when the released companion was the acting unit, so the caller advances the turn once.
     */
    private boolean releaseCompanionsOf(UUID ownerId, boolean battleEnd) {
        if (ownerId == null) return false;
        boolean removedActor = false;
        for (EnemyState state : List.copyOf(enemies.values())) {
            if (state.companionAdapter == null || !ownerId.equals(state.companionOwner)) continue;
            if (state.mob.getUUID().toString().equals(queue.current())) removedActor = true;
            enemies.remove(state.mob.getUUID());
            releaseCompanion(state, battleEnd);
        }
        return removedActor;
    }

    /** Path cells this companion may walk to right now, using its own AP and its own move price. */
    public List<GridPos> companionReachable(LivingEntity companion) {
        EnemyState state = companion == null ? null : enemies.get(companion.getUUID());
        if (state == null || state.mob != companion || finished) return List.of();
        int maxSteps = state.moveCost <= 0 ? 0 : state.ap / state.moveCost;
        if (maxSteps <= 0) return List.of();
        try {
            return new ArrayList<>(navigator.reachable(state.cell, maxSteps, this::passable, (from, to) -> true).keySet());
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] companion reachable scan failed for {}", companion.getUUID(), failure);
            return List.of();
        }
    }

    /**
     * Move one companion along the existing ground grid path.
     *
     * <p>This is the AI's own path and its own per-cell animation, without the drop/leap shortcut the player
     * body offers, and it charges this companion's AP for the real number of cells. Completion keeps the turn
     * open: the controller decides whether to attack, move again or hand the turn over.</p>
     */
    private boolean companionMove(EnemyState companion, GridPos target) {
        if (!companionAllows(companion, CompanionAbility.MOVE)) {
            rejectUndeclared(companion, CompanionAbility.MOVE);
            return false;
        }
        if (target == null) return false;
        if (!zone.contains(target) || occupied(target)
                || !LevelGridWorld.isStandable(level, target.x(), target.y(), target.z())) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_MOVE_TARGET));
            return false;
        }
        if (companion.moveCost <= 0) {
            reject(BattleText.translatable(BattleText.KEY_AP_NOT_ENOUGH));
            return false;
        }
        List<GridPos> path;
        try {
            path = navigator.path(companion.cell, target, this::passable, 8192, true);
        } catch (RuntimeException failure) {
            Tactical.LOGGER.error("[Tactical] companion path failed for {}", companion.mob.getUUID(), failure);
            reject(BattleText.translatable(BattleText.KEY_REJECT_NO_ROUTE));
            return false;
        }
        if (path.isEmpty()) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_NO_ROUTE));
            return false;
        }
        // Two ints multiplied could overflow into a refund; the price is compared as a long and only then
        // narrowed, and the path never exceeds what the companion can pay.
        long total = (long) path.size() * (long) companion.moveCost;
        if (total > companion.ap || total > Integer.MAX_VALUE) {
            reject(BattleText.translatable(BattleText.KEY_AP_NOT_ENOUGH));
            return false;
        }
        int cost = (int) total;
        companion.ap -= cost;
        actionCount++;
        enemyDiveAttackIndex = -1;
        enemyDiveAttacked = false;
        enemyDiveReservedCost = 0;
        enemyPath = List.copyOf(path);
        enemyPathIndex = 0;
        enemyStepping = false;
        enemyMoving = true;
        journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_WALK,
                BattleText.name(companion.mob),
                BattleText.literal(companion.cell.toString()),
                BattleText.literal(path.get(path.size() - 1).toString()), cost));
        sendState();
        return true;
    }

    /** Attack one explicitly chosen legal hostile participant with the companion's own native attack. */
    private void companionAttack(EnemyState companion, UUID targetId) {
        if (!companionAllows(companion, CompanionAbility.ATTACK)) {
            rejectUndeclared(companion, CompanionAbility.ATTACK);
            return;
        }
        if (finished || rangedBusy()) return;
        EnemyState target = targetId == null ? null : enemies.get(targetId);
        if (target == null || target == companion || target.side == BattleSide.PLAYER
                || !target.mob.isAlive() || target.mob.isRemoved()
                || !opposed(companion.mob, target.mob)) return;
        if (!inMeleeRange(companion.cell, target.cell) && !targetBodyAdjacent(companion.cell, target.mob)) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_MELEE_RANGE));
            return;
        }
        int cost = mobMeleeCost(companion);
        if (companion.ap < cost) {
            reject(BattleText.translatable(BattleText.KEY_AP_NOT_ENOUGH));
            return;
        }
        if (!meleeLineOfSight(companion.mob, companion.cell, target)) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_BLOCKED));
            return;
        }
        // The single melee exit below already records the blow and swings the arm, so nothing is
        // written or swung twice here; only the order's own cost and bookkeeping follow it.
        faceDirection(companion.mob, target.cell);
        if (!performMelee(companion, target.mob)) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_MELEE_NO_EFFECT));
            return;
        }
        companion.ap -= cost;
        companion.paidActions++;
        actionCount++;
        removeDeadEnemies();
        if (!finished) sendState();
    }

    /** The shared guard: 25 AP, one of four facings, then the turn goes over. */
    private void companionDefend(EnemyState companion, int yaw) {
        if (!companionAllows(companion, CompanionAbility.DEFEND)) {
            rejectUndeclared(companion, CompanionAbility.DEFEND);
            return;
        }
        if (companion.ap < DEFEND_COST) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_DEFEND_AP, DEFEND_COST));
            sendState();
            return;
        }
        if (yaw != 0 && yaw != 90 && yaw != 180 && yaw != 270) {
            reject(BattleText.translatable(BattleText.KEY_REJECT_DEFEND_FACING));
            return;
        }
        setActorFacing(companion.mob, yaw);
        companion.ap -= DEFEND_COST;
        companion.defending = true;
        actionCount++;
        journal.record("block", BattleText.translatable(BattleText.KEY_BLOCK,
                BattleText.translatable(BattleText.KEY_BLOCK_STANCE),
                DEFEND_COST, BattleText.literal(Integer.toString(yaw))));
        advanceTurn();
    }

    /** Hand the companion's turn over, optionally after facing a chosen direction. Costs nothing. */
    private void companionEndTurn(EnemyState companion, Integer yaw) {
        if (!companionAllows(companion, CompanionAbility.END_TURN)) {
            // The order set is a rule, so an undeclared end-turn is refused like any other order and the turn
            // does not move. Declaring it is part of the adapter contract, which the admission warns about.
            rejectUndeclared(companion, CompanionAbility.END_TURN);
            return;
        }
        if (yaw != null) setActorFacing(companion.mob, yaw);
        advanceTurn();
    }

    // ------------------------------------------------------------------
    // turn flow
    // ------------------------------------------------------------------

    private void beginTurn(String actorId) {
        if (actorId == null) {
            finish(BattleText.endReason(BattleText.End.EMPTY_QUEUE));
            return;
        }
        // Every authoritative turn start invalidates all intents from the previous turn.
        session.advanceTurnEpoch();
        // Death can remove the current actor halfway through its path. Clear
        // that animation even when the next actor is a player, or moving=true
        // would leave the newly refreshed grid permanently unclickable.
        enemyMoving = false;
        enemyStepping = false;
        enemyPath = List.of();
        enemyDiveAttackIndex=-1;enemyDiveAttacked=false;enemyDiveReservedCost=0;
        // A leap belongs to exactly one own turn. If the turn moved for any other reason (a member leaving, a
        // queue rebuild) while a body was still in the air, that arc is over: it stops where it really is and
        // the fall rule owns what happens next, so no arc can outlive its turn as a phantom hold.
        for (EnemyState flying : enemies.values()) {
            if (flying.leap == null) continue;
            if (DeveloperTrace.enabled()) {
                Tactical.LOGGER.info("[Tactical] dev-trace spider leap abandoned with its turn session={} "
                                + "tick={} uuid={} real={} paid={}", session.sessionId(), ticks,
                        flying.mob.getUUID(), flying.mob.position(), flying.leap.paid);
            }
            flying.leap = null;
            stopLeapAtRealPosition(flying);
        }
        for (PlayerMember member : members.values()) member.state.pendingMove(null);
        UUID id = UUID.fromString(actorId);
        PlayerMember member = members.get(id);
        if (member != null) {
            if (!member.entity.isAlive() || member.entity.isRemoved() || member.entity.level() != level) {
                removeMember(member, BattleText.exitReason(BattleText.Exit.DEFEATED));
                return;
            }
            phase = BattlePhase.PLAYER_TURN;
            TacticalSkills.onTurnStart(this, member.entity);
            BattleEffects.onTurnStart(member.entity);
            if(!member.entity.isAlive()) { removeMember(member, BattleText.exitReason(BattleText.Exit.DEFEATED)); return; }
            PlayerParticipant state = member.state;
            state.maxAp(TacticalAttributes.maxAp(member.entity));
            state.moveCost(ApCalculator.moveCost(attribute(member.entity,Attributes.MOVEMENT_SPEED)));
            state.ap(ApCalculator.beginOwnTurnAp(state.ap(),state.maxAp(),
                    TacticalAttributes.apRecovery(member.entity),!state.takenTurn()));
            state.takenTurn(true);
            state.resetPaidActions();
            state.defending(false);
            // The same native-effect translation an AI unit gets: a player who still carries levitation rises once
            // at their own turn start, from the feet they really have, and keeps its ordinary cell and pathing.
            riseWithLevitation(member);
        } else {
            EnemyState enemy = enemies.get(id);
            if (enemy == null) {
                queue.remove(actorId);
                advanceTurn();
                return;
            }
            boolean companion = enemy.companionAdapter != null;
            phase = companion ? BattlePhase.COMPANION_TURN : BattlePhase.ENEMY_TURN;
            // A new own turn starts with no target lock and no replan allowance from the previous turn.
            enemy.lockedTarget = null;
            enemy.targetReplans = 0;
            if (enemy.mob.isAlive() && !enemy.mob.isRemoved() && enemy.mob.level() == level) {
                // One own turn really began: this is the only thing that advances the witch drink cooldown.
                enemy.ownTurns++;
                TacticalSkills.onTurnStart(this, enemy.mob);
                BattleEffects.onTurnStart(enemy.mob);
                if(!enemy.mob.isAlive()) {removeDeadEnemies();return;}
                // An elder guardian's fatigue belongs to its own turn clock: the 1st, 7th, 13th own turn and nothing
                // else. It runs after the effect clock so a freshly applied instance first baselines and is only
                // charged a complete own cycle later.
                pulseElderFatigue(enemy);
                // The native levitation effect is translated into this turn's own rule before anything is
                // planned: a body that still carries it rises once, and a body whose effect is gone stops being
                // held and hands its real position to the ordinary descent rule.
                riseWithLevitation(enemy);
                enemy.maxAp=TacticalAttributes.maxAp(enemy.mob);
                enemy.moveCost=ApCalculator.moveCost(attribute(enemy.mob,Attributes.MOVEMENT_SPEED));
                enemy.ap=ApCalculator.beginOwnTurnAp(enemy.ap,enemy.maxAp,TacticalAttributes.apRecovery(enemy.mob),!enemy.hasTakenTurn);
                enemy.hasTakenTurn=true;
                enemy.paidActions=0;
                enemy.skillUsed=false;
                // A guard lasts until this actor's own next turn begins, for every actor that can raise one.
                enemy.defending=false;
                // A controlled enderman gets its own-turn quotas here, and settles its water clock once:
                // vanilla's per-tick water call is suspended for exactly as long as this encounter holds it.
                beginEndermanTurn(enemy);
                // A shell re-reads its attachment, resets its two quotas and closes a window that ran out.
                beginShulkerTurn(enemy);
                // A breeze resets its shot and manoeuvre quotas and drops the previous turn's cached arc.
                beginBreezeTurn(enemy);
                if (finished || !enemy.mob.isAlive()) return;
                // A new own turn may leap once, and it starts with no leap from the previous turn still in
                // flight and no cached proposal to reuse.
                enemy.leap = null;
                enemy.spiderLeapsUsed = 0;
                enemy.leapProposal = null;
                enemy.leapProposalDone = false;
                // A spider's surface is re-read from where the body really is now: a landing, a knockback or a
                // fall since the last own turn must never leave this turn planning on a stale node.
                resyncSpiderSurface(enemy, enemy.cell);
            }
            aiDelay = companion ? 0 : AI_TURN_DELAY;
            enemyMoving = false;
            enemyStepping = false;
            enemyPath = List.of();
        }
        // The turn row names the actor as structure, so a vanilla mob keeps its registry key here too.
        journal.record("turn", BattleText.translatable(BattleText.KEY_TURN, nameComponent(actorId)));
        sendState();
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.post(
                new com.tactical.neoforge.skill.SkillStateChangedEvent(this, true));
    }

    /**
     * Advance the turn queue, unless units are still in the air or a native split is still owed.
     *
     * <p>A forced fall is a barrier for turn flow, not only for commands: nobody may start a new turn and
     * collect its recovery while a combatant is mid-fall. A death or an exit that happens during the fall
     * still takes effect immediately - the member is removed - but the new turn waits until the last fall
     * has settled, which is what keeps the queue and the resources in one order. A split this encounter is
     * owed children by is the same kind of wait, and the two coexist: the next turn only begins once both
     * are closed, and then exactly once.</p>
     */
    private void advanceTurn() {
        if (finished) return;
        if (terrainFall.busy() || splits.pending()) {
            pendingTurnAdvance = true;
            return;
        }
        pendingTurnAdvance = false;
        refreshTacticalAttributes();
        // The actor whose own turn is over may be leaving an open shell behind. That window exists for the
        // opponent's opportunity, so it is kept while there is still something to shoot and closed the moment the
        // unit ends its turn on purpose with nothing to aim at.
        String endingActor = queue.current();
        if (endingActor != null) {
            for (EnemyState state : enemies.values()) {
                if (state.mob.getUUID().toString().equals(endingActor)) {
                    shulkers.onTurnEnding(state.mob);
                    break;
                }
            }
        }
        String next = queue.advance();
        beginTurn(next);
    }

    /**
     * Settle the wait once no native split is outstanding.
     *
     * <p>Victory is only declared when nothing can still be born: a dead size-4 parent whose children are
     * being produced is not "all enemies defeated". A turn the barrier deferred is advanced exactly once, so a
     * member that killed a parent keeps its own turn and its own resources instead of being handed a fresh
     * one. An unconfirmed split ends the encounter with its own reason rather than a victory nobody proved.</p>
     */
    private void settleSplitBarrier() {
        if (finished || ending) return;
        if (splits.pending()) return;
        if (hostileCount() == 0) {
            // A fall still owns the encounter: victory waits for it, exactly like a new turn does. The outcome is
            // remembered, never dropped, so a split released unconfirmed cannot later be reported as a victory.
            if (terrainFall.busy()) { victoryDeferred = true; return; }
            finishWith(splits.hasUnreleasedAnomaly()
                    ? BattleText.End.SPLIT_UNRESOLVED : BattleText.End.ENEMIES_DEFEATED);
            return;
        }
        if (pendingTurnAdvance) advanceTurn();
        else sendState();
    }

    /**
     * Settle a victory both barriers had to wait for.
     *
     * <p>Called from the encounter's tick once the forced fall is over: with no hostile left, no owed split and no
     * fall running, the encounter ends on its own recorded reason.</p>
     */
    private void settleDeferredVictory() {
        if (!victoryDeferred || finished || ending) return;
        if (splits.pending() || terrainFall.busy() || hostileCount() > 0) return;
        victoryDeferred = false;
        finishWith(splits.hasUnreleasedAnomaly()
                ? BattleText.End.SPLIT_UNRESOLVED : BattleText.End.ENEMIES_DEFEATED);
    }

    /** End this encounter through one enumerated reason, keeping the code available to diagnostics. */
    private void finishWith(BattleText.End end) {
        endCode = end;
        finish(BattleText.endReason(end));
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    /** Keep normal outside AI alive so real aggro can reinforce this encounter. */
    private void pulseAggro() {
        if(--aggroPulse>0)return;
        aggroPulse=10;
        recruitNearbyAggro();
        // The same bounded cadence picks up a companion that walked into the zone or was tamed mid-battle.
        recruitCompanions();
    }

    private void recruitNearbyAggro() {
        if(finished||members.isEmpty()||hostileCount()>=participantCap)return;
        var candidates=level.getEntitiesOfClass(Mob.class,zoneBounds().inflate(8),
                mob->mob.isAlive()&&!mob.isRemoved()&&isHostile(mob)&&targetsActiveMember(mob)
                        &&!enemies.containsKey(mob.getUUID())).stream()
                .sorted(Comparator.comparingDouble((Mob mob)->mob.distanceToSqr(nearestTargetPoint(mob)))
                        .thenComparing(mob->mob.getUUID().toString())).toList();
        for(Mob mob:candidates) {
            if(hostileCount()>=participantCap)break;
            tryAbsorb(mob);
        }
    }

    /** A mob may reinforce only when it actually hunts a live, non-protected member. */
    private boolean targetsActiveMember(Mob mob) {
        if (!(mob.getTarget() instanceof ServerPlayer target)) return false;
        PlayerMember member = members.get(target.getUUID());
        return member != null && member.entity == target && !BattleManager.isImmune(target);
    }

    private Vec3 nearestTargetPoint(Mob mob) {
        ServerPlayer target = nearestPlayer(mob);
        return target == null ? mob.position() : target.position();
    }

    private void removeDeadEnemies() {
        boolean changed = false;
        boolean removedCurrent = false;
        String current = queue.current();
        var iterator = enemies.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<UUID, EnemyState> entry = iterator.next();
            if (entry.getValue().mob.isDeadOrDying() || !entry.getValue().mob.isAlive() || entry.getValue().mob.isRemoved() || entry.getValue().mob.level() != level) {
                if (current != null && current.equals(entry.getKey().toString())) removedCurrent = true;
                EnemyState departed = entry.getValue();
                // A dead parent still owes vanilla's own split to this encounter. It is remembered before the
                // roster entry goes away - together with the flags this encounter borrowed - so the coming
                // native removal can neither happen unseen nor hand the borrowed flags to the whole family.
                captureSplitParent(departed);
                iterator.remove();
                dropBlazeVolleyFor(entry.getKey(), departed);
                if (departed.companionAdapter != null) {
                    // Death, removal and an unloaded chunk all end this companion's control. The release path
                    // is idempotent and gives the unit's own flags back without teleporting or healing it.
                    releaseCompanion(departed, false);
                } else {
                    terrainFall.end(entry.getKey());
                    queue.remove(entry.getKey().toString());
                    BattleEffects.forget(departed.mob);
                    motion.release(entry.getKey());
                    ShulkerBullets.forgetActor(entry.getKey());
                    ShulkerBullets.forgetTarget(entry.getKey());
                    // The breeze family answers for exactly this body's charges, the charges fired at it and the
                    // shots it really reversed: a partial exit drops them here, so a live shot never loses its
                    // guard and stays harmful, and no other unit's shot is touched.
                    BreezeWindCharges.forgetActor(entry.getKey());
                    BreezeWindCharges.forgetTarget(entry.getKey());
                    BreezeDeflections.forgetDeflector(entry.getKey());
                    // A departed thrower's trident and pose end with its control, not later in the world.
                    DrownedTridents.clearOwner(this, entry.getKey());
                    releaseTridentPose(entry.getKey());
                    releaseEndermanState(departed);
                    releaseSpiderState(departed);
                    releaseSlimeState(departed);
                    releaseGuardianState(departed);
                    releaseShulkerState(departed);
                    releaseBreezeState(departed);
                    // A departed caster's cast ends here, while its roster entry still exists: the authority of
                    // every fang it placed is withdrawn before any of those entities is removed.
                    releaseEvokerState(departed);
                    releaseVexChargeState(departed);
                    ai.remove(departed.mob);
                    // A departed unit gives up its ownership claim, but only this encounter's: another
                    // encounter's identical UUID or a same-UUID respawn must keep its own routing.
                    BattleManager.releaseActor(this, entry.getKey());
                    departed.mob.setNoAi(departed.originalNoAi);
                    ((com.tactical.neoforge.mixin.BattleMobPersistenceAccess) departed.mob)
                            .tactical$persistenceRequired(departed.originalPersistenceRequired);
                    departed.mob.setTarget(null);
                    // Death and removal only drop this mod's transient potion state; a dead unit is given no
                    // potion back, so leaving a battle never invents an item that vanilla would not drop.
                    releaseWitchState(departed);
                }
                changed = true;
            }
        }
        // Reuse newly freed capacity before victory/turn selection, even when the old
        // roster was emptied in this tick. Do not force a player into a second battle.
        if(changed)recruitNearbyAggro();
        // An emptied roster is not a victory while this encounter is still owed a native split: vanilla
        // produces those children about twenty death ticks later, and the wait is settled on its own tick. A
        // forced fall is the other barrier: while one runs, the end is only remembered.
        if (hostileCount() == 0 && !splits.pending()) {
            if (terrainFall.busy()) victoryDeferred = true;
            else finishWith(splits.hasUnreleasedAnomaly()
                    ? BattleText.End.SPLIT_UNRESOLVED : BattleText.End.ENEMIES_DEFEATED);
        } else if (removedCurrent && !finished
                && (phase == BattlePhase.ENEMY_TURN || phase == BattlePhase.COMPANION_TURN)) {
            advanceTurn();
        } else if (changed && !finished) {
            // Occupancy, queue, HP and reachable overlay change in the same
            // snapshot, even if death came from a projectile or outside command.
            sendState();
        }
    }

    /**
     * Remember a dead parent before its roster entry is dropped, so vanilla's own split cannot happen unseen.
     *
     * <p>Only this encounter's exact supported bodies with {@code size > 1} in its own level: a size-1 body has
     * no split, a body that left the dimension is not this encounter's removal any more, and every other mob
     * family keeps its own vanilla behaviour.</p>
     */
    private void captureSplitParent(EnemyState departed) {
        if (departed == null || departed.mob == null) return;
        Mob body = departed.mob;
        if (!body.isDeadOrDying() || body.level() != level) return;
        if (!SlimeGround.supports(body)) return;
        if (!(body instanceof net.minecraft.world.entity.monster.Slime slime) || slime.getSize() <= 1) return;
        splits.captureFromDeath(body, departed.side, departed.originalNoAi,
                departed.originalPersistenceRequired);
    }

    /**
     * Capture a dead parent straight from this encounter's roster entry.
     *
     * <p>The native removal can arrive before the death scan; asking the roster is what keeps the borrowed
     * originals exact in that window instead of sampling flags this encounter itself changed.</p>
     */
    SlimeSplitLifecycle.Pending captureSplitFromRoster(Mob parent) {
        EnemyState state = stateOf(parent);
        if (state == null) return null;
        // A death event arrives before vanilla marks the body dead; the roster scan sees it after. Both are
        // the same death, so neither the dead flag nor the health alone may be the gate.
        if (!parent.isDeadOrDying() && parent.getHealth() > 0.0F) return null;
        return splits.captureFromDeath(parent, state.side, state.originalNoAi,
                state.originalPersistenceRequired);
    }

    private boolean healthChanged() {
        boolean changed = false;
        for (PlayerMember member : members.values()) {
            Float prior=lastHealth.put(member.entity.getId(),member.entity.getHealth());
            if(prior==null||Float.compare(prior,member.entity.getHealth())!=0)changed=true;
        }
        for(EnemyState enemy:enemies.values()) {
            Float prior=lastHealth.put(enemy.mob.getId(),enemy.mob.getHealth());
            if(prior==null||Float.compare(prior,enemy.mob.getHealth())!=0)changed=true;
        }
        return changed;
    }

    private boolean weaponChanged() {
        boolean changed = false;
        for (PlayerMember member : members.values()) {
            ItemStack current = member.entity.getMainHandItem();
            if (!ItemStack.isSameItemSameComponents(member.lastSyncedWeapon, current)) changed = true;
            member.lastSyncedWeapon = current.copy();
        }
        return changed;
    }

    private boolean refreshTacticalAttributes() {
        boolean changed = false;
        for (PlayerMember member : members.values()) {
            PlayerParticipant state = member.state;
            int cap=TacticalAttributes.maxAp(member.entity);
            changed|=cap!=state.maxAp();
            state.maxAp(cap);
            state.clampAp();
            int recovery=TacticalAttributes.apRecovery(member.entity);
            changed|=state.lastRecovery()!=recovery;
            state.lastRecovery(recovery);
            double rate=TacticalAttributes.chargeRate(member.entity,state.initiative());
            changed|=Double.compare(queue.rateOf(member.id().toString()),rate)!=0;
            queue.updateRate(member.id().toString(),rate);
        }
        for(var entry:enemies.entrySet()) {
            EnemyState state=entry.getValue();int enemyCap=TacticalAttributes.maxAp(state.mob);
            changed|=state.maxAp!=enemyCap;state.maxAp=enemyCap;state.ap=Math.max(0,Math.min(state.ap,enemyCap));
            double rate=TacticalAttributes.chargeRate(state.mob,state.initiative);
            changed|=Double.compare(queue.rateOf(entry.getKey().toString()),rate)!=0;
            queue.updateRate(entry.getKey().toString(),rate);
        }
        return changed;
    }

    public int adjustAp(ServerPlayer target, int delta) {
        PlayerMember member = member(target);
        if(finished||member==null)return -1;
        refreshTacticalAttributes();
        PlayerParticipant state=member.state;int before=state.ap();
        state.ap((int)Math.max(0,Math.min((long)state.maxAp(),(long)before+delta)));
        journal.record("action",BattleText.translatable(BattleText.KEY_ADMIN_AP, before, state.ap()));
        sendState();return state.ap();
    }

    public int adjustAp(int delta) {
        PlayerMember acting = actingMember();
        return acting == null ? -1 : adjustAp(acting.entity, delta);
    }

    public int currentAp() {
        PlayerMember acting = actingMember();
        return acting == null ? 0 : acting.state.ap();
    }

    public int currentAp(ServerPlayer player) {
        PlayerParticipant state = memberState(player);
        return state == null ? 0 : state.ap();
    }

    public int currentMaxAp(){
        PlayerMember acting = actingMember();
        return acting == null ? 0 : acting.state.maxAp();
    }

    public GridPos playerCell() {
        PlayerMember acting = actingMember();
        return acting == null ? null : acting.state.cell();
    }

    public GridPos playerCell(ServerPlayer player) {
        PlayerParticipant state = memberState(player);
        return state == null ? null : state.cell();
    }

    private static int initialAp(int cap) {
        return ApCalculator.initialAp(cap,intConfig(TacticalConfig.INSTANCE.initialAp,ApCalculator.INITIAL_AP));
    }

    private static int quote(int base,int count) { return ApCalculator.paidActionCost(base,count); }

    private int mobMeleeCost(EnemyState enemy) { return quote(intConfig(TacticalConfig.INSTANCE.meleeApCost,ApCalculator.MELEE_COST),enemy.paidActions); }

    private int mobBowCost(EnemyState enemy) { return quote(intConfig(TacticalConfig.INSTANCE.bowApCost,BattleRules.BOW_COST),enemy.paidActions); }

    private int mobCrossbowCost(EnemyState enemy) { return quote(intConfig(TacticalConfig.INSTANCE.crossbowApCost,BattleRules.CROSSBOW_COST),enemy.paidActions); }

    /**
     * Quoted price of this actor's next ranged main action, for the weapon it really holds.
     *
     * <p>0 means it has no ranged weapon at all, so a shot is never affordable; the actor falls back to its
     * original melee instead of being given a weapon by entity type.</p>
     */
    private int mobRangedCost(EnemyState enemy) {
        MobRangedLoadout loadout = mobLoadout(enemy.mob);
        if (loadout == null) return 0;
        return switch (loadout.weapon()) {
            case BOW -> mobBowCost(enemy);
            case CROSSBOW -> mobCrossbowCost(enemy);
        };
    }

    /** Read-only quotes; previewing an intent never reserves AP or advances the counter. */
    private int currentMeleeCost(PlayerMember member) { return quote(intConfig(TacticalConfig.INSTANCE.meleeApCost,ApCalculator.MELEE_COST),member.state.paidActions()); }
    private int currentBowCost(PlayerMember member) { return quote(intConfig(TacticalConfig.INSTANCE.bowApCost,BattleRules.BOW_COST),member.state.paidActions()); }
    private int currentCrossbowCost(PlayerMember member) { return quote(intConfig(TacticalConfig.INSTANCE.crossbowApCost,BattleRules.CROSSBOW_COST),member.state.paidActions()); }
    private int currentItemCost(PlayerMember member) { return quote(intConfig(TacticalConfig.INSTANCE.itemApCost,ApCalculator.ITEM_COST),member.state.paidActions()); }
    private int currentPlaceCost(PlayerMember member) { return quote(intConfig(TacticalConfig.INSTANCE.placeApCost,ApCalculator.PLACE_COST),member.state.paidActions()); }
    private int currentBreakCost(PlayerMember member) { return quote(intConfig(TacticalConfig.INSTANCE.breakApCost,ApCalculator.BREAK_COST),member.state.paidActions()); }

    public int currentAttackCost(ServerPlayer player) {
        int kind = weaponKind(player);
        return switch(kind) { case 1 -> quote(intConfig(TacticalConfig.INSTANCE.bowApCost,BattleRules.BOW_COST),paidActions(player));
            case 2 -> quote(intConfig(TacticalConfig.INSTANCE.crossbowApCost,BattleRules.CROSSBOW_COST),paidActions(player));
            default -> quote(intConfig(TacticalConfig.INSTANCE.meleeApCost,ApCalculator.MELEE_COST),paidActions(player)); };
    }

    private int paidActions(ServerPlayer player) {
        PlayerParticipant state = memberState(player);
        return state == null ? 0 : state.paidActions();
    }

    public int currentMeleeCost() { PlayerMember m=actingMember(); return m==null?0:currentMeleeCost(m); }
    public int currentBowCost() { PlayerMember m=actingMember(); return m==null?0:currentBowCost(m); }
    public int currentCrossbowCost() { PlayerMember m=actingMember(); return m==null?0:currentCrossbowCost(m); }
    public int currentItemCost() { PlayerMember m=actingMember(); return m==null?0:currentItemCost(m); }
    public int currentPlaceCost() { PlayerMember m=actingMember(); return m==null?0:currentPlaceCost(m); }
    public int currentBreakCost() { PlayerMember m=actingMember(); return m==null?0:currentBreakCost(m); }
    public int currentAttackCost() { PlayerMember m=actingMember(); return m==null?0:currentAttackCost(m.entity); }
    public int successfulPaidActions() { PlayerMember m=actingMember(); return m==null?0:m.state.paidActions(); }
    public int successfulPaidActions(ServerPlayer player) { return paidActions(player); }
    public int quoteAttackCost() { return currentAttackCost(); }
    public int quoteItemCost() { return currentItemCost(); }
    public int quotePlaceCost() { return currentPlaceCost(); }
    public int quoteBreakCost() { return currentBreakCost(); }
    public int paidActionCount() { return successfulPaidActions(); }

    private boolean rangedBusy() {
        // A running blaze salvo owns the turn exactly like a tracked projectile does: charge, shots and the
        // hand-back are one bounded action, so nothing else may act or advance while it lasts. A breeze whose own
        // native timeline ended while its shot still flies owns the turn the same way, until that flight resolves.
        return projectiles.pending() || awaitingShotResolution || blazeVolley != null || breezeHandBack != null;
    }

    private boolean hasMovingEnemies() {
        for (EnemyState state : enemies.values()) {
            Vec3 velocity = state.mob.getDeltaMovement();
            if (velocity.horizontalDistanceSqr() > 1.0E-4D
                    || (!state.mob.onGround() && Math.abs(state.mob.getY() - state.cell.y()) > 0.05D)) return true;
        }
        return false;
    }

    private void reconcileShotKnockback() {
        for (EnemyState state : enemies.values()) {
            Mob mob = state.mob;
            if (!mob.isAlive()) continue;
            if (motionOwns(mob.getUUID())) continue;
            if(state.flying) {
                if(AerialMovement.isClearAir(level,mob,mob.position())){
                    state.cell=cellOf(mob);state.airOffset=mob.position().subtract(centerOf(state.cell));
                }
                mob.setDeltaMovement(Vec3.ZERO);mob.fallDistance=0;continue;
            }
            GridPos landing = world.surfaceCell(mob.getBlockX(), mob.getBlockZ(), mob.getBlockY());
            if (landing != null && (landing.equals(state.cell) || !occupied(landing))
                    && zone.contains(landing)) {
                state.cell = landing;
            }
            // Vanilla damage/enchantments have already applied. Resolve their
            // physical tail onto a safe grid cell before any next action/turn - but a body whose displacement
            // this encounter itself proved keeps the exact feet it really has, instead of being pulled onto the
            // centre of its cell by a rule that never saw that displacement.
            Vec3 retained = authoritativeFeet.get(mob.getUUID());
            if (retained != null) {
                mob.setPos(retained.x, retained.y, retained.z);
                mob.setDeltaMovement(Vec3.ZERO);
            } else {
                moveEntity(mob, state.cell);
            }
            mob.fallDistance = 0;
            // A spider knocked off its surface is re-read where it really ended up.
            resyncSpiderSurface(state, state.cell);
        }
    }

    private boolean passable(GridPos cell) {
        return zone.contains(cell) && !occupied(cell);
    }

    /** Occupied now, or reserved by a member whose authoritative move has not finished yet. */
    private boolean reserved(GridPos cell) {
        if (occupied(cell)) return true;
        for (PlayerMember member : members.values()) {
            PlayerParticipant state = member.state;
            if (!state.moving()) continue;
            GridPos target = state.stepTarget();
            if (target != null && target.equals(cell)) return true;
            List<GridPos> path = state.path();
            for (int index = state.pathIndex(); index < path.size(); index++) {
                if (path.get(index).equals(cell)) return true;
            }
        }
        return false;
    }

    private boolean occupied(GridPos cell) {
        for (PlayerMember member : members.values()) if (member.state.cell().equals(cell)) return true;
        for (EnemyState state : enemies.values()) {
            if (state.mob.isAlive() && !state.mob.isRemoved() && state.cell.equals(cell)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isHostile(Mob mob) {
        return mob instanceof net.minecraft.world.entity.monster.Enemy;
    }

    private static boolean inMeleeRange(GridPos a, GridPos b) {
        return GridMovementRules.canStep(a, b);
    }

    /**
     * Whether the target's real body reaches a cell adjacent to this actor's cell.
     *
     * <p>The target side of a melee is not decided by its foot cell alone. A size 4 slime is 2.08 blocks
     * wide and a body admitted from a fractional position keeps that exact offset, so its foot cell can sit
     * two columns away while its body visibly covers the neighbouring one. Grid adjacency alone then refuses
     * an attack that really touches it. The same geometry decides a normal body exactly as before: a
     * one-cell-wide target on the diagonal touches none of the orthogonal neighbours and stays out of reach.</p>
     */
    private static boolean targetBodyAdjacent(GridPos from, LivingEntity target) {
        return target != null && BodyGeometry.touchesAdjacentCell(from, target.getHitbox());
    }

    /**
     * The line of sight that belongs to the branch which admitted this melee.
     *
     * <p>The grid branch keeps its original from-cell to target-cell clip. The real-body branch asks from the
     * caster's own eye to the target's own eye, because the foot-cell centre it never reached is not the point
     * the player is looking at.</p>
     */
    private boolean meleeLineOfSight(LivingEntity caster, GridPos from, EnemyState enemy) {
        if (inMeleeRange(from, enemy.cell)) return hasLineOfSight(from, enemy.cell, caster);
        return realEyeLineOfSight(centerOf(from), caster, enemy.mob);
    }

    /**
     * Authoritative line of sight for one viewer.
     *
     * <p>The viewer is mandatory: {@code CollisionContext.of(null)} builds a context whose
     * {@code isDescending()} throws, and the {@code (Entity)} overload silently accepts null.
     * A player action passes that player, an AI observation passes that mob - never a fixed
     * manager, because entity-dependent collision shapes make the viewer part of the answer.
     * Geometry, block/fluid masks and the tolerance below are unchanged.</p>
     */
    private boolean hasLineOfSight(GridPos from, GridPos to, LivingEntity viewer) {
        java.util.Objects.requireNonNull(viewer, "line-of-sight viewer");
        Vec3 start = new Vec3(from.x() + 0.5D, from.y() + 1.5D, from.z() + 0.5D);
        Vec3 end = new Vec3(to.x() + 0.5D, to.y() + 1.0D, to.z() + 0.5D);
        BlockHitResult hit = level.clip(new ClipContext(start, end,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, viewer));
        if (hit.getType() == HitResult.Type.MISS) {
            return true;
        }
        return hit.getLocation().distanceToSqr(start) >= end.distanceToSqr(start) - 0.05D;
    }

    public int weaponKind(ServerPlayer player) {
        ItemStack stack = player.getMainHandItem();
        if (stack.getItem() instanceof CrossbowItem) {
            return 2;
        }
        if (stack.getItem() instanceof net.minecraft.world.item.BowItem) {
            return 1;
        }
        return 0;
    }

    public int weaponKind() {
        PlayerMember acting = actingMember();
        return acting == null ? 0 : weaponKind(acting.entity);
    }

    public int weaponRangeFor(ServerPlayer player, GridPos target) {
        int kind = weaponKind(player);
        return kind == 0 ? 1 : weaponRange(playerCell(player), target, kind);
    }

    public int weaponRangeFor(GridPos target) { return weaponKind() == 0 ? 1 : weaponRange(playerCell(), target, weaponKind()); }

    /**
     * The native legality of one weapon attack, as display structure.
     *
     * <p>Every check below is the same decision as before; only the wording became structure, so a
     * rejection that reaches a player (through the skill reason chain or the attack-range list) is
     * resolved on that player's client. An empty component means "permitted".</p>
     */
    public net.minecraft.network.chat.Component previewWeaponAttack(LivingEntity caster, LivingEntity target) {
        BattleSide casterSide = sideOf(caster), targetSide = sideOf(target);
        if (casterSide == null || targetSide == null || !caster.isAlive() || !target.isAlive()
                || caster.isRemoved() || target.isRemoved() || caster.level() != level || target.level() != level)
            return refusal(SkillText.KEY_REJECT_NOT_IN_BATTLE);
        // Identity-bearing opposition: never side-only, so a faction policy applies here too.
        if (!opposed(caster, target)) return refusal(SkillText.KEY_REJECT_FRIENDLY_FIRE);
        GridPos from = participantCell(caster), to = participantCell(target);
        if (caster instanceof ServerPlayer player) {
            PlayerMember member = member(player);
            if (member == null || from == null) return refusal(SkillText.KEY_REJECT_NOT_IN_BATTLE);
            int kind = weaponKind(player);
            if (kind == 0) {
                EnemyState enemy = enemies.get(target.getUUID());
                boolean bodyBranch = enemy != null && enemy.mob == target;
                boolean reach = inMeleeRange(from,to)
                        || (bodyBranch && targetBodyAdjacent(from, target));
                boolean sight = bodyBranch ? meleeLineOfSight(caster, from, enemy)
                        : hasLineOfSight(from,to,caster);
                return reach && sight ? allowedAttack() : refusal(SkillText.KEY_REJECT_MELEE_BLOCKED);
            }
            if (Math.hypot(from.x()-to.x(),from.z()-to.z()) > weaponRange(from, to, kind)+.001)
                return refusal(SkillText.KEY_REJECT_OUT_OF_RANGE);
            ItemStack weapon = player.getMainHandItem();
            boolean loaded = kind == 2 && CrossbowItem.isCharged(weapon);
            ChargedProjectiles charged = weapon.getOrDefault(DataComponents.CHARGED_PROJECTILES,ChargedProjectiles.EMPTY);
            boolean rocket = kind == 2 && (loaded ? charged.contains(Items.FIREWORK_ROCKET) : player.getProjectile(weapon).is(Items.FIREWORK_ROCKET));
            int pierce = kind == 2 ? net.minecraft.world.item.enchantment.EnchantmentHelper.getItemEnchantmentLevel(
                    level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT)
                            .getOrThrow(net.minecraft.world.item.enchantment.Enchantments.PIERCING), weapon) : 0;
            return BallisticShot.plan(level,player,from,target,kind==2?(rocket?1.6F:3.15F):3F,!rocket,pierce) != null
                    ? allowedAttack() : refusal(SkillText.KEY_REJECT_BALLISTIC_BLOCKED);
        }
        Mob mob = (Mob) caster;
        EnemyState state = enemies.get(mob.getUUID());
        MobRangedLoadout loadout = mobLoadout(mob);
        if (loadout != null && state != null) {
            // Same lock and the same weapon parameters the real shot will use.
            return canShootFrom(state, target, from) ? allowedAttack()
                    : refusal(SkillText.KEY_REJECT_OUT_OF_RANGE_OR_BLOCKED);
        }
        if (loadout != null) {
            // Not a participant of this encounter: there is no target lock and no battle cost, so only the
            // world checks of its own weapon apply.
            ItemStack held = loadout.stack(mob);
            return Math.hypot(from.x()-to.x(),from.z()-to.z()) <= 16.001
                    && BallisticShot.plan(level, mob, from, target, loadout.weapon(),
                            piercingOf(held, ammoFor(mob, loadout, held))) != null
                    ? allowedAttack() : refusal(SkillText.KEY_REJECT_OUT_OF_RANGE_OR_BLOCKED);
        }
        return aiContext(state).inMeleeRange(from,to) && hasLineOfSight(from,to,caster)
                ? allowedAttack() : refusal(SkillText.KEY_REJECT_MELEE_BLOCKED);
    }

    /** Whether the native weapon checks permit this attack; never decided by resolved text. */
    public boolean weaponAttackAllowed(LivingEntity caster, LivingEntity target) {
        return SkillText.isEmpty(previewWeaponAttack(caster, target));
    }

    private static net.minecraft.network.chat.Component allowedAttack() {return SkillText.none();}
    private static net.minecraft.network.chat.Component refusal(String key) {return SkillText.translatable(key);}

    private int weaponRange(GridPos from, GridPos target, int kind) {
        int base = kind == 2 ? 24 : 16;
        int dy = from.y() - target.y();
        if (dy > 0) {
            base += Math.min(4, (dy / 2) * 2);
        }
        return base;
    }

    private void pinPlayer(PlayerMember member) {
        PlayerParticipant state = member.state;
        if (state.cell() == null) {
            return;
        }
        // A body the driver is holding up is pinned to the height it is really held at, not to the centre of its
        // cell: the cell is authoritative and the fractional feet are a fact, and snapping to the centre would
        // quietly drop a floating unit back to its floor every tick.
        Vec3 held = motion.heldFeet(member.id());
        if (held != null) {
            if (member.entity.position().distanceToSqr(held) > 1.0E-6D) setPlayerPosition(member, held);
            member.entity.setDeltaMovement(Vec3.ZERO);
            return;
        }
        // A controlled displacement may legitimately end between two cells. Those exact feet stay authoritative
        // until something real replaces them, so the pin keeps them instead of dragging the body to the centre.
        Vec3 retained = authoritativeFeet.get(member.id());
        if (retained != null) {
            if (member.entity.position().distanceToSqr(retained) > 1.0E-6D) setPlayerPosition(member, retained);
            member.entity.setDeltaMovement(Vec3.ZERO);
            return;
        }
        Vec3 target = centerOf(state.cell());
        if (member.entity.position().distanceToSqr(target) > 0.25D) {
            snapPlayer(member, state.cell());
        }
        member.entity.setDeltaMovement(Vec3.ZERO);
    }

    private static Vec3 centerOf(GridPos cell) {
        return new Vec3(cell.x() + 0.5D, cell.y(), cell.z() + 0.5D);
    }

    private void setPlayerPosition(PlayerMember member, Vec3 position) {
        // The owning client follows one trajectory packet. Teleport packets here
        // reset its interpolation every tick and fight Dungeons' camera.
        ServerPlayer player = member.entity;
        player.setPos(position.x, position.y, position.z);
        if (player.connection != null) player.connection.resetPosition();
        player.setDeltaMovement(Vec3.ZERO);
        player.fallDistance = 0;
    }

    /**
     * Hand the owning client the exact fractional feet of one newly committed controlled frame.
     *
     * <p>Nothing else can carry that fact. {@link #setPlayerPosition} writes the server body and calls
     * {@code connection.resetPosition()}, which only updates the server's own good/bad position scalars and sends
     * no packet; the step packet's {@code start} is an integer cell and its empty path is deliberately a
     * stop/facing fact. So the fractional displacement stayed on the server and the client kept integrating its
     * own motion. Vanilla's {@code ServerPlayer.teleportTo(double,double,double)} is the existing acknowledged
     * correction - it calls {@code connection.teleport} with the current rotation - so it is used as it is, with
     * no new packet, no new field and no rounding to a cell.</p>
     */
    private void correctPlayerPosition(PlayerMember member, Vec3 feet) {
        ServerPlayer player = member.entity;
        player.setDeltaMovement(Vec3.ZERO);
        player.fallDistance = 0.0F;
        // Exact native ServerPlayer.teleportTo dereferences the connection directly, and this encounter
        // deliberately supports a member without a transport (the headless scene fixtures) exactly as
        // setPlayerPosition and snapPlayer already do. The exact feet, the zeroed motion and the cleared fall
        // distance are already written by the caller; with no transport there is no owning client to correct.
        if (player.connection == null) return;
        player.teleportTo(feet.x, feet.y, feet.z);
    }

    private void sendPlayerMotion(PlayerMember member, List<GridPos> path) {
        if (member == null) return;
        if (path != null && !path.isEmpty()) {
            releaseFeet(member.id());
            // A real trajectory makes the client animate its own way to the next cell, so what it was last
            // handed is no longer where it is.
            member.clientFeet = null;
        }
        PlayerParticipant state = member.state;
        ServerPlayer player = member.entity;
        if (state.cell() != null) {
            com.tactical.neoforge.network.ServerPackets.sendUncheckedType(player, new PlayerStepPacket(state.cell(), path,
                    path.isEmpty()?stepTicks:state.motionTicks(), player.getYRot(),!path.isEmpty()&&state.dropping()));
        }
    }

    private void snapPlayer(PlayerMember member, GridPos cell) {
        if (cell == null) return;
        releaseFeet(member.id());
        // A cell snap puts the body somewhere the client was never handed, so the next controlled frame must
        // correct it again instead of trusting a stale reading.
        member.clientFeet = null;
        ServerPlayer player = member.entity;
        if (player.connection == null) {
            player.setPos(cell.x() + 0.5D, cell.y(), cell.z() + 0.5D);
        } else {
            player.teleportTo(cell.x() + 0.5D, cell.y(), cell.z() + 0.5D);
        }
        player.setDeltaMovement(Vec3.ZERO);
    }

    private void moveEntity(Mob mob, GridPos cell) {
        releaseFeet(mob.getUUID());
        mob.teleportTo(cell.x() + 0.5D, cell.y(), cell.z() + 0.5D);
        mob.setDeltaMovement(Vec3.ZERO);
    }

    // ------------------------------------------------------------------
    // forced fall: the block under a unit is gone
    // ------------------------------------------------------------------

    /**
     * This encounter's own hand on a body: one controlled rise and one accepted displacement.
     *
     * <p>The encounter is the only authority over where a participant stands, so the vanilla writes that move a
     * body on wall-clock ticks - levitation and an accepted knockback or an opening shell's push - cannot be left
     * to argue with the grid pin, the shot reconciliation and the forced-fall rule. While a body is owned here,
     * every one of those rules stands down for that exact unit, and nothing else changes: the driver never charges
     * AP, never advances the queue, never widens a zone and never invents a displacement vanilla refused.</p>
     *
     * <p>Two facts are deliberately synchronized here rather than only the AI side: a risen body's
     * <b>authoritative cell</b> and its <b>real fractional feet</b>, and for a player also the frame its client
     * follows. A hold that only moved the server body would be undone by the next pin, and one that only moved the
     * cell would leave the client drawing a unit somewhere else.</p>
     */
    /**
     * The real fractional feet this encounter is treating as authoritative for a unit, when they are not the cell
     * centre.
     *
     * <p>A grid cell is a whole-cell fact, and a controlled displacement can legitimately end between two cells -
     * a clipped push, a parted rise. Snapping such a body back to the centre of its cell would silently undo a
     * displacement this encounter itself proved, so the exact feet are retained here until a real new authority
     * replaces them: a new trajectory, a relocation, a fall, or the unit leaving. Nothing here is a second opinion
     * about where the body is - it is the same authority, kept to the fraction the body really has.</p>
     */
    private final java.util.Map<UUID, Vec3> authoritativeFeet = new java.util.HashMap<>();

    /** Adopt those exact feet as the body's authority (written by the motion driver and by a landed relocation). */
    private void retainFeet(UUID id, Vec3 feet) {
        if (id == null || feet == null) return;
        authoritativeFeet.put(id, feet);
    }

    /** Give that body's authority back to its cell centre: some other rule now decides where it really is. */
    private void releaseFeet(UUID id) {
        if (id != null) authoritativeFeet.remove(id);
    }

    private final com.tactical.neoforge.battle.motion.ControlledMotion motion =
            new com.tactical.neoforge.battle.motion.ControlledMotion(new com.tactical.neoforge.battle.motion.ControlledMotion.Seat() {
                @Override public ServerLevel level() { return level; }

                @Override public boolean insideZone(GridPos cell) { return cell != null && zone.contains(cell); }

                @Override public boolean cellFree(GridPos cell, UUID bodyId) { return !occupiedByOthers(cell, bodyId); }

                /**
                 * Every cell of that swept box, not only its destination: another live body and a reservation
                 * both count.
                 *
                 * <p>The exempt body is the one whose own action caused the displacement - an opening shell is
                 * legitimately inside the box it opens into. Nothing else is excused, so a bystander, an ally, an
                 * opponent of another encounter or a member mid-trajectory still refuses the move instead of being
                 * passed through.</p>
                 */
                @Override public boolean sweepFree(UUID bodyId, AABB box, UUID exceptBody) {
                    return boxFreeOfBodies(bodyId, box, exceptBody);
                }

                /**
                 * Make the encounter agree with where the body really is, for an AI unit or for a member.
                 *
                 * <p>This is also the one place an accepted displacement is handed back to the forced-fall rule.
                 * A push can end <em>inside</em> the body's own cell - 0.601 above its floor - and the ordinary
                 * rule asks the block below the integer cell, which answers "supported" about a body standing in
                 * mid air. The real feet are adopted first, so the question is asked of the whole body at the
                 * exact place it really is; a body the driver still owns (a rise being held) is never dropped
                 * here, which is what keeps a held or still-rising unit exactly where the native cause put it.</p>
                 */
                @Override public void settled(LivingEntity body, UUID bodyId, GridPos cell, Vec3 feet) {
                    if (cell == null) return;
                    EnemyState state = enemies.get(bodyId);
                    if (state != null && state.mob == body) {
                        state.cell = cell;
                        state.airOffset = feet == null ? Vec3.ZERO : feet.subtract(centerOf(cell));
                        retainFeet(bodyId, feet);
                        beginPreciseFallIfUnsupported(body, bodyId, false, cell, feet);
                        return;
                    }
                    PlayerMember member = members.get(bodyId);
                    if (member != null && member.entity == body) {
                        member.state.cell(cell);
                        retainFeet(bodyId, feet);
                        beginPreciseFallIfUnsupported(body, bodyId, true, cell, feet);
                    }
                }

                /**
                 * A player's own frame follows its held body physically; an AI unit has no client of its own.
                 *
                 * <p>A newly committed frame is the one moment the exact fractional feet have to reach the owning
                 * client, and they can only do so through vanilla's acknowledged correction. The correction is
                 * spent only when the frame really moves the body away from the feet the client was last given, so
                 * a held tick that is already aligned stays a plain animation update. The stop/facing packet is
                 * still sent afterwards, unchanged.</p>
                 */
                @Override public void frameWritten(LivingEntity body, UUID bodyId, Vec3 feet) {
                    if (feet == null) return;
                    PlayerMember member = members.get(bodyId);
                    if (member == null || member.entity != body) return;
                    if (member.clientFeet == null || member.clientFeet.distanceToSqr(feet) > CLIENT_FEET_ALIGNED) {
                        setPlayerPosition(member, feet);
                        correctPlayerPosition(member, feet);
                        member.clientFeet = feet;
                    } else {
                        setPlayerPosition(member, feet);
                    }
                    sendPlayerMotion(member, List.of());
                }

                @Override public void released(LivingEntity body, UUID bodyId) { }
            });

    /**
     * End every controlled hold whose native cause is really gone.
     *
     * <p>Levitation's duration belongs to the own-turn clock, but whether the effect is on the body is a fact of
     * this tick. A hold that outlived its own effect would keep a unit floating for free until its next turn, so it
     * is released here - and only here - as soon as the effect is gone, dies, is removed or leaves this level. Both
     * an AI unit and an ordinary member are checked: the translation is a rule about the native effect, not about
     * which side of the battle the body fights on.</p>
     */
    private void maintainLevitationHolds() {
        for (EnemyState state : List.copyOf(enemies.values())) {
            UUID id = state.mob.getUUID();
            if (motion.heldY(id) == null) continue;
            Mob body = state.mob;
            if (!body.isAlive() || body.isRemoved() || body.level() != level
                    || !body.hasEffect(net.minecraft.world.effect.MobEffects.LEVITATION)) {
                // Hand the body over at the position it really has, so the descent begins where it really floats
                // instead of from a cell it left several turns ago.
                state.cell = new GridPos(Mth.floor(body.getX()), Mth.floor(body.getY() + 1.0E-7D),
                        Mth.floor(body.getZ()));
                motion.release(id);
                if (DeveloperTrace.enabled()) {
                    Tactical.LOGGER.info("[Tactical] dev-trace levitation hold released session={} uuid={} y={}",
                            session.sessionId(), id, body.getY());
                }
            }
        }
        for (PlayerMember member : List.copyOf(members.values())) {
            UUID id = member.id();
            if (motion.heldY(id) == null) continue;
            ServerPlayer body = member.entity;
            if (!body.isAlive() || body.isRemoved() || body.level() != level
                    || !body.hasEffect(net.minecraft.world.effect.MobEffects.LEVITATION)) {
                member.state.cell(new GridPos(Mth.floor(body.getX()), Mth.floor(body.getY() + 1.0E-7D),
                        Mth.floor(body.getZ())));
                motion.release(id);
            }
        }
    }

    /** True when that unit may not be pinned, snapped, knocked back or dropped by the other motion rules. */
    private boolean motionOwns(UUID id) {
        return motion.owns(id);
    }

    private boolean occupiedByOthers(GridPos cell, UUID bodyId) {
        for (PlayerMember member : members.values()) {
            if (!member.id().equals(bodyId) && member.state.cell().equals(cell)) return true;
        }
        for (EnemyState other : enemies.values()) {
            if (other.mob.getUUID().equals(bodyId)) continue;
            if (other.mob.isAlive() && !other.mob.isRemoved() && other.cell.equals(cell)) return true;
        }
        return false;
    }

    /**
     * One encounter's own falling units.
     *
     * <p>A member is pinned to its grid cell every tick, so a removed support would otherwise leave it
     * hovering in the air forever. The fall is its own state, never a paid move: it charges no AP, counts
     * no successful action and restores nothing. While any unit of this encounter is falling the
     * encounter is busy, so no new command is accepted and the turn queue does not advance.</p>
     */
    /**
     * The real feet each falling spider keeps, keyed by the falling unit's id.
     *
     * <p>The encounter's forced fall is cell based - every unit of every type descends one <em>cell</em> at a
     * time - and that is right for a body the size of a cell. A spider is 1.4 wide and holds a lateral offset
     * against the wall it was on, so animating it through cell centres would push its body into the wall it just
     * left. Only the exact two spider types are recorded here; every other unit keeps the untouched path.</p>
     */
    private final java.util.Map<UUID, Vec3> spiderFallFeet = new java.util.HashMap<>();

    private final com.tactical.neoforge.battle.terrain.TerrainFall terrainFall =
            new com.tactical.neoforge.battle.terrain.TerrainFall();

    /** True while some unit of this encounter is still falling. */
    public boolean terrainFallActive() { return terrainFall.busy(); }

    /** A turn advance that arrived while a unit was falling; it runs once the last fall settles. */
    private boolean pendingTurnAdvance;

    /**
     * Start a fall for every unit of this encounter that has really lost its support.
     *
     * <p>Only this encounter's own units are inspected - never the whole world - and a unit that holds
     * itself up (it flies, swims, climbs, rides or glides) is left alone: its own movement rules already
     * answer what happens next.</p>
     */
    private void beginTerrainFallIfNeeded() {
        for (PlayerMember member : List.copyOf(members.values())) {
            if (member.state.moving()) continue;
            startFallIfUnsupported(member.id(), true, member.state.cell(), member.entity);
        }
        for (EnemyState enemy : List.copyOf(enemies.values())) {
            if (enemyMoving && enemy.mob.getUUID().toString().equals(queue.current())) continue;
            startFallIfUnsupported(enemy.mob.getUUID(), false, enemy.cell, enemy.mob);
        }
    }

    private void startFallIfUnsupported(UUID id, boolean player, GridPos cell, LivingEntity unit) {
        if (id == null || unit == null || cell == null) return;
        if (!unit.isAlive() || unit.isRemoved() || unit.level() != level) return;
        if (terrainFall.unit(id) != null) return;
        if (DeveloperTrace.enabled() && unit instanceof net.minecraft.world.entity.monster.Shulker) {
            Tactical.LOGGER.info("[Tactical] dev-trace fall check session={} uuid={} cell={} zone={} selfUp={} "
                            + "support={} owned={}", session.sessionId(), id, cell, zone.contains(cell),
                    holdsItselfUp(unit), hasSupportBelow(cell), motionOwns(id));
        }
        // A body the encounter is holding is not unsupported: the native effect or the accepted impulse is what
        // keeps it up, and the driver hands it back (and only then a fall may start) at its own boundary.
        if (motionOwns(id)) return;
        if (!zone.contains(cell)) return;
        if (holdsItselfUp(unit)) return;
        // A shell glued to a legal face carries itself: for that type the support question is vanilla's own
        // canStayAt, not "is there a floor below". A hanging or wall shell is not an unsupported body, and
        // treating one as a fall would leave it in a descent it can never finish.
        if (shulkers.heldByItsOwnFace(unit)) return;
        if (hasSupportBelow(cell)) return;
        TerrainFall.Unit falling = terrainFall.begin(id, player, cell);
        releaseFeet(id);
        // A wide spider holds its own lateral position against the wall it lost; the cells it falls through are
        // only half of that fact. Remembering the real feet here is what lets the descent keep them instead of
        // sliding the whole body onto the centre of every cell, which would put it back inside the wall.
        if (!player && SpiderSurface.supports(unit)) spiderFallFeet.put(id, unit.position());
        // This family keeps its real X/Z and its real fractional Y the same way; only the bridge that steps it
        // differs, because a body can be interrupted less than a whole block above its own floor.
        if (!player && SlimeGround.supports(unit)) slimeFallFeet.put(id, unit.position());
        // The landing is a reservation that keeps two falling units apart, and it is recomputed from the
        // live world for as long as the descent lasts.
        refreshFallLanding(falling);
        journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_FALL_BEGIN,
                BattleText.name(unit), BattleText.literal(cell.toString())));
        sendState();
    }

    /** A unit that carries itself - flight, water, a ladder, a glider, a mount - is not affected. */
    private static boolean holdsItselfUp(LivingEntity unit) {
        if (unit == null) return true;
        if (AerialMovement.supports(unit)) return true;
        if (unit.isPassenger() || unit.isFallFlying()) return true;
        if (unit.isInWater() || unit.isInLava() || unit.onClimbable()) return true;
        return unit instanceof ServerPlayer player && player.getAbilities().flying;
    }

    private boolean hasSupportBelow(GridPos cell) {
        BlockPos ground = new BlockPos(cell.x(), cell.y() - 1, cell.z());
        return !level.getBlockState(ground).getCollisionShape(level, ground).isEmpty();
    }

    // ------------------------------------------------------------------
    // a displacement that ended inside one cell: the fall starts from the real feet
    // ------------------------------------------------------------------

    /** How close the exact feet have to be to a real collision surface for it to be contact, not a height. */
    private static final double SUPPORT_CONTACT = 1.0E-6D;

    /** How much real area one collision-shape component must share with the footprint to be that body's floor. */
    private static final double SUPPORT_OVERLAP = 1.0E-9D;

    /**
     * What the real world says about the floor under one whole body at one exact point.
     *
     * <p>Three answers, never confused: the surface the footprint would come to rest on, whether any surface
     * exists between those feet and the build floor at all, and - by the answer being {@code null} - that the
     * world could not be read. "Unknown" is not "no floor", and neither is "standing".</p>
     */
    private record RealSupport(double surface, boolean floorFound) { }

    /**
     * The one real surface this whole body would come to rest on at those exact feet.
     *
     * <p>The integer question - is the block under the cell solid - answers something else entirely: a body
     * interrupted 0.601 above its floor is inside a "supported" cell and standing in mid air at the same time.
     * Here every block column the real bounding box covers is asked for its own highest collision surface at or
     * below the feet, and the body's floor is the highest of those, which is exactly where vanilla's own
     * collision would stop it. A fractional surface (a slab, a partial block) is therefore a real landing, not a
     * slice every descent has to wait out.</p>
     *
     * <p>A block is not one height: only the collision-shape <b>components</b> that really overlap the body's
     * footprint count. A tall part standing beside the feet - a stair's upper step, a fence post at the edge of
     * the box, a half-block wall the body merely touches - is not the floor this body would rest on, and a lower
     * tread under the feet is not skipped just because a taller part of the same block exists elsewhere. The
     * footprint test is what makes precise support precise; the whole-block maximum could call a hang contact or
     * miss the real tread entirely.</p>
     *
     * @return {@code null} when a column the body covers is not loaded, so nothing is claimed from a guess
     */
    private RealSupport realSupportBelow(LivingEntity body, Vec3 feet) {
        if (body == null || feet == null) return null;
        AABB box = BodyGeometry.bodyAt(body, feet);
        if (box == null) return null;
        // Only the columns the body really covers a width of; a box that merely touches a boundary at its far
        // face does not rest on that column.
        int minX = Mth.floor(box.minX + 1.0E-9D);
        int maxX = Math.max(minX, Mth.floor(box.maxX - 1.0E-9D));
        int minZ = Mth.floor(box.minZ + 1.0E-9D);
        int maxZ = Math.max(minZ, Mth.floor(box.maxZ - 1.0E-9D));
        int topY = Mth.floor(feet.y);
        int bottomY = level.getMinBuildHeight();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        double surface = -Double.MAX_VALUE;
        boolean found = false;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                // A read of an unloaded column answers "nothing here" and would become a free fall through the
                // world, so the question is refused instead of answered.
                if (!level.hasChunk(x >> 4, z >> 4)) return null;
                for (int y = topY; y >= bottomY; y--) {
                    cursor.set(x, y, z);
                    BlockState state = level.getBlockState(cursor);
                    VoxelShape shape = state.getCollisionShape(level, cursor);
                    if (shape.isEmpty()) continue;
                    // Every component of that block is asked its own height, and only the ones that share a real
                    // area with the footprint are floor candidates for this body.
                    double columnTop = -Double.MAX_VALUE;
                    boolean columnFound = false;
                    for (AABB part : shape.toAabbs()) {
                        if (x + part.maxX <= box.minX + SUPPORT_OVERLAP
                                || x + part.minX >= box.maxX - SUPPORT_OVERLAP
                                || z + part.maxZ <= box.minZ + SUPPORT_OVERLAP
                                || z + part.minZ >= box.maxZ - SUPPORT_OVERLAP) {
                            continue;
                        }
                        double top = y + part.maxY;
                        if (top > feet.y + SUPPORT_CONTACT) continue;
                        if (!columnFound || top > columnTop) columnTop = top;
                        columnFound = true;
                    }
                    if (!columnFound) continue;
                    if (!found || columnTop > surface) surface = columnTop;
                    found = true;
                    break;
                }
            }
        }
        return new RealSupport(surface, found);
    }

    /**
     * Hand a body that an accepted displacement left above its own floor back to the forced-fall rule.
     *
     * <p>Only the controlled-motion bridge calls this, and only once the driver no longer owns the body: a rise
     * that is being held, a levitation the effect still carries, a body that carries itself, a shell glued to its
     * own face and anything outside this battlefield are all left to their existing owner. What is new is only
     * the last question, asked of the <b>real whole body</b> instead of the integer cell below it.</p>
     */
    private void beginPreciseFallIfUnsupported(LivingEntity body, UUID id, boolean player, GridPos cell, Vec3 feet) {
        if (body == null || id == null || cell == null || feet == null) return;
        if (!body.isAlive() || body.isRemoved() || body.level() != level) return;
        if (terrainFall.unit(id) != null) return;
        // The very same two gates the ordinary start uses: a body whose own trajectory is still advancing is
        // not an unsupported body, it is a body in the middle of a move.
        PlayerMember member = members.get(id);
        if (member != null && member.state.moving()) return;
        if (enemyMoving && id.toString().equals(queue.current())) return;
        // The driver still owns it: a held or still-rising body is kept up by that hold, not by a floor.
        if (motionOwns(id)) return;
        if (!zone.contains(cell)) return;
        if (holdsItselfUp(body)) return;
        // A live levitation effect is a native cause this encounter honours at the body's own turn boundary. It
        // is not a floor, and it must never be turned into a descent in the middle of its own hold.
        if (body.hasEffect(net.minecraft.world.effect.MobEffects.LEVITATION)) return;
        if (shulkers.heldByItsOwnFace(body)) return;
        RealSupport support = realSupportBelow(body, feet);
        if (support == null) return;
        if (support.floorFound() && support.surface() >= feet.y() - SUPPORT_CONTACT) return;
        TerrainFall.Unit falling = terrainFall.begin(id, player, cell);
        TerrainFall.PreciseFeet precise = falling.beginPrecise(feet.x, feet.y, feet.z);
        refreshFallLanding(falling);
        if (DeveloperTrace.enabled()) {
            Tactical.LOGGER.info("[Tactical] dev-trace precise fall begin session={} uuid={} feet=({},{},{}) "
                            + "support={} cell={}", session.sessionId(), id,
                    String.format(java.util.Locale.ROOT, "%.4f", precise.x()), precise.fromY(),
                    String.format(java.util.Locale.ROOT, "%.4f", precise.z()),
                    support.floorFound() ? String.format(java.util.Locale.ROOT, "%.4f", support.surface()) : "none",
                    cell);
        }
        journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_FALL_BEGIN,
                BattleText.name(body), BattleText.literal(cell.toString())));
        sendState();
    }

    /**
     * One tick of a precise fall: keep the real lateral position, ask the real floor, descend one bounded slice.
     *
     * <p>Nothing here snaps a body to a cell centre or to an unproved fraction. The slice is the same bounded
     * descent speed every other sub-block fall of this encounter uses ({@link #subCellDescent()}), swept as the
     * whole body box between the two positions it really occupies, proved inside the battlefield, inside loaded
     * columns, free of collisions and free of every other participant and reservation, and then written through
     * the same precise native correction seam an accepted impulse already uses. A refused slice moves nothing and
     * keeps the fall's own deadline, so a blocked or unloaded column ends in the existing exception path instead
     * of a fabricated landing.</p>
     */
    private void stepPreciseFall(TerrainFall.Unit unit) {
        TerrainFall.PreciseFeet precise = unit.precise();
        PlayerMember member = members.get(unit.id());
        EnemyState enemy = member == null ? enemies.get(unit.id()) : null;
        LivingEntity body = member != null ? member.entity : enemy == null ? null : enemy.mob;
        if (precise == null || body == null || !body.isAlive() || body.isRemoved() || body.level() != level) {
            terrainFall.end(unit.id());
            return;
        }
        Vec3 from = new Vec3(precise.x(), precise.y(), precise.z());
        RealSupport support = realSupportBelow(body, from);
        // The world did not answer: do not move on a guess, and let the deadline decide.
        if (support == null) return;
        if (support.floorFound() && support.surface() >= from.y - SUPPORT_CONTACT) {
            settlePreciseFall(unit, body, new Vec3(from.x, support.surface(), from.z));
            return;
        }
        double floor = support.floorFound() ? support.surface() : -Double.MAX_VALUE;
        double target = Math.max(floor, from.y - subCellDescent());
        if (!(target < from.y - SUPPORT_CONTACT)) return;
        Vec3 to = new Vec3(from.x, target, from.z);
        if (!preciseSliceClear(body, from, to)) return;
        precise.y(target);
        // The authoritative cell follows the real feet, so occupancy stays truthful while the body descends -
        // and a sub-block drop inside one cell keeps the cell it never left.
        GridPos descended = new GridPos(BodyGeometry.floor(to.x), BodyGeometry.floor(to.y), BodyGeometry.floor(to.z));
        if (!descended.equals(unit.cell())) {
            unit.cell(descended);
            if (member != null) member.state.cell(descended);
            else if (enemy != null) enemy.cell = descended;
        }
        writePreciseFrame(member, body, to);
        if (target <= floor + SUPPORT_CONTACT) settlePreciseFall(unit, body, to);
    }

    /** One accepted slice reaches the body and, for a member, the client that follows it. */
    private void writePreciseFrame(PlayerMember member, LivingEntity body, Vec3 feet) {
        if (member != null) {
            setPlayerPosition(member, feet);
            correctPlayerPosition(member, feet);
            member.clientFeet = feet;
            // A stop/facing packet: a paid trajectory cannot express a sub-cell drop and must not stay
            // interpolating a target this fall already left behind.
            sendPlayerMotion(member, List.of());
            return;
        }
        body.setPos(feet.x, feet.y, feet.z);
        body.setDeltaMovement(Vec3.ZERO);
        body.fallDistance = 0.0F;
    }

    /** The whole body between the two positions it really occupies, proved as one swept box. */
    private boolean preciseSliceClear(LivingEntity body, Vec3 from, Vec3 to) {
        AABB swept = BodyGeometry.swept(body, from, to);
        if (swept == null) return false;
        if (swept.minY < level.getMinBuildHeight() || swept.maxY > level.getMaxBuildHeight()) return false;
        if (!level.getWorldBorder().isWithinBounds(swept)) return false;
        if (!BodyGeometry.loaded(level, swept)) return false;
        if (level.getBlockCollisions(body, swept).iterator().hasNext()) return false;
        if (!BodyGeometry.boxInsideZone(swept, zone::contains)) return false;
        return boxFreeOfBodies(body.getUUID(), swept, null);
    }

    /**
     * Land a precise fall on the real surface the whole body really reached.
     *
     * <p>The contact is proved a second time before anything is written: the reported floor has to be the floor
     * at those exact feet, and the body box there has to pass the same unified sweep a descent slice passes -
     * loaded, inside the world, collision free with the body's own context, inside this battlefield, and free of
     * every other participant and reservation. Only then is the fall ended - once - and the exact feet retained
     * as the encounter's authority, so the ordinary pin keeps them instead of pulling the body onto a cell centre
     * it never stood on. The whole-cell count is what the fall-damage rule already uses, which is why a descent
     * inside one cell costs nothing.</p>
     *
     * @return true when the fall really ended here
     */
    private boolean settlePreciseFall(TerrainFall.Unit unit, LivingEntity body, Vec3 feet) {
        RealSupport support = realSupportBelow(body, feet);
        if (support == null || !support.floorFound()) return false;
        if (Math.abs(support.surface() - feet.y) > SUPPORT_CONTACT) return false;
        // The landing spot is proved with the very same sweep every descent slice uses - loaded columns, build
        // limits, the world border, collision shapes with this body's own context, the battlefield and every
        // other participant and reservation - so a contact is never written where the box would not be legal.
        if (!preciseSliceClear(body, feet, feet)) return false;
        GridPos landing = new GridPos(BodyGeometry.floor(feet.x), BodyGeometry.floor(feet.y),
                BodyGeometry.floor(feet.z));
        GridPos origin = unit.origin();
        int cells = Math.max(0, origin.y() - landing.y());
        terrainFall.end(unit.id());
        retainFeet(unit.id(), feet);
        PlayerMember member = members.get(unit.id());
        if (member != null && member.entity == body) {
            member.state.cell(landing);
            setPlayerPosition(member, feet);
            correctPlayerPosition(member, feet);
            member.clientFeet = feet;
            sendPlayerMotion(member, List.of());
            settleFallDamage(body, landing, cells);
            journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_FALL,
                    BattleText.name(body), BattleText.literal(origin.toString()),
                    BattleText.literal(landing.toString()), cells));
            removeDeadEnemies();
            if (!finished) sendState();
            return true;
        }
        EnemyState enemy = enemies.get(unit.id());
        if (enemy == null || enemy.mob != body) return true;
        enemy.cell = landing;
        enemy.mob.setPos(feet.x, feet.y, feet.z);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        // A landed body of a family with its own surface state keeps whichever legal node it really reached.
        resyncSpiderSurface(enemy, landing);
        resyncGuardianHold(enemy);
        settleFallDamage(body, landing, cells);
        journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_FALL,
                BattleText.name(body), BattleText.literal(origin.toString()),
                BattleText.literal(landing.toString()), cells));
        removeDeadEnemies();
        if (!finished) sendState();
        return true;
    }

    private boolean standableCell(GridPos cell) {
        return standableIgnoring(cell, null);
    }

    /**
     * {@link LevelGridWorld#isStandable} with one position treated as already removed.
     *
     * <p>The pre-check of a break has to answer "what will be standable once this block is gone" while the
     * block is still there, and the descent has to answer the same question against the real world. One
     * implementation for both, so the promise made before the break is the promise the fall keeps.</p>
     */
    private boolean standableIgnoring(GridPos cell, BlockPos removed) {
        return standableIgnoring(cell, removed, null);
    }

    /**
     * The same question for an action that removes <em>two</em> blocks at once.
     *
     * <p>A door pair is one object, so the fall question has to be asked of the world in which both halves are
     * already gone. Asking it about one half would let the other half still count as somebody's landing
     * support, which is exactly what the removal then takes away.</p>
     */
    private boolean standableIgnoring(GridPos cell, BlockPos removed, BlockPos alsoRemoved) {
        if (cell.y() <= level.getMinBuildHeight() || cell.y() >= level.getMaxBuildHeight() - 1) return false;
        BlockPos feet = new BlockPos(cell.x(), cell.y(), cell.z());
        BlockPos head = feet.above();
        if (!collides(feet.below(), removed, alsoRemoved)) return false;
        if (collides(feet, removed, alsoRemoved)) return false;
        if (collides(head, removed, alsoRemoved)) return false;
        return level.getFluidState(feet).isEmpty() && level.getFluidState(head).isEmpty();
    }

    private boolean collides(BlockPos pos, BlockPos removed) {
        return collides(pos, removed, null);
    }

    private boolean collides(BlockPos pos, BlockPos removed, BlockPos alsoRemoved) {
        if (removed != null && removed.equals(pos)) return false;
        if (alsoRemoved != null && alsoRemoved.equals(pos)) return false;
        return !level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
    }

    private boolean enterableCell(GridPos cell) {
        BlockPos feet = new BlockPos(cell.x(), cell.y(), cell.z());
        BlockPos head = feet.above();
        return level.getBlockState(feet).getCollisionShape(level, feet).isEmpty()
                && level.getBlockState(head).getCollisionShape(level, head).isEmpty();
    }

    /**
     * Whether that swept box is free of every live participant body and every reservation but these two.
     *
     * <p>Asked for the whole box, because a body is not its destination cell: a displacement that passes through a
     * neighbour on its way somewhere free is still a displacement through a body.</p>
     */
    private boolean boxFreeOfBodies(UUID bodyId, AABB box, UUID exceptBody) {
        if (box == null) return false;
        for (PlayerMember member : members.values()) {
            if (member.id().equals(bodyId) || member.id().equals(exceptBody)) continue;
            if (member.state.moving()) {
                if (boxOverlapsCells(box, memberTrajectoryCells(member))) return false;
                continue;
            }
            if (boxOverlapsCell(box, member.state.cell())) return false;
        }
        for (EnemyState other : enemies.values()) {
            UUID otherId = other.mob.getUUID();
            if (otherId.equals(bodyId) || otherId.equals(exceptBody)) continue;
            if (!other.mob.isAlive() || other.mob.isRemoved() || other.mob.level() != level) continue;
            if (boxOverlapsCell(box, other.cell)) return false;
        }
        return true;
    }

    /** The cells a moving member's own trajectory still owns: its step target and the rest of its path. */
    private List<GridPos> memberTrajectoryCells(PlayerMember member) {
        List<GridPos> cells = new ArrayList<>(4);
        GridPos target = member.state.stepTarget();
        if (target != null) cells.add(target);
        List<GridPos> path = member.state.path();
        for (int index = member.state.pathIndex(); index < path.size(); index++) cells.add(path.get(index));
        return cells;
    }

    private boolean boxOverlapsCells(AABB box, List<GridPos> cells) {
        for (GridPos cell : cells) if (boxOverlapsCell(box, cell)) return true;
        return false;
    }

    private static boolean boxOverlapsCell(AABB box, GridPos cell) {
        if (box == null || cell == null) return false;
        return cell.x() >= Mth.floor(box.minX) && cell.x() <= Mth.floor(box.maxX)
                && cell.y() >= Mth.floor(box.minY) && cell.y() <= Mth.floor(box.maxY)
                && cell.z() >= Mth.floor(box.minZ) && cell.z() <= Mth.floor(box.maxZ);
    }

    private boolean occupiedByOther(GridPos cell, UUID except) {
        for (PlayerMember member : members.values()) {
            if (member.id().equals(except)) continue;
            if (member.state.cell().equals(cell)) return true;
        }
        for (EnemyState enemy : enemies.values()) {
            if (enemy.mob.getUUID().equals(except)) continue;
            if (enemy.mob.isAlive() && !enemy.mob.isRemoved() && enemy.cell.equals(cell)) return true;
        }
        return false;
    }

    /** The units standing on exactly this block; a grid cell holds one unit, so this is at most one. */
    private List<UUID> unitsStandingOn(BlockPos broken) {
        return unitsStandingOn(broken, null);
    }

    /** The units standing on either block, for an action that removes both of them. */
    private List<UUID> unitsStandingOn(BlockPos broken, BlockPos alsoBroken) {
        List<UUID> ids = new ArrayList<>(2);
        for (BlockPos block : alsoBroken == null ? List.of(broken) : List.of(broken, alsoBroken)) {
            GridPos above = new GridPos(block.getX(), block.getY() + 1, block.getZ());
            for (PlayerMember member : members.values()) {
                if (member.state.cell().equals(above) && !ids.contains(member.id())) ids.add(member.id());
            }
            for (EnemyState enemy : enemies.values()) {
                if (enemy.mob.isAlive() && !enemy.mob.isRemoved() && enemy.cell.equals(above)
                        && !ids.contains(enemy.mob.getUUID())) {
                    ids.add(enemy.mob.getUUID());
                }
            }
        }
        return ids;
    }

    /**
     * Before a support goes away: every unit that would lose it must have a legal landing in this zone.
     *
     * <p>It refuses instead of acting when a column has no landing at all, ends outside the zone or ends
     * on a cell another unit already holds - a break may not drop somebody out of the battle, and two
     * falling units may not arrive in the same cell.</p>
     */
    private boolean precheckLosingSupport(BlockPos broken) {
        return precheckLosingSupport(broken, null);
    }

    /**
     * Before one action removes <em>both</em> blocks: every unit that would lose its footing must have a legal
     * landing in this zone, in the world where both are already gone.
     *
     * <p>A door pair is one object here as well: simulating only the upper half disappear would leave the
     * lower half standing in the simulated world and let it count as a landing spot that this action then
     * takes away too.</p>
     */
    private boolean precheckLosingSupport(BlockPos broken, BlockPos alsoBroken) {
        for (UUID id : unitsStandingOn(broken, alsoBroken)) {
            LivingEntity unit = participantEntity(id);
            if (unit == null || holdsItselfUp(unit)) continue;
            GridPos from = participantCellOf(id);
            if (from == null) continue;
            boolean found = com.tactical.neoforge.battle.terrain.FallPlanner.resolve(from,
                    cell -> standableIgnoring(cell, broken, alsoBroken), zone::contains,
                    cell -> occupiedByOther(cell, id) || terrainFall.claimedByOther(cell, id)).isPresent();
            if (!found) return false;
        }
        return true;
    }

    private LivingEntity participantEntity(UUID id) {
        PlayerMember member = members.get(id);
        if (member != null) return member.entity;
        EnemyState enemy = enemies.get(id);
        return enemy == null ? null : enemy.mob;
    }

    private GridPos participantCellOf(UUID id) {
        PlayerMember member = members.get(id);
        if (member != null) return member.state.cell();
        EnemyState enemy = enemies.get(id);
        return enemy == null ? null : enemy.cell;
    }

    /** One tick of every fall in flight; true while the encounter must stay busy. */
    private boolean stepTerrainFall() {
        if (!terrainFall.busy()) return false;
        for (TerrainFall.Unit unit : terrainFall.units()) {
            unit.advance();
            if (unit.expired()) {
                abandonTerrainFall(unit);
                continue;
            }
            if (unit.precise() != null) stepPreciseFall(unit);
            else if (unit.player()) stepFallingPlayer(unit);
            else stepFallingEnemy(unit);
        }
        if (!terrainFall.busy()) {
            if (pendingTurnAdvance) {
                // The barrier lifts: a turn advance that was refused while units were in the air runs now,
                // in the same tick the last one landed, so the queue never stalls on a removed actor.
                // beginTurn broadcasts the cleared flag itself.
                pendingTurnAdvance = false;
                if (!finished) advanceTurn();
                else sendState();
                return true;
            }
            // The last unit landed: the snapshot carries the busy flag, so one broadcast clears "waiting for
            // the units to land" for every client in this same tick. The tick then continues normally, which
            // is what re-pins the landed body at the cell it actually reached.
            sendState();
            return false;
        }
        return true;
    }

    private void stepFallingPlayer(TerrainFall.Unit unit) {
        PlayerMember member = members.get(unit.id());
        if (member == null) { terrainFall.end(unit.id()); return; }
        ServerPlayer player = member.entity;
        if (!player.isAlive() || player.isRemoved() || player.level() != level) { terrainFall.end(unit.id()); return; }
        if (unit.stepTo() == null) {
            // Terrain and the roster can both change while a unit is in the air, so the landing is asked
            // again before every decision instead of trusting the one the pre-check promised.
            refreshFallLanding(unit);
            com.tactical.neoforge.battle.terrain.FallPlanner.Step step =
                    com.tactical.neoforge.battle.terrain.FallPlanner.next(unit.cell(), this::hasSupportBelow,
                            cell -> enterableForFall(cell, unit.id()));
            if (step == com.tactical.neoforge.battle.terrain.FallPlanner.Step.LAND) {
                settlePlayerFall(unit, member);
                return;
            }
            if (step == com.tactical.neoforge.battle.terrain.FallPlanner.Step.STUCK) {
                // No floor under the unit and the cell below refuses it (a block or another combatant):
                // waiting is not landing. The deadline keeps running, so a column that stays blocked ends
                // in the explicit exception path instead of a fake landing that re-pins the body and
                // restarts the timer.
                return;
            }
            GridPos next = below(unit.cell());
            if (!zone.contains(next)) { abandonTerrainFall(unit); return; }
            unit.beginStep(unit.cell(), next, fallStepTicks());
            // The owning client follows this one-cell descent through the fall's own trajectory packet:
            // never the paid move's state, which a player who has not moved this turn has not filled in.
            sendFallMotion(member, unit.stepFrom(), unit.stepTo(), fallStepTicks());
        }
        double sliceFrom = fallFraction(unit, unit.progress());
        double sliceTo = fallFraction(unit, unit.progress() + 1);
        if (!clearFallSlice(unit, player, sliceFrom, sliceTo)) {
            // Blocked mid-step: terrain or a combatant entered the segment the body was already moving
            // through. The body stays at its last verified sample, the client stops interpolating a target
            // that no longer holds, and the next tick re-plans from the integer cell it still occupies -
            // the fall keeps its own deadline instead of being restarted.
            unit.endStep();
            cancelFallMotion(member);
            return;
        }
        unit.progress(unit.progress() + 1);
        setPlayerPosition(member, DropClearance.sample(unit.stepFrom(), unit.stepTo(), unit.fraction()));
        if (unit.fraction() >= 1.0D) {
            GridPos arrived = unit.stepTo();
            unit.stepLanded(arrived);
            member.state.cell(arrived);
        }
    }

    private void stepFallingEnemy(TerrainFall.Unit unit) {
        EnemyState enemy = enemies.get(unit.id());
        if (enemy == null || !enemy.mob.isAlive() || enemy.mob.isRemoved()) {
            terrainFall.end(unit.id());
            spiderFallFeet.remove(unit.id());
            guardianFallFeet.remove(unit.id());
            return;
        }
        Vec3 guardianHeld = guardianFallFeet.get(unit.id());
        if (guardianHeld != null) {
            stepFallingGuardian(unit, enemy, guardianHeld);
            return;
        }
        Vec3 slimeHeld = slimeFallFeet.get(unit.id());
        if (slimeHeld != null) {
            stepFallingSlime(unit, enemy, slimeHeld);
            return;
        }
        Vec3 held = spiderFallFeet.get(unit.id());
        if (held != null) {
            stepFallingSpider(unit, enemy, held.x, held.z);
            return;
        }
        if (unit.stepTo() == null) {
            refreshFallLanding(unit);
            com.tactical.neoforge.battle.terrain.FallPlanner.Step step =
                    com.tactical.neoforge.battle.terrain.FallPlanner.next(unit.cell(), this::hasSupportBelow,
                            cell -> enterableForFall(cell, unit.id()));
            if (step == com.tactical.neoforge.battle.terrain.FallPlanner.Step.LAND) {
                settleEnemyFall(unit, enemy);
                return;
            }
            if (step == com.tactical.neoforge.battle.terrain.FallPlanner.Step.STUCK) return;
            GridPos next = below(unit.cell());
            if (!zone.contains(next)) { abandonTerrainFall(unit); return; }
            unit.beginStep(unit.cell(), next, fallStepTicks());
        }
        double sliceFrom = fallFraction(unit, unit.progress());
        double sliceTo = fallFraction(unit, unit.progress() + 1);
        if (!clearFallSlice(unit, enemy.mob, sliceFrom, sliceTo)) {
            // The same sweep the player path runs: a mob may not be pushed through a block or another
            // unit that entered its segment, and its fall keeps the same deadline while it re-plans.
            unit.endStep();
            return;
        }
        unit.progress(unit.progress() + 1);
        Vec3 position = DropClearance.sample(unit.stepFrom(), unit.stepTo(), unit.fraction());
        enemy.mob.setPos(position.x, position.y, position.z);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        if (unit.fraction() >= 1.0D) {
            GridPos arrived = unit.stepTo();
            unit.stepLanded(arrived);
            enemy.cell = arrived;
        }
    }

    /**
     * One slice of a wide spider's forced descent, at the lateral position it really held.
     *
     * <p>The existing fall decides <em>where</em> and <em>how far</em>: the same cells, the same landing, the same
     * deadline, the same damage settlement. Only the geometry of the body is bridged here, and only for the exact
     * two spider types: the body keeps its real X and Z, the first slice starts from its real fractional feet
     * instead of the cell centre, and every slice sweeps the whole body between the two positions it really
     * occupies. That is what stops a wide body from being dragged back into the wall it just lost, which is what
     * made a normal landing unprovable.</p>
     */
    private void stepFallingSpider(TerrainFall.Unit unit, EnemyState enemy, double x, double z) {
        if (unit.stepTo() == null) {
            refreshFallLanding(unit);
            com.tactical.neoforge.battle.terrain.FallPlanner.Step step =
                    com.tactical.neoforge.battle.terrain.FallPlanner.next(unit.cell(), this::hasSupportBelow,
                            cell -> enterableForFall(cell, unit.id()));
            if (step == com.tactical.neoforge.battle.terrain.FallPlanner.Step.LAND) {
                settleSpiderFall(unit, enemy, x, z);
                return;
            }
            if (step == com.tactical.neoforge.battle.terrain.FallPlanner.Step.STUCK) return;
            GridPos next = below(unit.cell());
            if (!zone.contains(next)) { abandonTerrainFall(unit); return; }
            unit.beginStep(unit.cell(), next, fallStepTicks());
        }
        double from = enemy.mob.getY();
        double target = unit.stepFrom().y() + (unit.stepTo().y() - unit.stepFrom().y())
                * fallFraction(unit, unit.progress() + 1);
        if (!spiderFallSliceClear(enemy.mob, x, from, target, z)) {
            // Something really is in the way of the body it would sweep: keep its own cell and re-plan next
            // tick, exactly as every other falling unit does.
            unit.endStep();
            return;
        }
        unit.progress(unit.progress() + 1);
        enemy.mob.setPos(x, target, z);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        if (unit.fraction() >= 1.0D) {
            GridPos arrived = unit.stepTo();
            unit.stepLanded(arrived);
            enemy.cell = arrived;
        }
    }

    /** The whole body between the position it holds and the one it is about to take, cleared as one box. */
    private boolean spiderFallSliceClear(LivingEntity body, double x, double fromY, double toY, double z) {
        AABB swept = SpiderSurface.bodyAt(body, new Vec3(x, fromY, z))
                .minmax(SpiderSurface.bodyAt(body, new Vec3(x, toY, z)));
        if (!AmphibiousMovement.loaded(level, swept)) return false;
        if (!level.noCollision(body, swept)) return false;
        return !AmphibiousMovement.overlapsBody(level, body, swept);
    }

    /**
     * Land a spider where it really is.
     *
     * <p>The ordinary landing snaps the body onto the centre of its cell, which for a wide body that held a wall
     * is a position it may not be able to stand in. Only the real, legal feet can settle the fall; otherwise
     * its existing deadline keeps running. An invalid stand must never be repaired by an unswept snap.</p>
     */
    private void settleSpiderFall(TerrainFall.Unit unit, EnemyState enemy, double x, double z) {
        GridPos landing = unit.cell();
        GridPos origin = unit.origin();
        int cells = unit.cells();
        Vec3 feet = new Vec3(x, landing.y(), z);
        if (!SpiderSurface.isLegal(level, enemy.mob, SpiderSurface.Node.groundAt(landing, feet))) return;
        terrainFall.end(unit.id());
        spiderFallFeet.remove(unit.id());
        enemy.cell = landing;
        enemy.mob.setPos(feet);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        enemy.mob.fallDistance = 0.0F;
        // A landed spider holds the floor it really reached, not the wall it left.
        resyncSpiderSurface(enemy, landing);
        settleFallDamage(enemy.mob, landing, cells);
        journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_FALL,
                BattleText.name(enemy.mob), BattleText.literal(origin.toString()),
                BattleText.literal(landing.toString()), cells));
        if (!finished) sendState();
    }

    private void settlePlayerFall(TerrainFall.Unit unit, PlayerMember member) {
        GridPos landing = unit.cell();
        GridPos origin = unit.origin();
        int cells = unit.cells();
        terrainFall.end(unit.id());
        member.state.cell(landing);
        snapPlayer(member, landing);
        settleFallDamage(member.entity, landing, cells);
        journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_FALL,
                BattleText.name(member.entity), BattleText.literal(origin.toString()),
                BattleText.literal(landing.toString()), cells));
        // A landing can kill: the existing death path decides the turn, and no fall state may outlive it.
        removeDeadEnemies();
        if (!finished) sendState();
    }

    private void settleEnemyFall(TerrainFall.Unit unit, EnemyState enemy) {
        GridPos landing = unit.cell();
        GridPos origin = unit.origin();
        int cells = unit.cells();
        terrainFall.end(unit.id());
        enemy.cell = landing;
        moveEntity(enemy.mob, landing);
        // A landed spider holds the floor it really reached, not the wall it left.
        resyncSpiderSurface(enemy, landing);
        // A landed guardian holds whichever legal water point it really reached, and none at all if the water it
        // fell out of is gone.
        resyncGuardianHold(enemy);
        settleFallDamage(enemy.mob, landing, cells);
        journal.record("move", BattleText.translatable(BattleText.KEY_MOVE_FALL,
                BattleText.name(enemy.mob), BattleText.literal(origin.toString()),
                BattleText.literal(landing.toString()), cells));
        removeDeadEnemies();
        if (!finished) sendState();
    }

    /**
     * Settle a scripted landing through the vanilla chain.
     *
     * <p>Nothing here decides a threshold. The block that receives the unit gets its own {@code fallOn} -
     * where hay, slime, beds and every other landing rule live - and that call reaches
     * {@code causeFallDamage}, which applies the fall event, the safe-fall-distance and fall-multiplier
     * attributes, and armour/enchantment reduction inside {@code hurt}. Only what vanilla decides outside
     * that call is decided here: slow falling and levitation, which in vanilla reset the fall distance
     * while travelling, and a player's own flight.</p>
     */
    private void settleFallDamage(LivingEntity unit, GridPos landing, int cells) {
        boolean immune = com.tactical.neoforge.battle.terrain.FallPlanner.immuneToFallDamage(
                unit.hasEffect(net.minecraft.world.effect.MobEffects.SLOW_FALLING),
                unit.hasEffect(net.minecraft.world.effect.MobEffects.LEVITATION),
                unit instanceof ServerPlayer player && (player.getAbilities().flying || player.getAbilities().mayfly),
                unit.isFallFlying());
        double distance = com.tactical.neoforge.battle.terrain.FallPlanner.settlementDistance(cells, immune);
        // The descent was scripted, so the vanilla accumulator is not what says how far the unit fell.
        unit.fallDistance = 0.0F;
        if (distance <= 0.0D) return;
        BlockPos ground = new BlockPos(landing.x(), landing.y() - 1, landing.z());
        BlockState landedOn = level.getBlockState(ground);
        landedOn.getBlock().fallOn(level, landedOn, ground, unit, (float) distance);
    }

    /**
     * A fall that outlived its deadline is an exception, not a landing.
     *
     * <p>It is logged, broadcast to the encounter, and the affected unit is taken out of this encounter -
     * roster, queue and occupancy - so vanilla physics owns its position again. The break that started it
     * stays paid: nothing is refunded and no item is duplicated.</p>
     */
    private void abandonTerrainFall(TerrainFall.Unit unit) {
        terrainFall.end(unit.id());
        spiderFallFeet.remove(unit.id());
        slimeFallFeet.remove(unit.id());
        guardianFallFeet.remove(unit.id());
        Tactical.LOGGER.error("[Tactical] forced fall did not settle within {} ticks: {} {} from {} at {} ({} cells); "
                        + "releasing it to vanilla physics", TerrainFall.TIMEOUT_TICKS,
                unit.player() ? "player" : "mob", unit.id(), unit.origin(), unit.cell(), unit.cells());
        Component reason = BattleText.translatable(BattleText.KEY_FALL_ABANDONED);
        journal.record("reject", reason);
        if (unit.player()) {
            PlayerMember member = members.get(unit.id());
            if (member != null) removeMember(member, reason);
        } else {
            boolean acting = leaveRoster(unit.id());
            if (acting && !finished) advanceTurn();
        }
        if (!finished) sendState();
    }

    /**
     * The one roster exit for a single unit: its slot, its queue entry, its claim, its borrowed flags and every
     * family seam this encounter installed.
     *
     * <p>Used by the abnormal fall timeout and by this family's named no-water exit, so the two can never drift:
     * a unit given back this way keeps its real position, its health and its own presence in the world, and gets
     * exactly the flags it arrived with. Nothing is moved, healed or removed from the level.</p>
     *
     * @return true when that unit held the acting slot, so the caller advances the turn once
     */
    private boolean leaveRoster(UUID id) {
        if (id == null) return false;
        EnemyState enemy = enemies.get(id);
        if (enemy == null) return false;
        boolean acting = id.toString().equals(queue.current());
        dropBlazeVolleyFor(id, enemy);
        // A unit that leaves mid-fall also stops owning its trident and its throw pose.
        DrownedTridents.clearOwner(this, id);
        releaseTridentPose(id);
        enemies.remove(id);
        queue.remove(id.toString());
        BattleEffects.forget(enemy.mob);
        ai.remove(enemy.mob);
        BattleManager.releaseActor(this, id);
        // A unit given back must not keep this encounter's own seams: nothing of this encounter may still be
        // pinning or moving the body it released.
        releaseEndermanState(enemy);
        releaseSpiderState(enemy);
        releaseSlimeState(enemy);
        releaseGuardianState(enemy);
        releaseWitchState(enemy);
        enemy.mob.setNoAi(enemy.originalNoAi);
        // The borrowed persistence is not left on a body this encounter no longer owns.
        ((com.tactical.neoforge.mixin.BattleMobPersistenceAccess) enemy.mob)
                .tactical$persistenceRequired(enemy.originalPersistenceRequired);
        enemy.mob.setTarget(null);
        enemy.mob.setDeltaMovement(Vec3.ZERO);
        return acting;
    }

    /**
     * Re-resolve a fall's landing against the live world and the live roster.
     *
     * <p>Only a reservation: it keeps two falling units from choosing one cell, and a landing that has
     * become impossible is simply dropped rather than remembered.</p>
     */
    private void refreshFallLanding(TerrainFall.Unit unit) {
        unit.landing(com.tactical.neoforge.battle.terrain.FallPlanner
                .resolve(unit.cell(), this::standableCell, zone::contains,
                        cell -> occupiedByOther(cell, unit.id()) || terrainFall.claimedByOther(cell, unit.id()))
                .map(com.tactical.neoforge.battle.terrain.FallPlanner.Landing::cell).orElse(null));
    }

    /**
     * Whether a falling body may move into this cell.
     *
     * <p>Blocks alone are not enough: another combatant, a member already animating into that cell, and
     * another fall's reservation all make it unusable, which is what stops a fall from passing through or
     * stacking onto somebody.</p>
     */
    private boolean enterableForFall(GridPos cell, UUID unitId) {
        return enterableCell(cell) && !reserved(cell) && !terrainFall.claimedByOther(cell, unitId);
    }

    /**
     * The forced fall's own trajectory packet.
     *
     * <p>It is built from the fall state, never from the paid-move fields: a member that has not moved
     * this turn has {@code motionTicks == 0}, which {@code PlayerStepPacket} refuses outright, and the fall
     * is a drop with its own per-cell duration. Start cell, single entered cell and duration all come from
     * the same numbers the server samples, so the client animates exactly the server's trajectory.</p>
     */
    private void sendFallMotion(PlayerMember member, GridPos from, GridPos to, int ticks) {
        if (member == null || from == null || to == null) return;
        ServerPlayer player = member.entity;
        com.tactical.neoforge.network.ServerPackets.sendUncheckedType(player,
                new PlayerStepPacket(from, List.of(to), Math.max(1, Math.min(200, ticks)), player.getYRot(), true));
    }

    /**
     * Sweep this tick's slice of the fall's real trajectory.
     *
     * <p>The integer plan is not the whole truth: a block or another combatant can enter the segment a
     * body is already moving through, and a cell-by-cell plan would keep setting the position straight
     * through it. This is the same collision sweep - real bounding boxes, living entities excluded except
     * the mover - that the client's drop animation mirrors, so the checked curve and the drawn curve are
     * one curve.</p>
     */
    private boolean clearFallSlice(TerrainFall.Unit unit, LivingEntity body, double from, double to) {
        if (unit.stepFrom() == null || unit.stepTo() == null) return true;
        return DropClearance.clearTrajectorySegment(level, body, unit.stepFrom(), unit.stepTo(), from, to, true);
    }

    /** How far through the current one-cell descent that tick count is, clamped to the segment. */
    private static double fallFraction(TerrainFall.Unit unit, int progress) {
        int motion = Math.max(1, unit.motionTicks());
        return Math.min(1.0D, progress / (double) motion);
    }

    /**
     * Cancel what the owning client is still interpolating for this member.
     *
     * <p>Used when the segment it was told to animate stops being legal: the client must not keep flying
     * on to a target the server has already refused.</p>
     */
    private void cancelFallMotion(PlayerMember member) {
        if (member == null) return;
        ServerPlayer player = member.entity;
        GridPos cell = member.state.cell();
        if (cell == null) return;
        com.tactical.neoforge.network.ServerPackets.sendUncheckedType(player,
                new PlayerStepPacket(cell, List.of(), Math.max(1, Math.min(200, stepTicks)), player.getYRot(), false));
    }

    private static GridPos below(GridPos cell) {
        return new GridPos(cell.x(), cell.y() - 1, cell.z());
    }

    /** Two ticks per cell keeps a zone-deep fall inside the deadline while the descent stays visible. */
    private int fallStepTicks() {
        return Math.max(2, stepTicks - 1);
    }

    private static double attribute(LivingEntity entity,
                                    net.minecraft.core.Holder<net.minecraft.world.entity.ai.attributes.Attribute> attribute) {
        var instance = entity.getAttribute(attribute);
        return instance == null ? (attribute == Attributes.MOVEMENT_SPEED ? 0.1D : 1.0D) : instance.getValue();
    }

    private void reject(Component message) {
        journal.record("reject",message);
    }

    private void message(Component text) { journal.record("info",text); }

    public BattleJournal journal() { return journal; }
    public BattleZone zone() { return zone; }

    /**
     * Read-only fixture view of one roster unit's authoritative state.
     *
     * <p>No setter and no mutation: a fixture may observe what the encounter really decided (its cell, its AP,
     * its surface node, whether a trajectory is still advancing) instead of inferring it from a client mirror.</p>
     */
    record EnemyView(GridPos cell, int ap, int maxAp, int moveCost, int paidActions,
                     SpiderSurface.Node node, boolean moving, boolean alive, Vec3 feet,
                     boolean leaping, int leapFrames, boolean leapPaid, int leapsUsed,
                     GridPos leapLanding, SlimeGround.Node slime, boolean hopping,
                     int hopEdges, int hopIndex, boolean hopEdgeStarted, int hopPrice,
                     GuardianMovement.Node guardian, boolean swimming, int swimEdges, int swimIndex,
                     boolean swimEdgeStarted, int swimPrice) { }

    /**
     * Fixture-only: set one enemy's own AP, so a deterministic case can prove a transaction whose pool changes
     * between the commit and the first real displacement, or hand a unit exactly the pool a case needs.
     *
     * <p>This is a setter, not a readback: it writes the authoritative pool of that unit (clamped into its own
     * cap) and changes nothing unless a fixture calls it. The readback of the same value is
     * {@link EnemyView#ap()}; {@link #fixtureEnemyPool(UUID, int)} is the same write with a "was that unit there"
     * answer, kept because two fixtures ask by different names.</p>
     */
    void fixtureEnemyAp(UUID id, int ap) {
        fixtureEnemyPool(id, ap);
    }

    /**
     * Fixture-only: change one enemy's frozen per-edge move price after its route was committed.
     *
     * <p>Needed to prove that a refund settles at the price frozen at the commit instead of a price that changed
     * afterwards; it writes the same field a property refresh would, and nothing happens unless a fixture asks.
     * </p>
     */
    boolean fixtureEnemyMoveCost(UUID id, int moveCost) {
        EnemyState state = id == null ? null : enemies.get(id);
        if (state == null) return false;
        state.moveCost = Math.max(1, moveCost);
        return true;
    }

    /** Fixture-only: whether the shared fall really owns that unit right now. */
    boolean fixtureFalling(UUID id) {
        return id != null && terrainFall.unit(id) != null;
    }

    /**
     * Fixture-only: adopt one displacement through the same validated handoff every real push uses.
     *
     * <p>Only the vector comes from the fixture. The swept proof, the clipping to the last real point, the
     * authoritative cell, the precise client frame and the fall hand-back are the production path - this entry
     * adds no second mover. It exists so a headless server fixture can prove the hand-back deterministically,
     * while the real client leg proves the same hand-back for a vector vanilla itself wrote.</p>
     */
    boolean fixtureAdoptPush(LivingEntity body, Vec3 displacement) {
        return body != null && motion.applyImpulse(body, body instanceof ServerPlayer, displacement, null);
    }

    /** Fixture-only readback: the bounded descent one tick of this family's fall may take. */
    double fixtureSubCellDescent() {
        return subCellDescent();
    }

    /**
     * Fixture-only: whether this roster guardian could really fire its own native beam from where it holds.
     *
     * <p>The answer is the production one - the same real eye, the same native line of sight, the same distance
     * gate - so a fixture can prove the near-gate difference between the two exact types without inventing a
     * second geometry.</p>
     */
    boolean fixtureGuardianFires(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        if (state == null || state.guardian == null) return false;
        return guardianFiresFrom(state, state.guardian);
    }

    /**
     * Fixture-only: how many own turns this roster entry has really had.
     *
     * <p>The shared turn queue is an ATB charge order, so a fixture cannot assume that handing the player's turn
     * over makes the unit under test act next. This counter is the authoritative answer to "has its own turn
     * happened yet", and it only ever advances at that unit's own turn start.</p>
     */
    /**
     * Read-only fixture view of how many real flights this encounter is still tracking.
     *
     * <p>Used by the dedicated-server fixtures to separate "the shot is still in the air" from "the shot already
     * resolved" without asserting on a private field. It changes nothing and prices nothing.</p>
     */
    int fixturePendingFlights() {
        return projectiles.pendingCount();
    }

    int fixtureOwnTurns(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        return state == null ? -1 : state.ownTurns;
    }

    /**
     * Read-only fixture view of the one native jump this unit really holds right now.
     *
     * <p>A proof about "one real body across the first swept leg, before the first physical frame" has to read the
     * arc that is really pending - its exact first leg, its epoch, its price and whether it already left the
     * ground - instead of re-solving or guessing one. Nothing is written and nothing is decided.</p>
     */
    @javax.annotation.Nullable
    BreezeController.JumpView fixtureJump(UUID id) {
        return id == null ? null : breezes.fixtureJumpView(id);
    }

    /** Fixture-only: the cells of the water route this body is really swimming, or an empty list. */
    List<GridPos> fixtureSwimRoute(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        if (state == null || state.swim == null) return List.of();
        List<GridPos> cells = new ArrayList<>(state.swim.route.size());
        for (GuardianMovement.Node node : state.swim.route) cells.add(node.cell());
        return List.copyOf(cells);
    }

    /** Fixture-only: the water node this roster guardian really holds, or null. */
    GuardianMovement.Node fixtureGuardianHere(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        return state == null ? null : state.guardian;
    }

    /** Fixture-only: whether this roster guardian is really charging its own native beam right now. */
    boolean fixtureGuardianBeamBusy(UUID id) {
        return guardianBeam != null && id != null && guardianBeam.actorId().equals(id);
    }

    /** Fixture-only: the frozen price of that guardian's running beam, or 0 when it is not beaming. */
    int fixtureGuardianBeamPrice(UUID id) {
        return guardianBeam != null && id != null && guardianBeam.actorId().equals(id) ? guardianBeam.price() : 0;
    }

    /** Fixture-only: that body's own native charge length, read from vanilla's {@code getAttackDuration()}. */
    int fixtureGuardianCharge(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        return state != null && state.mob instanceof net.minecraft.world.entity.monster.Guardian guardian
                ? guardian.getAttackDuration() : -1;
    }

    /** Fixture-only: put one enemy on a given paid-action count, so a surcharge can be proved in a real session. */
    boolean fixtureEnemyPaid(UUID id, int paid) {
        EnemyState state = id == null ? null : enemies.get(id);
        if (state == null) return false;
        state.paidActions = Math.max(0, paid);
        return true;
    }

    /** Fixture-only: the quote this actor would be charged for one beam now, surcharge included. */
    int fixtureGuardianBeamCost(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        return state == null ? 0 : guardianBeamCost(state);
    }

    /**
     * Fixture-only: whether this body really has the native attack goal the mod captured, still installed in its own
     * goal selector.
     *
     * <p>Asked of the entity, not of this encounter's field: the object has to be in that body's selector as the very
     * same instance, which is what makes "we drive the goal vanilla installed" provable instead of asserted.</p>
     */
    boolean fixtureGuardianGoalInstalled(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        if (state == null || !(state.mob instanceof net.minecraft.world.entity.monster.Guardian guardian)) return false;
        return NativeBeamBridge.installedGoal(guardian) != null;
    }

    /** Fixture-only: vanilla's own synched attack-target bit, as the client's beam drawing reads it. */
    boolean fixtureGuardianSyncedTarget(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        return state != null && state.mob instanceof net.minecraft.world.entity.monster.Guardian guardian
                && guardian.hasActiveAttackTarget();
    }

    /** Fixture-only: the id the native beam presentation would draw to, or 0 when nothing is pointed at. */
    int fixtureGuardianSyncedTargetId(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        if (state == null || !(state.mob instanceof net.minecraft.world.entity.monster.Guardian guardian)) return -1;
        if (!guardian.hasActiveAttackTarget()) return 0;
        LivingEntity target = guardian.getActiveAttackTarget();
        return target == null ? -1 : target.getId();
    }

    /** Fixture-only: vanilla's own swimming bit, which the spikes and the tail animation answer to. */
    boolean fixtureGuardianMoving(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        return state != null && state.mob instanceof net.minecraft.world.entity.monster.Guardian guardian
                && guardian.isMoving();
    }

    /** Fixture-only: how many native beam stops really threw after a committed charge. */
    int fixtureGuardianBeamStopFailures() {
        return guardianBeamStopFailures;
    }

    /** Fixture-only: how many native beams this encounter has settled, for the once-only check. */
    int fixtureGuardianBeamSettlements() {
        return guardianBeamSettlements;
    }

    /** Fixture-only: how often vanilla's own spike decision was asked for this encounter's body. */
    int fixtureGuardianThornsAsked() {
        return thornsAsked;
    }

    /** Fixture-only: how many of those answers really let the native spike run. */
    int fixtureGuardianThornsAllowed() {
        return thornsAllowed;
    }

    /** Fixture-only: set one enemy's pool and report whether that exact unit was there to set it. */
    boolean fixtureEnemyPool(UUID id, int ap) {
        EnemyState state = id == null ? null : enemies.get(id);
        if (state == null) return false;
        state.ap = Math.max(0, Math.min(state.maxAp, ap));
        return true;
    }

    /**
     * Fixture-only: open a native-split wait for this body without a native removal.
     *
     * <p>The one thing a server fixture cannot produce is a split that is never confirmed (an unloaded chunk or
     * a third-party caller holding a dead body back). This opens the same wait the death scan opens, so the
     * abnormal cutoff can be observed over real ticks; the release, the barrier and the end reason are the
     * production ones.</p>
     */
    boolean fixtureSplitWait(Mob parent, BattleSide side) {
        if (parent == null) return false;
        return splits.capture(parent, side, parent.isNoAi(), parent.isPersistenceRequired()) != null;
    }

    /** Fixture-only: how many native splits this encounter is still owed. */
    int fixtureSplitPending() {
        return splits.pendingCount();
    }

    /** Fixture-only: how many children a native split really produced for this encounter. */
    int fixtureSplitBorn() {
        return splits.bornTotal();
    }

    /** Fixture-only: how many of those were admitted by this encounter exactly once. */
    int fixtureSplitAdmitted() {
        return splits.admittedTotal();
    }

    /** Fixture-only: how many split waits ended at the abnormal cutoff. */
    int fixtureSplitAnomalies() {
        return splits.anomalies();
    }

    /** Fixture-only: the exact parents this encounter is waiting on. */
    List<UUID> fixtureSplitWaiting() {
        return splits.waitingParents();
    }

    /** Fixture-only: whether this child is held out because its split could not be taken. */
    boolean fixtureHoldsSplitChild(Mob mob) {
        return isolation.holdsSplitChild(mob);
    }

    /** Fixture-only: the faction of one roster entry, so a child's inherited side can be read. */
    BattleSide fixtureSide(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        return state == null ? null : state.side;
    }

    /** Fixture-only: the coded reason this encounter ended with, or null. */
    BattleText.End fixtureEndCode() {
        return endCode;
    }

    /** Fixture-only: whether a victory is waiting for the fall and split barriers to clear. */
    boolean fixtureVictoryDeferred() {
        return victoryDeferred;
    }

    /** Fixture-only: the forced-fall barrier on its own, so the two barriers can be told apart. */
    boolean fixtureFallBusy() {
        return terrainFall.busy();
    }

    /** Fixture-only: the owed-split barrier on its own. */
    boolean fixtureSplitBusy() {
        return splits.pending();
    }

    /** Fixture-only: the live session id, so a fixture can build a real intent stamp. */
    UUID fixtureSessionId() {
        return session.sessionId();
    }

    /** Fixture-only: the AI flag this roster entry captured before the encounter borrowed one. */
    Boolean fixtureOriginalNoAi(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        return state == null ? null : state.originalNoAi;
    }

    /** Fixture-only: the persistence flag this roster entry captured, which no borrowed value may become. */
    Boolean fixtureOriginalPersistence(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        return state == null ? null : state.originalPersistenceRequired;
    }

    /** Fixture-only: how many paid actions this member has made this turn. */
    int fixtureMemberPaid(ServerPlayer player) {
        PlayerParticipant state = memberState(player);
        return state == null ? -1 : state.paidActions();
    }

    /** Fixture-only: the live pool of this member, read back for the same action that just spent it. */
    int fixtureMemberAp(ServerPlayer player) {
        PlayerParticipant state = memberState(player);
        return state == null ? -1 : state.ap();
    }

    EnemyView fixtureEnemy(UUID id) {
        EnemyState state = id == null ? null : enemies.get(id);
        if (state == null || state.mob == null) return null;
        SpiderLeap.Proposal proposal = state.leap != null ? state.leap.proposal : state.leapProposal;
        HopRun hop = state.hop;
        return new EnemyView(state.cell, state.ap, state.maxAp, state.moveCost, state.paidActions,
                state.spider == null ? null : state.spider.node(), enemyMoving,
                state.mob.isAlive() && !state.mob.isRemoved(), state.mob.position(),
                state.leap != null, state.leap == null ? 0 : state.leap.frames,
                state.leap != null && state.leap.paid, state.spiderLeapsUsed,
                proposal == null ? null : proposal.landing().cell(), state.slime, hop != null,
                hop == null ? 0 : hop.route.size(), hop == null ? 0 : hop.index,
                hop != null && hop.edgeStarted, hop == null ? 0 : hop.cost,
                state.guardian, state.swim != null,
                state.swim == null ? 0 : state.swim.route.size(), state.swim == null ? 0 : state.swim.index,
                state.swim != null && state.swim.edgeStarted, state.swim == null ? 0 : state.swim.cost);
    }

    /**
     * One hop route in flight: the nodes it may still walk, the edge it is animating and what it already spent.
     *
     * <p>The price of the whole route was frozen and paid when it was committed, so a stop only has to give back
     * the edges the body never started - never a price re-read from a changed {@code moveCost}.</p>
     */
    private static final class HopRun {
        final List<SlimeGround.Node> route;
        final int cost;
        final long epoch;
        int index;
        SlimeMotion.Leg edge;
        SlimeGround.Node to;
        int frames;
        boolean edgeStarted;

        HopRun(List<SlimeGround.Node> route, int cost, long epoch) {
            this.route = route;
            this.cost = cost;
            this.epoch = epoch;
        }
    }

    /**
     * One water route in flight: the nodes it may still swim, the edge it is animating and what it already spent.
     *
     * <p>The price of the whole route was frozen and paid when it was committed, so a stop only has to give back
     * the edges the body never started - never a price re-read from a changed {@code moveCost} - and an edge the
     * body really began moving on stays paid.</p>
     */
    private static final class SwimRun {
        final List<GuardianMovement.Node> route;
        final int cost;
        final long epoch;
        int index;
        GuardianMovement.Node to;
        int frames;
        boolean edgeStarted;

        SwimRun(List<GuardianMovement.Node> route, int cost, long epoch) {
            this.route = route;
            this.cost = cost;
            this.epoch = epoch;
        }
    }

    /**
     * One short leap really in flight: the proposal being walked, where it started, its frozen price and how
     * many of its fixed frames have already happened.
     *
     * <p>The price is frozen when the leap is committed, exactly like every other action, and it is only taken
     * out of the pool once the body has really left the floor - so a leap the world refuses at its first frame
     * costs nothing and leaves no success behind.</p>
     */
    private static final class LeapRun {
        final SpiderLeap.Proposal proposal;
        final Vec3 start;
        final int cost;
        final long epoch;
        int frames;
        boolean paid;

        LeapRun(SpiderLeap.Proposal proposal, Vec3 start, int cost, long epoch) {
            this.proposal = proposal;
            this.start = start;
            this.cost = cost;
            this.epoch = epoch;
        }

        int ticks() { return proposal.ticks(); }

        Vec3 point(int frame) { return proposal.point(start, frame); }
    }

    public com.tactical.neoforge.network.CreeperTelegraphPacket creeperSnapshot() { return ai.snapshot(); }
    private static GridPos cellOf(Entity entity) { return new GridPos(entity.getBlockX(),entity.getBlockY(),entity.getBlockZ()); }
    AABB zoneBounds() {
        var b=zone.bounds();return new AABB(b.minX(),b.minY(),b.minZ(),b.maxX()+1,b.maxY()+1,b.maxZ()+1);
    }

    public List<GridPos> reachableCells(ServerPlayer player) {
        PlayerMember member = member(player);
        if (member == null) return List.of();
        PlayerParticipant state = member.state;
        int maxSteps = state.moveCost() <= 0 ? 0 : state.ap() / state.moveCost();
        var cells=new java.util.LinkedHashSet<>(navigator.reachable(state.cell(),maxSteps,this::passable,
                (from,to)->DropClearance.canStep(level,member.entity,from,to,zone::contains)).keySet());
        if(maxSteps>0) for(var direction:com.tactical.core.grid.GridDirection.values()) {
            int x=state.cell().x()+direction.dx,z=state.cell().z()+direction.dz;
            for(int down=1;down<=intConfig(TacticalConfig.INSTANCE.maxDropHeight,8);down++) {
                GridPos cell=new GridPos(x,state.cell().y()-down,z);
                if(passable(cell)&&DropClearance.canDrop(level,member.entity,state.cell(),cell,
                        intConfig(TacticalConfig.INSTANCE.maxDropHeight,8),zone::contains)) { cells.add(cell); break; }
            }
        }
        return new ArrayList<>(cells);
    }

    public List<GridPos> reachableCells() {
        PlayerMember acting = actingMember();
        return acting == null ? List.of() : reachableCells(acting.entity);
    }

    public int pendingProjectiles() {
        return projectiles.pendingCount();
    }

    public int stateRevision() {
        return stateRevision;
    }

    public String phaseName() {
        return phase.name();
    }

    public int enemyCount() {
        return hostileCount();
    }

    /**
     * Authoritative resync for one encounter.
     *
     * <p>Used after an explicit transition (a confirmed join) so the client always receives a snapshot
     * <em>after</em> it was told which encounter it is entering. A client that had just left this same
     * encounter re-opens it on that authorization instead of treating the snapshot as stale.</p>
     */
    public void resendState() {
        if (finished) return;
        sendState();
    }

    public String firstEnemyId() {
        return enemies.values().stream().filter(state -> state.side == BattleSide.HOSTILE && state.mob.isAlive())
                .findFirst().map(state -> state.mob.getUUID().toString()).orElse(null);
    }

    public String debugEnemies() {
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<UUID, EnemyState> entry : enemies.entrySet()) {
            EnemyState state = entry.getValue();
            builder.append(state.mob.getDisplayName().getString())
                    .append("@").append(state.cell)
                    .append(" hp=").append(String.format("%.1f", state.mob.getHealth()))
                    .append("; ");
        }
        return builder.toString();
    }

    /**
     * Exit snapshot for one member.
     *
     * <p>It names this encounter, so a member who left here and already joined another encounter
     * with its own epoch is not wiped by this older clear.</p>
     */
    private BattleStatePacket inactiveState(PlayerMember member) {
        return new BattleStatePacket(false, BattlePhase.ENDED.ordinal(), 1, 0, 0, 0,
                0, 0, 0, new int[0], Component.empty(), List.of(), 0, Component.empty(), 0, 0,
                center.x(), center.y(), center.z(), zoneRadius, false, -1, new int[0], new int[0], 0, false,
                new int[0], 0, 0, 0, 0, 0, 0, false, session.sessionId(), 0L, 0L, 0L);
    }

    private String nameOf(String id) {
        if (id == null) {
            return "";
        }
        UUID uuid = UUID.fromString(id);
        PlayerMember member = members.get(uuid);
        if (member != null) return member.name();
        EnemyState state = enemies.get(uuid);
        return state == null ? "?" : state.mob.getDisplayName().getString();
    }

    /**
     * The same actor identity as {@link #nameOf}, but as the structure the client will read.
     *
     * <p>A player's profile name is the text somebody chose, so it stays a literal. A mob keeps its native
     * name component - its registry key when nobody renamed it, its own component (including nested
     * structure) when somebody did - so nothing is resolved here and a client that never had the entity in
     * tracking range still shows a readable name.</p>
     */
    private Component nameComponent(String id) {
        if (id == null) {
            return Component.empty();
        }
        UUID uuid;
        try {
            uuid = UUID.fromString(id);
        } catch (IllegalArgumentException invalid) {
            return Component.empty();
        }
        PlayerMember member = members.get(uuid);
        if (member != null) return BattleText.name(member.name());
        EnemyState state = enemies.get(uuid);
        return state == null ? Component.literal("?") : BattleText.entityName(state.mob);
    }

    private int entityIdOf(UUID uuid) {
        PlayerMember member = members.get(uuid);
        if (member != null) return member.entity.getId();
        EnemyState state = enemies.get(uuid);
        return state == null ? -1 : state.mob.getId();
    }

    /** The parts of a snapshot every member shares; the per-member parts are added per recipient. */
    private record SharedSnapshot(List<Component> order, int[] gauges, int[] turnEntityIds, Component actorName,
                                  int actorEntityId, int[] participants, int[] entityLevels, boolean anyMoving,
                                  UUID sessionId, long epoch) {
    }

    private SharedSnapshot sharedSnapshot() {
        List<Component> order = new ArrayList<>();
        int[] gauges = new int[queue.order().size()];
        int[] turnEntityIds = new int[queue.order().size()];
        int gaugeIndex = 0;
        for (String id : queue.order()) {
            UUID uuid = UUID.fromString(id);
            order.add(nameComponent(id));
            turnEntityIds[gaugeIndex] = entityIdOf(uuid);
            gauges[gaugeIndex++] = (int) Math.round(queue.gaugeOf(id) * 100.0D);
        }
        String actorId = queue.current();
        Component actorName = actorId == null ? Component.empty() : nameComponent(actorId);
        UUID actorUuid = queue.current() == null ? null : UUID.fromString(queue.current());
        int actorEntityId = actorUuid == null ? -1 : entityIdOf(actorUuid);

        int[] participants = new int[(members.size() + enemies.size()) * 3];
        int participantIndex = 0;
        for (PlayerMember member : members.values()) {
            participants[participantIndex++] = member.entity.getId();
            participants[participantIndex++] = (int) Math.ceil(member.entity.getHealth());
            participants[participantIndex++] = (int) Math.ceil(member.entity.getMaxHealth());
        }
        for (EnemyState state : enemies.values()) {
            participants[participantIndex++] = state.mob.getId();
            participants[participantIndex++] = (int) Math.ceil(state.mob.getHealth());
            participants[participantIndex++] = (int) Math.ceil(state.mob.getMaxHealth());
        }
        return new SharedSnapshot(order, gauges, turnEntityIds, actorName, actorEntityId, participants,
                levelTable(), anyPlayerMoving() || enemyMoving || rangedBusy() || terrainFall.busy(),
                session.sessionId(), session.turnEpoch());
    }

    /**
     * The level projection of this snapshot, built once for everybody.
     *
     * <p>Two independent sources, and each one is only ever asked for its own kind of entity: a player's
     * number is Tactical's own character level, read read-only from that player's stored profile; a
     * creature's number comes from the optional Advanced-Leveling API. A player is therefore never answered
     * by that mod - not even when it is installed and the player happens to carry one of its stored levels -
     * and no vanilla experience level is ever substituted for either. The rule set is read once here rather
     * than once per row.</p>
     *
     * <p>Nothing is written, initialised, spent or refreshed: this is a display read on the snapshot path, so
     * a missing or unusable profile becomes the explicit unknown value and a missing creature level simply
     * produces no row.</p>
     */
    private int[] levelTable() {
        com.tactical.core.progression.ProgressionRules rules =
                com.tactical.neoforge.progression.ProgressionSettings.rules();
        BattleLevelTable levels = new BattleLevelTable();
        for (PlayerMember member : members.values()) {
            levels.player(member.entity.getId(), playerDisplayLevel(member.entity, rules));
        }
        for (EnemyState state : enemies.values()) {
            levels.creature(state.mob.getId(),
                    com.tactical.neoforge.compat.AdvancedLevelingBridge.displayLevel(state.mob));
        }
        return levels.build();
    }

    /**
     * One player's own character level, or {@link BattleLevelTable#UNKNOWN}.
     *
     * <p>{@code peek} is the read-only profile accessor: it creates nothing, advances no revision and spends
     * nothing. A profile that is absent, unreadable or not a real level is unknown, never a level 1 the
     * server made up, and no failure of this read may fail the snapshot that carries it.</p>
     */
    private static int playerDisplayLevel(ServerPlayer player, com.tactical.core.progression.ProgressionRules rules) {
        if (player == null) return BattleLevelTable.UNKNOWN;
        try {
            com.tactical.neoforge.progression.ProgressionStore.Loaded loaded =
                    com.tactical.neoforge.progression.ProgressionStore.peek(player, rules);
            if (!loaded.usable()) return BattleLevelTable.UNKNOWN;
            int level = loaded.profile().level();
            return level > 0 ? level : BattleLevelTable.UNKNOWN;
        } catch (RuntimeException unreadable) {
            return BattleLevelTable.UNKNOWN;
        }
    }

    private void sendState() {
        if (finished) return;
        ai.sendSnapshot();
        stateRevision++;
        if (recipients().isEmpty()) return;
        SharedSnapshot shared = sharedSnapshot();
        for (PlayerMember member : List.copyOf(members.values())) sendStateTo(member, shared);
    }

    /**
     * Publish the complete snapshot to exactly one member.
     *
     * <p>Used for the member whose membership transition must be followed by its own snapshot, without
     * touching anybody else's state or revision.</p>
     */
    void sendStateTo(ServerPlayer player) {
        if (finished || player == null) return;
        PlayerMember member = members.get(player.getUUID());
        if (member == null || member.entity != player) return;
        sendStateTo(member, sharedSnapshot());
    }

    private void sendStateTo(PlayerMember member, SharedSnapshot shared) {
        ServerPlayer player = member.entity;
        boolean deliver = com.tactical.neoforge.network.ServerPackets.canReceive(player);
        // Unchanged fast path, except while a fixture observes publications: then the attempt is
        // recorded even for a connection that cannot carry it.
        if (!deliver && !com.tactical.neoforge.network.ServerPackets.isCapturing()) return;
        PlayerParticipant state = member.state;
        member.lastSyncedWeapon = player.getMainHandItem().copy();
        // The command projection is per recipient: only the controller of the acting companion gets one, and
        // nobody else is ever told which companion they could order.
        EnemyState commandState = actingCompanion();
        boolean commandsCompanion = commandState != null && member.id().equals(commandState.companionOwner);
        // Own resources, own reachable set, own equipment and own quote counters. While commanding, the one
        // reachable set on the wire is the companion's - never a second array.
        List<GridPos> reachable = commandsCompanion ? companionReachable(commandState.mob) : reachableCells(player);
        int[] flattened = new int[reachable.size() * 3];
        int index = 0;
        for (GridPos cell : reachable) {
            flattened[index++] = cell.x();
            flattened[index++] = cell.y();
            flattened[index++] = cell.z();
        }
        int kind = weaponKind(player);
        // The held item travels as its own name component; an empty hand is a key, not a frozen word.
        Component weapon = BattleText.itemName(player.getMainHandItem());
        GridPos ownCell = state.cell();
        BattleStatePacket packet = new BattleStatePacket(
                true, phase.ordinal(), queue.turnCount(), state.ap(), state.maxAp(), state.moveCost(),
                ownCell.x(), ownCell.y(), ownCell.z(), flattened, shared.actorName(), shared.order(),
                queue.turnCount(), weapon, kind, kind == 0 ? 0 : weaponRangeForDisplay(kind),
                center.x(), center.y(), center.z(), zoneRadius,
                state.moving() || shared.anyMoving(), shared.actorEntityId(), shared.participants(),
                shared.gauges(), actionCount, state.defending(), shared.turnEntityIds(),
                currentAttackCost(player), currentItemCost(member), currentPlaceCost(member),
                currentBreakCost(member), TacticalAttributes.apRecovery(player), state.paidActions(),
                terrainFall.busy(), shared.sessionId(), shared.epoch(),
                // Stamped by ServerPackets for this recipient at delivery time.
                0L, 0L,
                commandsCompanion ? commandProjection(commandState) : BattleStatePacket.Command.NONE,
                // The same public table for every recipient: nobody learns anybody's profile, points or
                // revision from it - only the integer level the roster shows.
                shared.entityLevels());
        // Through the single publication choke point, so this recipient's membership generation is
        // stamped at this very moment and a fixture sees exactly what was attempted.
        com.tactical.neoforge.network.ServerPackets.sendUncheckedType(player, packet);
    }

    /** The bounded command projection of one companion: its own numbers, never its controller's. */
    private BattleStatePacket.Command commandProjection(EnemyState state) {
        Mob mob = state.mob;
        ItemStack held = mob.getMainHandItem();
        // All hand-commanded companion attacks are melee in this release; a held bow is not a ranged order.
        int kind = 0;
        Component weapon = held.isEmpty()
                ? BattleText.translatable(BattleText.KEY_NATURAL_WEAPON)
                : BattleText.itemName(held);
        int abilities = state.companionAdapter == null ? 0 : state.companionAdapter.abilities(mob);
        return new BattleStatePacket.Command(true, mob.getUUID(), mob.getId(), BattleText.name(mob),
                (int) Math.ceil(mob.getHealth()), (int) Math.ceil(mob.getMaxHealth()),
                state.ap, state.maxAp, state.moveCost, mobMeleeCost(state),
                TacticalAttributes.apRecovery(mob), state.paidActions, state.defending,
                enemyMoving && mob.getUUID().toString().equals(queue.current()),
                kind, kind == 0 ? 1 : weaponRangeForDisplay(kind), weapon, abilities,
                state.cell.x(), state.cell.y(), state.cell.z());
    }

    /**
     * Publish the authoritative entry of one player.
     *
     * <p>The order is the contract: the membership transition (carried by the full snapshot) comes
     * first, then the complete journal history and the complete warning snapshot for that member.
     * Nothing here is allowed to fail the join: a failed publication is corrected by a newer exit
     * generation instead of silently rolling back a membership the server already committed.</p>
     */
    private void publishActivation(ServerPlayer player, Component journalLine) {
        com.tactical.neoforge.battle.multi.MembershipGenerations.activate(player, sessionId());
        com.tactical.neoforge.battle.AttackRangeService.forget(player);
        // The transition and the member's own full snapshot.
        sendStateTo(player);
        try {
            publishBootstrap(player, journalLine);
        } catch (RuntimeException failure) {
            // The membership and the roster are both committed and already public. Withdrawing the
            // membership while keeping the roster (or the reverse) would split server and client for
            // good, so this transaction only ever repairs: the authoritative snapshot is republished at
            // the same generation and the failed parts are attempted once more.
            Tactical.LOGGER.error("[Tactical] bootstrap publication failed for {}; resyncing the committed "
                    + "membership instead of withdrawing it", player.getUUID(), failure);
            try {
                sendStateTo(player);
                publishBootstrap(player, journalLine);
            } catch (RuntimeException retry) {
                // Still consistent: the roster and the membership stay authoritative, and the missing
                // parts are registered as a debt that the server tick retries with a bounded backoff.
                // Nothing is withdrawn and nothing is claimed to have healed.
                Tactical.LOGGER.error("[Tactical] bootstrap resync failed for {}; registering a bounded retry",
                        player.getUUID(), retry);
                com.tactical.neoforge.battle.multi.PendingBootstraps.schedule(player, sessionId(),
                        com.tactical.neoforge.battle.multi.MembershipGenerations.generationOf(player),
                        level.getServer().getTickCount());
            }
        }
    }

    /** The parts of an entry that follow the transition: journal history, warnings, skills. */
    private void publishBootstrap(ServerPlayer player, Component journalLine) {
        // The journal is the part that carries the entry itself, so it goes first; what can fail here
        // is the rest, and that is exactly what the bounded retry owes afterwards.
        if (journalLine != null) journal.record("battle", journalLine);
        else journal.sendFullTo(player);
        fault(FaultPoint.BOOTSTRAP);
        com.tactical.neoforge.network.ServerPackets.sendUncheckedType(player, ai.snapshot());
        com.tactical.neoforge.network.SkillNetwork.forceSync(this, player);
    }

    /**
     * Republish the complete entry for one member whose bootstrap was lost.
     *
     * <p>Used by the bounded retry only. It is the same content the entry publishes: the authoritative
     * snapshot, the full journal history, the full warning snapshot and the skills. It never changes
     * membership, so a failure here can only be retried again.</p>
     */
    public void retryBootstrap(ServerPlayer player) {
        if (finished || player == null) return;
        PlayerMember member = members.get(player.getUUID());
        if (member == null || member.entity != player) return;
        sendStateTo(player);
        // Same publication routine as the entry itself, so a retry fails and recovers exactly where the
        // original attempt did instead of in a separate, differently ordered path.
        publishBootstrap(player, null);
    }

    /** Publish an exit: the membership ends, and the client stops showing this encounter. */
    private void publishExit(PlayerMember member) {
        if (member == null) return;
        // A membership that ends can no longer receive its owed bootstrap.
        com.tactical.neoforge.battle.multi.PendingBootstraps.forget(member.id());
        com.tactical.neoforge.battle.multi.MembershipGenerations.deactivate(member.entity, sessionId());
        com.tactical.neoforge.battle.AttackRangeService.forget(member.entity);
    }

    /** Higher-generation exit that corrects a membership which could not be bootstrapped. */
    private void compensateExit(ServerPlayer player) {
        if (player == null) return;
        try {
            com.tactical.neoforge.battle.multi.MembershipGenerations.deactivate(player, sessionId());
            com.tactical.neoforge.battle.AttackRangeService.forget(player);
            com.tactical.neoforge.network.ServerPackets.sendUncheckedType(player,
                    BattleStatePacket.inactive(session.sessionId()));
        } catch (RuntimeException ignored) {
            // A correction that cannot be delivered is still better than a stale membership.
        }
    }

    private int weaponRangeForDisplay(int kind) {
        return kind == 2 ? 24 : 16;
    }

    /**
     * One admitted unit of this encounter.
     *
     * <p>It is also the controller's own view of that unit ({@link ShulkerController.Unit}): the roster entry the
     * encounter already keeps is the single source of AP, cell and turn epoch, so a controller never holds a second
     * copy of them that could disagree with the authoritative one.</p>
     */
    private static final class EnemyState implements ShulkerController.Unit, BreezeController.Unit {
        final Mob mob;
        final BattleSide side;
        final boolean originalNoAi;
        /** Admission transaction snapshot: what this encounter must give back if it fails. */
        final boolean originalPersistenceRequired;
        final Vec3 originalPosition;
        final LivingEntity originalTarget;
        final float originalFallDistance;
        /** The blaze charge bit vanilla had at admission, kept only so a failed admission can give it back. */
        final boolean originalBlazeCharged;
        /** This family's native attack pose at admission, kept only so a failed admission can give it back. */
        GuardianNativePose.Snapshot originalGuardianPose;
        boolean skillUsed;
        GridPos cell;
        int ap;
        int maxAp;
        int paidActions;
        boolean hasTakenTurn;
        int moveCost;
        final int initiative;
        final boolean flying;
        /**
         * True for the one vanilla type that really swims: the drowned keeps water cells as cells, is pinned
         * where it really is instead of being snapped onto a floor, and steps with the 26-way water rule.
         * It is deliberately not {@link #flying}: a drowned in clear air is not a supported position.
         */
        final boolean amphibious;
        /**
         * The surface this exact unit really holds, for the two vanilla spider types only.
         *
         * <p>A spider keeps its node (cell, real feet, floor or wall side) instead of a bare cell, because a
         * cell alone cannot say whether the body is standing on a floor or holding a wall - and a stale "it was
         * on a wall" is exactly what would leave it hovering after the wall is gone.</p>
         */
        SpiderTraversal spider;
        /**
         * The real ground node this exact body holds, for the two vanilla slime types only.
         *
         * <p>A node carries the feet the body really has, because a body 2.08 blocks wide and tall cannot be
         * described by a cell alone - and a cell-only view would walk it through a hole its body cannot pass.</p>
         */
        SlimeGround.Node slime;
        /** The hop route this own turn is really flying, or null; it owns the turn until it lands or stops. */
        HopRun hop;
        /**
         * The one bounded route proposal of this own turn, cached with the turn and epoch it was resolved in.
         * A getter re-asks the live world about this same proposal instead of scanning again, so planning,
         * validation and the commit all name one immutable answer.
         */
        List<SlimeGround.Node> slimeRoute;
        boolean slimeRouteDone;
        long slimeRouteEpoch;
        int slimeRouteTurn;
        /**
         * The real water position this exact body holds, for the two vanilla guardian types only.
         *
         * <p>A guardian never stands on a floor: its position is a point under water whose feet are fractional and
         * whose real eye has to stay submerged, so a cell alone cannot describe it - and a cell-only view would
         * swim a 1.9975 block elder guardian through a tunnel only a 0.85 block body fits.</p>
         */
        GuardianMovement.Node guardian;
        /** The swim route this own turn is really travelling, or null; it owns the turn until it arrives or stops. */
        SwimRun swim;
        /**
         * The one bounded water route proposal of this own turn, cached with the turn and epoch it was resolved in.
         * A getter re-asks the live world about this same proposal instead of scanning again, so planning,
         * validation and the commit all name one immutable answer.
         */
        List<GuardianMovement.Node> guardianRoute;
        boolean guardianRouteDone;
        long guardianRouteEpoch;
        int guardianRouteTurn;
        /**
         * The one bounded short-leap proposal of this own turn, cached with the turn and epoch it was resolved
         * in. A getter re-asks the live world about this same proposal instead of scanning for another one, so
         * planning, validation and the commit all name one immutable landing.
         */
        SpiderLeap.Proposal leapProposal;
        boolean leapProposalDone;
        long leapProposalEpoch;
        int leapProposalTurn;
        /** How many short leaps really left the ground this own turn: never more than one. */
        int spiderLeapsUsed;
        /** The leap in flight, or null; it owns the turn and the busy flag until it lands or is stopped. */
        LeapRun leap;
        Vec3 airOffset;
        /**
         * Set only for a hand-commanded companion: the adapter that claimed it and the controller it answers
         * to right now. Automatic hostiles and the older automatic friendlies keep both fields null, which is
         * what preserves their untouched AI behaviour.
         */
        CompanionAdapter companionAdapter;
        UUID companionOwner;
        /** Kind-specific presentation state control changed and has to give back (the wolf's sitting pose). */
        Object companionPose;
        /** Guard raised by the shared defend order; cleared at this actor's next own turn. */
        boolean defending;
        /**
         * The opponent this own turn was planned against, plus how many times target loss has already been
         * replanned inside this same turn. Both reset when the actor's own turn begins.
         */
        UUID lockedTarget;
        int targetReplans;
        /**
         * How many own turns this actor has had, counted only at its own turn start.
         *
         * <p>The witch drink cooldown is expressed against this number instead of wall-clock ticks, so waiting
         * in real time, another unit acting or reopening a menu can never make a drink available again.</p>
         */
        int ownTurns;
        /** The turn epoch this body last launched a charge in: one charge per own turn. */
        long vexChargeEpoch;
        /** This witch's own shared drink cooldown; one instance per unit, never shared between witches. */
        WitchDrinkCooldown drink = new WitchDrinkCooldown(3);
        /** A drink this witch had already started when the encounter admitted her, still to be paid for. */
        com.tactical.neoforge.battle.ai.WitchBrew pendingDrink;
        /** The raw vanilla drink that was frozen at admission, kept to give back if it never gets paid for. */
        TacticalWitchAccess.WitchDrink witchDrink;
        /** True once this encounter really settled that carried-over drink, so it is never recreated. */
        boolean witchDrinkResolved;
        /**
         * Enderman transients. The handler is the routing seam the native mixins ask while this encounter holds
         * that unit; every other field is this encounter's own decision state and is dropped on release, so a
         * released or dead enderman is a plain vanilla enderman with no leftover quota.
         */
        EndermanLandingHandler endermanHandler;
        /** Own-turn relocation quota: one attempt per own turn, reset when that turn begins. */
        int endermanTeleportsLeft;
        /**
         * The one successful reaction of this cycle. Only a reaction that really moved the body spends it, so a
         * refused attempt (no price, no point, a vetoing event) stays free and a later real hit may still react.
         */
        boolean endermanReactionSuccess;
        /** The raw water/rain exposure this own turn started with, read from the entity itself. */
        boolean endermanExposed;
        /** A free relocation vanilla would have performed became a request for this unit's own turn. */
        boolean endermanPendingEscape;
        /** That request, handed to exactly one own turn's plan. */
        boolean endermanEscapeThisTurn;
        /** The bounded proposal scan of this own turn already ran; it never runs twice. */
        boolean endermanScanned;
        /** The single landing proposal this own turn plans, validates and commits against. */
        EndermanLanding.Landing endermanProposal;
        /** The one native relocation request in flight; the landing gate answers only inside it. */
        EndermanRequest endermanRequest;
        /** Depth guard: one hurt call owns one reaction, and a nested damage reuses that decision. */
        int endermanHurtDepth;
        /** Whether that hurt is the native projectile/potion branch, so its refused dodge is not an escape. */
        boolean endermanHurtBranch;

        EnemyState(Mob mob, GridPos cell, int ap, int maxAp, int moveCost, int initiative, BattleSide side,
                   boolean originalNoAi, boolean originalPersistenceRequired, Vec3 originalPosition,
                   LivingEntity originalTarget, float originalFallDistance, boolean originalBlazeCharged) {
            this.mob = mob;
            this.originalBlazeCharged = originalBlazeCharged;
            this.side = side;
            this.originalNoAi = originalNoAi;
            this.originalPersistenceRequired = originalPersistenceRequired;
            this.originalPosition = originalPosition;
            this.originalTarget = originalTarget;
            this.originalFallDistance = originalFallDistance;
            this.flying=AerialMovement.supports(mob);
            this.amphibious=AmphibiousMovement.supports(mob);
            this.airOffset=mob.position().subtract(new Vec3(cell.x()+.5,cell.y(),cell.z()+.5));
            this.cell = cell;
            this.ap = ap;
            this.maxAp = maxAp;
            this.moveCost = moveCost;
            this.initiative = initiative;
        }

        // --- the controller's view of this unit: the same fields, never a copy ---

        @Override public Mob mob() { return mob; }

        @Override public GridPos cell() { return cell; }

        @Override public void cell(GridPos next) { cell = next; }

        @Override public void airOffset(Vec3 offset) { airOffset = offset; }

        @Override public int ap() { return ap; }

        @Override public void ap(int value) { ap = value; }

        @Override public int paidActions() { return paidActions; }

        @Override public void paidActionsIncremented() { paidActions++; }

        @Override public int ownTurns() { return ownTurns; }

        @Override public BattleSide side() { return side; }
    }
}
