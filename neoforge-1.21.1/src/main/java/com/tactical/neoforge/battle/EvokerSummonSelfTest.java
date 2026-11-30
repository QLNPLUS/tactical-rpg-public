package com.tactical.neoforge.battle;

import com.mojang.authlib.GameProfile;
import com.tactical.neoforge.Tactical;
import com.tactical.neoforge.TacticalConfig;
import com.tactical.neoforge.network.BattleLogPacket;
import com.tactical.neoforge.battle.multi.BattleEligibility;
import com.tactical.neoforge.network.ServerPackets;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Evoker;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Disposable-world dedicated-server fixture for the evoker's native vex summon: {@code
 * -Dtactical.selftest=evoker_summon}.
 *
 * <p>Every scenario uses a real {@link Evoker}, a real encounter and the real native summon spell, then reads the
 * authoritative server result: three real children born at the points vanilla computed and registered as their own
 * roster units, one paid action for the whole batch, one child when only one seat is free, zero children and zero
 * charge when every join is refused, a batch that joined partially and then threw withdrawn as a whole, a locked
 * opponent that leaves during the charge ending the cast before the release, a committed batch that outlives its
 * caster, the real {@code LifeTicks} countdown and its native starvation damage, and the encounter's end removing
 * exactly the children it summoned while an unmarked vex keeps vanilla's own saving answer.</p>
 */
@EventBusSubscriber(modid = Tactical.MOD_ID)
public final class EvokerSummonSelfTest {

    private static boolean enabled;
    private static int ticks;
    private static int stage;
    private static ServerLevel level;
    private static BlockPos origin;
    private static ServerPlayer owner;
    private static ServerPlayer partner;
    private static Evoker evoker;
    private static ServerBattle battle;
    private static final List<BlockPos> placed = new ArrayList<>();
    private static final List<BlockPos> forced = new ArrayList<>();

    /** Fixture-only join control for the native children of this encounter's caster. */
    private static int joinAttempts;
    private static boolean cancelAllJoins;
    private static boolean throwOnSecondJoin;
    private static int thrownJoins;
    private static final List<Vex> joinedChildren = new ArrayList<>();

    /** Per-scenario observations. */
    private static int sceneTick;
    private static int capBefore;
    private static int zoneBefore;
    private static int encounterApBefore = -1;
    private static int lowestEncounterAp = Integer.MAX_VALUE;
    private static int ownerApBefore = -1;
    private static int partnerApBefore = -1;
    private static int lowestOwnerAp = Integer.MAX_VALUE;
    private static int lowestPartnerAp = Integer.MAX_VALUE;
    private static int queueBefore = -1;
    private static int hostilesBefore = -1;
    private static final List<UUID> rosterBefore = new ArrayList<>();
    private static Vex wildControl;
    private static Evoker wildEvoker;
    private static net.minecraft.world.entity.animal.IronGolem wildGolem;
    private static ServerPlayer wildTarget;
    private static final List<Vex> wildChildren = new ArrayList<>();
    private static boolean targetLeft;
    private static int queueAtLeave = -1;
    private static boolean evokerActed;
    private static long epochAtLeave = -1L;
    private static int fullBatchAttempts;
    private static LivingEntity leftPlayer;
    private static LivingEntity stayPlayer;
    private static int stayApBefore = -1;
    private static int limitedLifeBorn = -1;
    private static int limitedLifeBefore = -1;
    private static float childHealthBeforeLimit = -1.0F;

    private EvokerSummonSelfTest() { }

    @SubscribeEvent
    public static void onStarted(ServerStartedEvent event) {
        enabled = "evoker_summon".equals(System.getProperty("tactical.selftest"));
    }

    /** Real joins of this caster's children, plus the fixture-only refusals and the injected failure. */
    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void onJoin(EntityJoinLevelEvent event) {
        if (!enabled || level == null || event.getLevel() != level) return;
        if (!(event.getEntity() instanceof Vex vex)) return;
        if (evoker == null || vex.getOwner() != evoker) return;
        joinAttempts++;
        if (throwOnSecondJoin && joinAttempts >= 2 && thrownJoins == 0) {
            thrownJoins++;
            throw new IllegalStateException("fixture: the native summon threw after part of its batch joined");
        }
        if (cancelAllJoins) {
            event.setCanceled(true);
            return;
        }
        joinedChildren.add(vex);
    }

    /**
     * Make the native birth offsets decidable without touching vanilla's own computation.
     *
     * <p>The evoker's own {@link net.minecraft.util.RandomSource} is consumed by its ordinary mob update on every
     * tick, so a seed set once at the start of a turn drifts by however many ticks the turn takes. This handler reseeds
     * it on every tick while that exact caster still has one goal tick of warmup left, so the release tick starts
     * from one known state; the offsets are still produced by vanilla's own {@code nextInt(5)} calls.</p>
     */
    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void onReseed(ServerTickEvent.Post event) {
        if (!enabled || evoker == null || level == null || evoker.isRemoved()) return;
        if (EvokerSummonBridge.spellWarmup(evoker) != 1) return;
        evoker.getRandom().setSeed(1L);
    }

    @SubscribeEvent
    public static void onTick(ServerTickEvent.Post event) {
        if (!enabled) return;
        ticks++;
        try {
            require(ticks < 12_000, "evoker summon fixture completion deadline");
            switch (stage) {
                case 0 -> {
                    setup(event.getServer());
                    stage = 1;
                }
                case 1 -> {
                    // Nothing may be summoned during the player's own turn.
                    if (ticks < 100) return;
                    require(joinAttempts == 0, "an evoker never summons during the player's own turn");
                    fullBatchAttempts = 0;
                    beginSummon(4);
                    stage = 2;
                }
                case 2 -> {
                    if (awaitSummon("full batch")) return;
                    // The native offsets are vanilla's own random choice, and two of the five-by-five candidates can
                    // really name the same birth point - a candidate the encounter has to refuse, one by one, exactly
                    // as the rules say. This group needs a release in which all three candidates were distinct legal
                    // points, so a partial release is recorded and the scenario is started again, bounded.
                    int registered = markedChildren().size();
                    Tactical.LOGGER.info("[Tactical] evoker summon fixture full batch attempt {} registered {}",
                            fullBatchAttempts, registered);
                    if (registered == 3) {
                        checkFullBatch();
                        nextScenario();
                        beginSummon(2);
                        stage = 3;
                        break;
                    }
                    nextScenario();
                    if (fullBatchAttempts >= 6) {
                        throw new AssertionError("no release in six attempts placed three distinct children");
                    }
                    beginSummon(4);
                }
                case 3 -> {
                    if (awaitSummon("one free seat")) return;
                    checkOneSeat();
                    nextScenario();
                    cancelAllJoins = true;
                    beginSummon(4);
                    stage = 4;
                }
                case 4 -> {
                    if (awaitSummon("every join refused")) return;
                    checkEveryJoinRefused();
                    nextScenario();
                    throwOnSecondJoin = true;
                    beginSummon(4);
                    stage = 5;
                }
                case 5 -> {
                    if (awaitSummon("partial batch then throw")) return;
                    checkPartialThenThrow();
                    nextScenario();
                    beginSummon(4);
                    stage = 6;
                }
                case 6 -> {
                    // The locked opponent leaves through the ordinary exit only once the spell really charges.
                    if (!targetLeft) {
                        if (ticks - sceneTick > 200) {
                            throw new AssertionError("the summon never started charging" + diagnostics());
                        }
                        if (!battle.isActorTurn(evoker)) {
                            if (battle.isPlayerTurnNow()) battle.endPlayerTurn();
                            return;
                        }
                        if (!summonCharging()) return;
                        // The exact opponent that body is really charging against, read from the body itself: the
                        // native target is what the cast is bound to, not whichever member this fixture assumed.
                        LivingEntity locked = evoker.getTarget();
                        require(locked instanceof ServerPlayer, "the charging cast is aimed at a real member: "
                                + describe(locked) + diagnostics());
                        ServerPlayer leaver = (ServerPlayer) locked;
                        require(battle.participants().contains(leaver), "the locked opponent is this member");
                        LivingEntity stayer = leaver == owner ? partner : owner;
                        require(stayer != null && battle.participants().contains(stayer),
                                "another real member stays in the field");
                        leftPlayer = leaver;
                        stayPlayer = stayer;
                        stayApBefore = battle.actorAp(stayer);
                        queueAtLeave = battle.turnQueueSize();
                        // The one turn this cast was planned in: the hand-back is the first Post tick whose epoch
                        // already moved past it, which is decidable even when the same caster is scheduled again.
                        epochAtLeave = battle.turnEpoch();
                        require(battle.leave(leaver, "fixture: the locked opponent leaves mid charge"),
                                "the locked opponent really left the encounter through the ordinary exit");
                        require(!battle.finished(), "the encounter itself stays open for the waiting member");
                        targetLeft = true;
                        return;
                    }
                    // The abandoned cast publishes its own refusal row at the moment it gives up; the check runs on
                    // that same tick, before any later own turn of the caster could plan another summon.
                    // The hand-back is the first tick whose turn epoch has already moved past the one this cast was
                    // planned in, so it is decided even when the same caster is scheduled again right after.
                    if (battle != null && !battle.finished() && battle.turnEpoch() == epochAtLeave) {
                        if (ticks - sceneTick > 240) {
                            throw new AssertionError("the cast never gave up after its opponent left" + diagnostics());
                        }
                        return;
                    }
                    checkTargetLeaves();
                    nextScenario();
                    beginSummon(4);
                    stage = 7;
                }
                case 7 -> {
                    if (awaitSummon("committed batch")) return;
                    checkCommittedThenKillParent();
                    nextScenario();
                    beginSummon(4);
                    stage = 8;
                }
                case 8 -> {
                    if (awaitSummon("committed batch for the limited life")) return;
                    beginLimitedLife();
                    stage = 9;
                }
                case 9 -> {
                    if (ticks - sceneTick < 40) return;
                    checkLimitedLife();
                    nextScenario();
                    beginSummon(4);
                    stage = 10;
                }
                case 10 -> {
                    if (awaitSummon("committed batch for the encounter ends")) return;
                    checkEncounterEndClearsChildren();
                    beginWildControl();
                    stage = 11;
                }
                case 11 -> {
                    if (awaitWildSummon()) return;
                    checkWildControl();
                    reportAndFinish(event.getServer());
                }
                default -> { }
            }
        } catch (AssertionError failure) {
            enabled = false;
            Tactical.LOGGER.error("[Tactical] EVOKER SUMMON SELFTEST FAILED at stage {} tick {}: {}", stage, ticks,
                    failure.getMessage(), failure);
            finish(event.getServer());
        } catch (RuntimeException failure) {
            enabled = false;
            Tactical.LOGGER.error("[Tactical] EVOKER SUMMON SELFTEST ERROR at stage {} tick {}", stage, ticks, failure);
            finish(event.getServer());
        }
    }

    // ------------------------------------------------------------------
    // scenarios
    // ------------------------------------------------------------------

    /** Start one real encounter with a real evoker and a real hostile seat cap, and hand the turn to the evoker. */
    private static void beginSummon(int cap) {
        sceneTick = ticks;
        encounterApBefore = -1;
        lowestEncounterAp = Integer.MAX_VALUE;
        queueBefore = -1;
        rosterBefore.clear();
        joinAttempts = 0;
        thrownJoins = 0;
        joinedChildren.clear();
        TacticalConfig.INSTANCE.participantCap.set(cap);
        if (cap == 4) fullBatchAttempts++;
        evoker = (Evoker) spawn(EntityType.EVOKER, 8.5D, 3.5D);
        startBattle();
        encounterApBefore = battle.actorAp(evoker);
        lowestEncounterAp = encounterApBefore;
        queueBefore = battle.turnQueueSize();
        for (Entity participant : battle.participants()) rosterBefore.add(participant.getUUID());
        ownerApBefore = battle.actorAp(owner);
        lowestOwnerAp = ownerApBefore;
        partnerApBefore = partner != null ? battle.actorAp(partner) : -1;
        lowestPartnerAp = partnerApBefore;
        evokerActed = false;
        // The caster's own native movement attribute is raised so its charge rate sits just under the driving
        // member's: enough for it to take the turn right after, and never enough to overtake every other actor.
        evoker.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(1.6D);
        evokerActed = false;
        battle.endPlayerTurn();
    }

    /**
     * Wait for the evoker's own turn to end, bounded: the spell must either settle or be given up inside this window.
     *
     * @return true while the fixture is still waiting
     */
    private static boolean awaitSummon(String what) {
        if (evoker != null && battle != null && !battle.finished()) {
            lowestEncounterAp = Math.min(lowestEncounterAp, battle.actorAp(evoker));
        }
        if (battle != null && !battle.finished() && evoker != null && battle.isActorTurn(evoker)) {
            evokerActed = true;
            // While the caster really holds its own turn nothing may touch a waiting member's balance: the lowest
            // reading inside that window is the one the summon has to leave alone. A later own turn of the member
            // recovers its own AP and is not this cast's doing.
            lowestOwnerAp = Math.min(lowestOwnerAp, battle.actorAp(owner));
            if (partner != null) lowestPartnerAp = Math.min(lowestPartnerAp, battle.actorAp(partner));
        }
        if (battle != null && !battle.finished() && !evokerActed && battle.isPlayerTurnNow()) {
            // The ordinary endPlayerTurn path is how a real table hands the turn on, so waiting members are driven
            // through it until the caster really gets its own turn - and only until it did so once.
            battle.endPlayerTurn();
            return true;
        }
        if (ticks - sceneTick < 2) return true;
        if (battle == null || battle.finished()) return false;
        if (ticks - sceneTick > 240) {
            throw new AssertionError("the summon (" + what + ") neither settled nor came back in 240 ticks"
                    + diagnostics());
        }
        if (battle.isActorTurn(evoker)) return true;
        // Every wait ends only after the caster really had its own turn; before that a waiting member is driven
        // through the ordinary endPlayerTurn path above.
        return !evokerActed;
    }

    /** Group 1: three real children, one paid action, their own seats, and the turn handed back. */
    private static void checkFullBatch() {
        List<Vex> children = markedChildren();
        require(children.size() == 3, "three real children were registered, got " + children.size()
                + diagnostics());
        for (Vex child : children) {
            require(child.getOwner() == evoker, "each child is owned by that exact caster");
            require(child.isNoAi(), "each child is held under this encounter's own AI control");
            require(child.shouldBeSaved() == false, "a summoned child is never saved");
            require(rosterState(child), "each child has its own roster seat: " + child.getUUID());
            require(battle.actorAp(child) > 0, "each child starts with its own AP, got " + battle.actorAp(child));
            require(battle.participants().contains(child), "each child is a real participant");
        }
        require(children.get(0).getUUID() != children.get(1).getUUID(),
                "the children are independent bodies, not one shared id");
        require(distinctBirthPoints(children), "the children hold the distinct birth points vanilla computed");
        for (Vex child : children) {
            BlockPos originPoint = child.getBoundOrigin();
            require(originPoint != null, "each child keeps the native bound origin it was born for");
            require(originPoint.getBottomCenter().equals(child.position()),
                    "the child stands exactly on its native birth point, not half a block above it: "
                            + child.position() + " vs " + originPoint.getBottomCenter());
        }
        require(encounterApBefore - lowestEncounterAp == summonedPrice(),
                "the whole batch is one paid action of " + summonedPrice() + " (start " + encounterApBefore
                        + ", lowest " + lowestEncounterAp + ")");
        require(lowestOwnerAp >= ownerApBefore,
                "the member's own AP is never spent by the summon: " + ownerApBefore + " -> " + lowestOwnerAp
                        + diagnostics());
        if (partner != null) {
            require(lowestPartnerAp >= partnerApBefore,
                    "the other member's AP is never spent either: " + partnerApBefore + " -> " + lowestPartnerAp);
        }
        require(battle.turnQueueSize() == queueBefore + 3,
                "each child really has its own queue seat (before " + queueBefore + ", now "
                        + battle.turnQueueSize() + ")");
        require(!battle.isActorTurn(evoker), "the turn was handed back after the summon");
        require(journalHas(BattleText.KEY_ATTACK_EVOKER_SUMMON), "the batch is recorded as one paid attack");
        require(journalHas(BattleText.KEY_ENEMY_EVOKER_SUMMON_CHARGE), "the native gesture is recorded once");
        require(!journalHas(BattleText.KEY_ENEMY_EVOKER_SUMMON_CANCELLED),
                "no refusal row was published for a real batch");
    }

    /** Group 2: with one free seat only, only one real child is taken in, still for one paid action. */
    private static void checkOneSeat() {
        int cap = TacticalConfig.INSTANCE.participantCap.get();
        require(battle.participants().stream().filter(entity -> entity instanceof net.minecraft.world.entity.monster.Enemy)
                .count() == cap, "the roster really sits at its cap, got "
                + battle.participants().stream().filter(entity -> entity instanceof net.minecraft.world.entity.monster.Enemy)
                .count() + " of " + cap + diagnostics());
        List<Vex> children = markedChildren();
        require(children.size() == 1, "exactly one child fits the single free seat, got " + children.size()
                + diagnostics());
        require(encounterApBefore - lowestEncounterAp == summonedPrice(),
                "one registered child still owes the whole frozen price once");
        require(battle.turnQueueSize() == queueBefore + 1, "the one child has its own queue seat");
        require(!battle.isActorTurn(evoker), "the turn was handed back");
    }

    /** Group 3: every join refused - no child, no charge, no residue. */
    private static void checkEveryJoinRefused() {
        require(joinAttempts > 0, "the fixture really refused the native joins");
        require(joinedChildren.isEmpty(), "no child really joined");
        require(markedChildren().isEmpty(), "no marked child exists, got " + markedChildren().size() + diagnostics());
        require(battle.actorAp(evoker) == encounterApBefore,
                "a batch that registered nothing charges nothing: " + encounterApBefore + " -> "
                        + battle.actorAp(evoker));
        require(battle.turnQueueSize() == queueBefore, "no queue seat was added");
        require(!battle.isActorTurn(evoker), "the turn was handed back");
        require(journalHas(BattleText.KEY_ENEMY_EVOKER_SUMMON_CANCELLED), "the refusal is published");
    }

    /** Group 4: the first child joins, the second join throws - the whole batch is withdrawn, nothing is charged. */
    private static void checkPartialThenThrow() {
        require(thrownJoins == 1, "a later native join really failed");
        require(joinedChildren.size() == 1, "exactly one child really joined before the throw, got "
                + joinedChildren.size() + diagnostics());
        require(markedChildren().isEmpty(), "the batch that threw leaves no child behind, got "
                + markedChildren().size() + diagnostics());
        require(battle.actorAp(evoker) == encounterApBefore,
                "an abandoned batch charges nothing: " + encounterApBefore + " -> " + battle.actorAp(evoker));
        require(battle.turnQueueSize() == queueBefore, "an abandoned batch leaves no queue seat");
        require(participantsNow().equals(rosterBefore), "the roster is exactly what it was before the batch");
        require(!battle.isActorTurn(evoker), "the turn was handed back");
    }

    /** Group 5: the locked opponent leaves while the spell charges - the cast ends before the release. */
    private static void checkTargetLeaves() {
        require(battle != null && !battle.finished(), "the encounter is still open for the waiting member");
        require(queueAtLeave > 0 && battle.turnQueueSize() == queueAtLeave - 1,
                "the member that left took exactly its own queue entry with it (before " + queueAtLeave + ", now "
                        + battle.turnQueueSize() + ")");
        require(markedChildren().isEmpty(), "a cast that lost its opponent produces no child, got "
                + markedChildren().size() + diagnostics());
        require(lowestEncounterAp == encounterApBefore,
                "an abandoned cast before its release charges nothing: " + encounterApBefore + " -> "
                        + lowestEncounterAp);
        require(journalHas(BattleText.KEY_ENEMY_EVOKER_SUMMON_CANCELLED), "the abandoned cast is published");
        require(battle.turnEpoch() != epochAtLeave, "the first hand-back really moved the turn epoch on");
        require(!journalHas(BattleText.KEY_ATTACK_EVOKER_SUMMON), "no paid attack was recorded");
        require(stayPlayer != null, "the fixture knows which member really stayed");
        require(battle.participants().contains(stayPlayer), "the waiting member stayed in the encounter");
        require(!battle.participants().contains(leftPlayer), "the member that left really left the roster");
        int stayLowest = stayPlayer == owner ? lowestOwnerAp : lowestPartnerAp;
        require(stayLowest >= stayApBefore,
                "the waiting member's AP was never spent: " + stayApBefore + " -> " + stayLowest);
    }

    /** Whether this encounter's own cast is really charging right now, read from the native goal's own counter. */
    private static boolean summonCharging() {
        if (evoker == null || evoker.isRemoved()) return false;
        return EvokerSummonBridge.spellWarmup(evoker) > 0;
    }

    /** Group 6: a committed batch outlives the caster; the evoker's own death takes no child with it. */
    private static void checkCommittedThenKillParent() {
        List<Vex> children = markedChildren();
        require(children.size() == 3, "three children were really summoned first, got " + children.size()
                + diagnostics());
        require(rosterState(evoker), "the caster is still a roster unit before it dies");
        evoker.hurt(level.damageSources().genericKill(), Float.MAX_VALUE);
        battle.resolveExternalAction(evoker);
        require(!rosterState(evoker), "the dead caster left the roster");
        for (Vex child : children) {
            require(!child.isRemoved() && child.isAlive(), "the child stays in the field after its caster died: "
                    + child.getUUID() + diagnostics());
            require(rosterState(child), "the child keeps its own roster seat after its caster died");
            require(child.shouldBeSaved() == false, "the orphaned child is still battle-transient");
        }
    }

    /** Group 7: the real native limited life runs under this encounter's control and starves the child. */
    private static void beginLimitedLife() {
        List<Vex> children = markedChildren();
        require(children.size() == 3, "three children to pick the countdown from, got " + children.size()
                + diagnostics());
        Vex child = children.get(0);
        limitedLifeBorn = lifeTicksOf(child);
        require(limitedLifeBorn >= 20 * 30 && limitedLifeBorn <= 20 * 119,
                "the born limited life is vanilla's 20 * (30 + nextInt(90)), got " + limitedLifeBorn);
        childHealthBeforeLimit = child.getHealth();
        // Fixture preparation of one real initial attribute: the native counter is shortened so its own tick can be
        // observed inside a bounded fixture. Nothing else about the body is touched.
        child.setLimitedLife(20);
        limitedLifeBefore = lifeTicksOf(child);
        sceneTick = ticks;
    }

    private static void checkLimitedLife() {
        List<Vex> children = markedChildren();
        require(children.size() == 3, "the children are still there, got " + children.size());
        Vex child = children.get(0);
        int now = lifeTicksOf(child);
        require(now > 0 && now <= 20, "the native LifeTicks counter really ticks down, got " + limitedLifeBefore
                + " -> " + now);
        require(child.getHealth() < childHealthBeforeLimit,
                "the native starvation branch really hurt the child: " + childHealthBeforeLimit + " -> "
                        + child.getHealth());
        require(child.getHealth() > 0, "one starvation pulse is not lethal");
    }

    /** Group 8: the encounter's end removes exactly its own children, and an unmarked vex stays vanilla's. */
    private static void checkEncounterEndClearsChildren() {
        List<Vex> children = markedChildren();
        require(children.size() >= 1, "a committed batch is standing before the encounter ends, got "
                + children.size() + diagnostics());
        // A control body nobody marked: it is vanilla's own and must keep vanilla's own answers.
        wildControl = (Vex) EntityType.VEX.create(level);
        require(wildControl != null, "vex exists in this version");
        wildControl.setPos(origin.getX() + 20.5D, origin.getY(), origin.getZ() + 0.5D);
        wildControl.setNoAi(true);
        require(level.addFreshEntity(wildControl), "the control vex is really in the world");
        require(wildControl.shouldBeSaved(), "an unmarked vex keeps vanilla's own saving answer");
        battle.finish(BattleText.literal("fixture: the encounter ends"));
        BattleManager.reset();
        battle = null;
        for (Vex child : children) {
            require(child.isRemoved(), "a child of the ended encounter is removed: " + child.getUUID());
        }
        require(markedChildren().isEmpty(), "no child of the ended encounter survives in the world, got "
                + markedChildren().size());
        require(!wildControl.isRemoved(), "the unmarked control vex is not this encounter's to remove");
        require(wildControl.shouldBeSaved(), "and it is still savable");
    }

    /**
     * The wild positive control: a wild evoker, far from this battlefield, aimed at a player and left to vanilla's
     * own goal selector, really performs one summon.
     *
     * <p>Not one line of this control goes through this mod: the goal is started by the native selector, the warmup
     * is vanilla's, the births are vanilla's and the children are unmarked. It is the answer to "does an ordinary
     * evoker still summon exactly as it always did".</p>
     */
    private static void beginWildControl() {
        sceneTick = ticks;
        wildChildren.clear();
        // Sixty blocks out from the members, so no aggro pulse of a waiting player can start a second encounter around
        // this body: a fresh encounter would admit it and hold it under NoAI, which is exactly not wild behaviour.
        wildEvoker = (Evoker) EntityType.EVOKER.create(level);
        require(wildEvoker != null, "evoker exists in this version");
        wildEvoker.setPos(origin.getX() + 40.5D, origin.getY(), origin.getZ() + 0.5D);
        wildEvoker.setPersistenceRequired();
        wildEvoker.getAttribute(Attributes.MAX_HEALTH).setBaseValue(100);
        wildEvoker.setHealth(100);
        require(level.addFreshEntity(wildEvoker), "the wild evoker is really in the world");
        // The opponent this isolated control needs is one of the evoker's own native target types - an iron golem -
        // so the native selector really keeps it as a target, and no player has to stand beside it for an encounter
        // to form.
        wildGolem = (net.minecraft.world.entity.animal.IronGolem) EntityType.IRON_GOLEM.create(level);
        require(wildGolem != null, "iron golem exists in this version");
        wildGolem.setPos(origin.getX() + 46.5D, origin.getY(), origin.getZ() + 0.5D);
        wildGolem.setPersistenceRequired();
        wildGolem.getAttribute(Attributes.MAX_HEALTH).setBaseValue(200);
        wildGolem.setHealth(200);
        require(level.addFreshEntity(wildGolem), "the golem this control fights is really in the world");
        wildTarget = null;
        wildEvoker.setTarget(wildGolem);
        require(wildEvoker.getTarget() == wildGolem, "the wild caster really holds that opponent");
    }

    /** @return true while the fixture is still waiting for the wild evoker's own native release */
    private static boolean awaitWildSummon() {
        for (Vex vex : level.getEntitiesOfClass(Vex.class, new net.minecraft.world.phys.AABB(origin).inflate(96))) {
            if (vex.getOwner() == wildEvoker && !wildChildren.contains(vex)) wildChildren.add(vex);
        }
        if (!wildChildren.isEmpty()) return false;
        if ((ticks - sceneTick) % 40 == 0) {
            net.minecraft.world.entity.ai.goal.Goal goal = EvokerSummonBridge.installedGoal(wildEvoker);
            SpellUseGoalAccess counters = goal instanceof SpellUseGoalAccess access ? access : null;
            Tactical.LOGGER.info("[Tactical] fixture wild wait t={} caster={} target={} goal={} canUse={} "
                            + "warmup={} nextAttack={} tickCount={} noAi={} pose={} dist={}",
                    ticks - sceneTick, describe(wildEvoker), describe(wildEvoker == null ? null : wildEvoker.getTarget()),
                    goal != null, goal != null && goal.canUse(),
                    counters == null ? "?" : counters.tactical$warmupDelay(),
                    counters == null ? "?" : counters.tactical$nextAttackTick(),
                    wildEvoker == null ? -1 : wildEvoker.tickCount,
                    wildEvoker != null && wildEvoker.isNoAi(),
                    wildEvoker != null && wildEvoker instanceof TacticalSpellcasterAccess caster
                            && caster.tactical$castingSpell(),
                    wildEvoker == null || wildGolem == null ? -1.0D : wildEvoker.distanceTo(wildGolem));
        }
        if (ticks - sceneTick > 400) {
            throw new AssertionError("the wild evoker never performed a native summon (tickCount="
                    + (wildEvoker == null ? "none" : wildEvoker.tickCount) + ")");
        }
        return true;
    }

    private static void checkWildControl() {
        require(!wildChildren.isEmpty(), "the wild evoker really summoned children");
        for (Vex wild : wildChildren) {
            require(wild.getOwner() == wildEvoker, "a wild child is owned by the wild evoker itself");
            require(wild instanceof TacticalSummonedVexAccess access && !access.tactical$isEncounterSummon(),
                    "a wild child carries no mark of this encounter");
            require(wild.shouldBeSaved(), "a wild child keeps vanilla's own saving answer");
            require(battle == null || !battle.participants().contains(wild),
                    "a wild child never entered this encounter's roster");
        }
        Tactical.LOGGER.info("[Tactical] evoker summon fixture wild control: wildEvoker={} children={} "
                        + "ownerVerified=true marked=false shouldBeSaved=true", describe(wildEvoker),
                wildChildren.size());
    }

    // ------------------------------------------------------------------
    // observations
    // ------------------------------------------------------------------

    /** Every living vex in this world that carries this encounter's mark. */
    private static List<Vex> markedChildren() {
        List<Vex> found = new ArrayList<>();
        if (level == null) return found;
        for (Vex vex : level.getEntitiesOfClass(Vex.class, new net.minecraft.world.phys.AABB(origin).inflate(64))) {
            if (!vex.isRemoved() && vex.isAlive() && vex instanceof TacticalSummonedVexAccess marked
                    && marked.tactical$isEncounterSummon()) {
                found.add(vex);
            }
        }
        return found;
    }

    private static boolean distinctBirthPoints(List<Vex> children) {
        List<BlockPos> points = new ArrayList<>();
        for (Vex child : children) {
            BlockPos point = BlockPos.containing(child.position());
            if (points.contains(point)) return false;
            points.add(point);
        }
        return true;
    }

    /** Whether that exact body is a roster unit of the running encounter right now. */
    private static boolean rosterState(LivingEntity entity) {
        return battle != null && entity != null && !entity.isRemoved() && battle.participants().contains(entity);
    }

    private static List<UUID> participantsNow() {
        List<UUID> ids = new ArrayList<>();
        if (battle == null) return ids;
        for (Entity participant : battle.participants()) ids.add(participant.getUUID());
        return ids;
    }

    /** The native {@code LifeTicks} counter, read from the entity's own save data. */
    private static int lifeTicksOf(Vex vex) {
        CompoundTag tag = new CompoundTag();
        vex.saveWithoutId(tag);
        return tag.contains("LifeTicks") ? tag.getInt("LifeTicks") : -1;
    }

    private static int summonedPrice() {
        return TacticalConfig.INSTANCE.evokerSummonVexApCost.get();
    }

    // ------------------------------------------------------------------
    // fixture plumbing
    // ------------------------------------------------------------------

    private static void nextScenario() {
        if (battle != null) battle.finish(BattleText.literal("fixture: next scenario"));
        BattleManager.reset();
        battle = null;
        for (Vex child : markedChildren()) {
            if (!child.isRemoved()) child.discard();
        }
        if (evoker != null && !evoker.isRemoved()) evoker.discard();
        evoker = null;
        for (BlockPos pos : placed) {
            if (level.getBlockState(pos).getBlock() == Blocks.STONE) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
            }
        }
        placed.clear();
        rebuildFloor();
        owner.setHealth(owner.getMaxHealth());
        owner.invulnerableTime = 0;
        owner.clearFire();
        owner.setPos(origin.getX() + 8.5D, origin.getY(), origin.getZ() + 8.5D);
        if (partner != null) {
            partner.setHealth(partner.getMaxHealth());
            partner.invulnerableTime = 0;
            partner.setPos(origin.getX() + 8.5D, origin.getY(), origin.getZ() - 3.5D);
        }
        cancelAllJoins = false;
        throwOnSecondJoin = false;
        targetLeft = false;
        queueAtLeave = -1;
        leftPlayer = null;
        stayPlayer = null;
        stayApBefore = -1;
        if (wildControl != null && !wildControl.isRemoved()) wildControl.discard();
        wildControl = null;
        for (Vex wild : wildChildren) if (!wild.isRemoved()) wild.discard();
        wildChildren.clear();
        if (wildEvoker != null && !wildEvoker.isRemoved()) wildEvoker.discard();
        if (wildGolem != null && !wildGolem.isRemoved()) wildGolem.discard();
        wildEvoker = null;
        wildGolem = null;
        resetObservations();
    }

    private static void resetObservations() {
        joinAttempts = 0;
        thrownJoins = 0;
        joinedChildren.clear();
        encounterApBefore = -1;
        lowestEncounterAp = Integer.MAX_VALUE;
        queueBefore = -1;
        rosterBefore.clear();
        ownerApBefore = -1;
        partnerApBefore = -1;
        lowestOwnerAp = Integer.MAX_VALUE;
        lowestPartnerAp = Integer.MAX_VALUE;
        limitedLifeBorn = -1;
        limitedLifeBefore = -1;
        childHealthBeforeLimit = -1.0F;
    }

    private static void setup(MinecraftServer server) {
        level = server.overworld();
        BlockPos spawn = level.getSharedSpawnPos();
        int y = Math.min(level.getMaxBuildHeight() - 12, spawn.getY() + 24);
        origin = new BlockPos(spawn.getX(), y, spawn.getZ());
        for (int cx = (origin.getX() - 32) >> 4; cx <= (origin.getX() + 32) >> 4; cx++) {
            for (int cz = (origin.getZ() - 32) >> 4; cz <= (origin.getZ() + 32) >> 4; cz++) {
                if (level.setChunkForced(cx, cz, true)) forced.add(new BlockPos(cx, 0, cz));
            }
        }
        capBefore = TacticalConfig.INSTANCE.participantCap.get();
        zoneBefore = TacticalConfig.INSTANCE.zoneRadius.get();
        // A real battlefield wide enough for the native birth offsets and for both members to stand on real floor.
        TacticalConfig.INSTANCE.zoneRadius.set(16);
        rebuildFloor();
        clearWorkingBox();
        // The caster stands between the two members, so both of them are real opponents standing on real floor
        // while the native birth offsets are still inside the arena.
        // The caster stands between the two members, and both members are far enough along z that none of the five
        // by five native candidate points can be born inside their own real boxes.
        owner = player(server, "tactical-summon-owner", "SummonOwner", 8.5D, 8.5D);
        partner = player(server, "tactical-summon-partner", "SummonPartner", 8.5D, -3.5D);
        // A waiting member must not take the turn the caster needs: its own rate is lowered on purpose.
        partner.getAttribute(Attributes.ATTACK_SPEED).setBaseValue(1);
        partner.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(0.1D);
    }

    /**
     * A real stone floor with real air above it, rebuilt before every scenario.
     *
     * <p>It covers the caster's own five by five native candidate footprint, both members' standing cells and the
     * wild control's two legs (the far caster at +24 and its own target at +36), so every body this fixture places
     * stands on a real same-level surface.</p>
     */
    private static void rebuildFloor() {
        if (level == null) return;
        for (int x = -8; x <= 56; x++) {
            for (int z = -6; z <= 10; z++) {
                level.setBlock(origin.offset(x, -1, z), Blocks.STONE.defaultBlockState(), 3);
                for (int dy = 0; dy < 8; dy++) {
                    level.setBlock(origin.offset(x, dy, z), Blocks.AIR.defaultBlockState(), 3);
                }
            }
        }
    }

    private static void clearWorkingBox() {
        if (level == null || origin == null) return;
        net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(origin).inflate(20);
        for (Mob mob : level.getEntitiesOfClass(Mob.class, box)) {
            if (mob instanceof net.minecraft.world.entity.animal.Animal
                    || mob instanceof net.minecraft.world.entity.monster.Enemy) {
                mob.discard();
            }
        }
    }

    private static ServerPlayer player(MinecraftServer server, String key, String name, double dx, double dz) {
        GameProfile profile = new GameProfile(UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)), name);
        ServerPlayer player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        new ServerGamePacketListenerImpl(server, connection, player,
                CommonListenerCookie.createInitial(profile, false));
        player.setPos(origin.getX() + dx, origin.getY(), origin.getZ() + dz);
        // A turn rate that really hands the caster its own turn: the scheduler keeps every other actor's accumulated
        // gauge, so a member whose rate is more than twice the caster's would simply act again.
        player.getAttribute(TacticalAttributes.AP_RECOVERY).setBaseValue(0);
        player.getAttribute(Attributes.ATTACK_SPEED).setBaseValue(4);
        player.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(0.1D);
        player.getAttribute(Attributes.MAX_HEALTH).setBaseValue(100);
        player.setHealth(100);
        player.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.STICK));
        level.addNewPlayer(player);
        return player;
    }

    private static Mob spawn(EntityType<? extends Mob> type, double dx, double dz) {
        Mob mob = type.create(level);
        require(mob != null, type + " exists in this version");
        mob.setPos(origin.getX() + dx, origin.getY(), origin.getZ() + dz);
        mob.setNoAi(true);
        mob.setPersistenceRequired();
        mob.getAttribute(Attributes.MAX_HEALTH).setBaseValue(100);
        mob.setHealth(100);
        require(level.addFreshEntity(mob), type + " registered in the real server world");
        return mob;
    }

    private static void startBattle() {
        resetObservations();
        ServerPackets.startCapture();
        BattleManager.reset();
        require(BattleManager.start(owner, true), "the summon encounter starts");
        battle = BattleManager.current();
        require(battle != null && battle.isPlayerTurnNow(), "the high-initiative owner acts first");
        require(battle.participants().contains(evoker), "the evoker is a real participant: roster "
                + battle.participants().stream().map(EvokerSummonSelfTest::describe).toList());
        require(evoker.isNoAi(), "the encounter really holds the caster's own AI");
        if (partner != null && !battle.participants().contains(partner)) {
            // The second member joins the same encounter through the ordinary public join path, so the roster
            // really has another member whose own AP the summon must never touch.
            require(BattleManager.invite(owner, partner) == BattleEligibility.Denial.NONE,
                    "the waiting member is invited");
            require(battle.joinHeadless(partner) == BattleEligibility.Denial.NONE,
                    "the second member really joined this encounter");
        }
        owner.setHealth(owner.getMaxHealth());
        owner.invulnerableTime = 0;
        for (Mob other : level.getEntitiesOfClass(Mob.class, owner.getBoundingBox().inflate(48))) {
            if (other != evoker && other instanceof net.minecraft.world.entity.monster.Enemy
                    && !isSummon(other)) {
                other.discard();
            }
        }
    }

    private static boolean isSummon(Mob mob) {
        return mob instanceof TacticalSummonedVexAccess marked && marked.tactical$isEncounterSummon();
    }

    private static void reportAndFinish(MinecraftServer server) {
        enabled = false;
        Tactical.LOGGER.info("[Tactical] EVOKER SUMMON SELFTEST PASSED: one real native vex summon per own turn "
                + "with three children born at vanilla's own points and registered as their own roster units for "
                + "one paid action, one child when a single hostile seat was free, zero children and zero charge "
                + "when every join was refused, a batch that joined partially and then threw withdrawn as a whole "
                + "with the roster exactly as it was, a locked opponent leaving mid charge ending the cast before "
                + "its release with nothing charged, a committed batch that outlives its caster and keeps its own "
                + "seats and marks, the real LifeTicks countdown with its native starvation damage, and the "
                + "encounter's end removing exactly the children it summoned while an unmarked vex kept vanilla's "
                + "own saving answer");
        finish(server);
    }

    private static void finish(MinecraftServer server) {
        enabled = false;
        BattleManager.reset();
        battle = null;
        for (Vex child : markedChildren()) {
            if (!child.isRemoved()) child.discard();
        }
        if (evoker != null && !evoker.isRemoved()) evoker.discard();
        if (wildControl != null && !wildControl.isRemoved()) wildControl.discard();
        for (Vex wild : wildChildren) if (!wild.isRemoved()) wild.discard();
        if (wildEvoker != null && !wildEvoker.isRemoved()) wildEvoker.discard();
        if (wildGolem != null && !wildGolem.isRemoved()) wildGolem.discard();
        BattleEffects.clear();
        ServerPackets.stopCapture();
        for (ServerPlayer player : List.of(owner, partner)) {
            if (player != null && !player.isRemoved()) {
                level.removePlayerImmediately(player, Entity.RemovalReason.DISCARDED);
            }
        }
        TacticalConfig.INSTANCE.participantCap.set(capBefore);
        TacticalConfig.INSTANCE.zoneRadius.set(zoneBefore);
        for (BlockPos chunk : forced) level.setChunkForced(chunk.getX(), chunk.getZ(), false);
        forced.clear();
        server.halt(false);
    }

    private static boolean journalHas(String key) {
        for (ServerPlayer recipient : List.of(owner, partner)) {
            if (recipient == null) continue;
            for (var payload : ServerPackets.capturedFor(recipient.getUUID())) {
                if (!(payload instanceof BattleLogPacket log)) continue;
                for (BattleLogPacket.Entry entry : log.history()) {
                    if (entry.text().getContents() instanceof TranslatableContents contents
                            && key.equals(contents.getKey())) return true;
                }
            }
        }
        return false;
    }

    /** Everything an operator needs to tell "the rule held" from "nothing was ever summoned". */
    private static String diagnostics() {
        return " [tick=" + ticks + " stage=" + stage + " joins=" + joinAttempts + " joined=" + joinedChildren.size()
                + " thrown=" + thrownJoins + " marked=" + markedChildren().size() + " ap=" + encounterApBefore
                + "->" + lowestEncounterAp + " queue=" + queueBefore + "->"
                + (battle == null ? "none" : battle.turnQueueSize()) + " evoker=" + describe(evoker) + "]";
    }

    private static String describe(LivingEntity entity) {
        if (entity == null) return "none";
        return entity.getType().toShortString() + "#" + entity.getId() + "@" + entity.blockPosition()
                + (entity.isRemoved() ? "(removed)" : "") + (entity.isAlive() ? "" : "(dead)");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
