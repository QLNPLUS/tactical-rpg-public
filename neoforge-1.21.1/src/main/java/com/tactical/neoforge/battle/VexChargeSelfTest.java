package com.tactical.neoforge.battle;

import com.mojang.authlib.GameProfile;
import com.tactical.core.grid.GridPos;
import com.tactical.neoforge.Tactical;
import com.tactical.neoforge.TacticalConfig;
import com.tactical.neoforge.network.BattleLogPacket;
import com.tactical.neoforge.battle.ai.VexTacticalAi;
import com.tactical.neoforge.battle.multi.BattleEligibility;
import com.tactical.neoforge.network.ServerPackets;
import net.minecraft.core.BlockPos;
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
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Disposable-world dedicated-server fixture for the vex's own native charge: {@code
 * -Dtactical.selftest=vex_charge}.
 *
 * <p>Every scenario uses a real {@link Vex}, a real encounter and the real native charge goal, then reads the
 * authoritative server result: a charge launched in the body's own turn, the first legal real displacement and the
 * price in that same server tick, one real native contact that really hurt the member, the final exclusive feet, the
 * one hand-back by turn epoch, and the refusals - a wall in the channel, an unaffordable quote, a real body entering
 * the corridor after take-off, and a second live encounter whose own unit stands inside this charge's path.</p>
 */
@EventBusSubscriber(modid = Tactical.MOD_ID)
public final class VexChargeSelfTest {

    private static boolean enabled;
    private static int ticks;
    private static int stage;
    private static ServerLevel level;
    private static BlockPos origin;
    private static ServerPlayer owner;
    private static ServerPlayer other;
    private static Vex vex;
    private static Mob otherVex;
    private static ServerBattle battle;
    private static ServerBattle foreignBattle;
    private static final List<BlockPos> placed = new ArrayList<>();
    private static final List<BlockPos> forced = new ArrayList<>();
    private static final List<Cow> plugs = new ArrayList<>();

    /** Per-scenario observations. */
    private static int sceneTick;
    private static int capBefore;
    private static int zoneBefore;
    /** The zone factory this fixture restores, since the last scene needs the square shape. */
    private static String shapeBefore;
    private static int costBefore;
    private static int apBefore = -1;
    private static int lowestAp = Integer.MAX_VALUE;
    private static long epochAtLaunch = -1L;
    private static Vec3 launchFeet;
    private static Vec3 feetAfterFirstFrame;
    private static int firstFrameTick = -1;
    private static boolean tookOff;
    private static boolean actedOnce;
    private static boolean droveForcedMove;
    private static boolean droveTargetLeave;
    private static Vec3 targetLeaveAt;
    private static boolean foreignPlaced;
    private static Vec3 feetAtInterrupt;
    /** The vex's own turn epoch, kept while the flight is observed so the checks read that very turn. */
    private static long vexEpoch = -1L;
    /** The far end of this encounter's own route, reached by the encounter's own controlled displacement. */
    private static Vec3 pushGoal;
    /** The bridge's own count of native contacts offered before this scene started. */
    private static int contactAttemptsBefore;
    /** A second real member, so an opponent leaving mid flight does not end the whole encounter. */
    private static ServerPlayer partner;
    /** The first tick this charge's own body box really met the member's box, or -1. */
    private static long boxesMetAt = -1L;
    /** That other encounter's unit, whose own feet stay there while its real box reaches across the boundary. */
    private static float foreignHealthBefore = -1.0F;
    private static Vec3 foreignFeetBefore;
    /** Whether the corridor's real swept body would meet that unit at all - the precondition this case judges. */
    private static boolean sweptHitsForeign;
    private static int zoneGapBlocks = -1;
    private static String interruptReason = "";

    /** The one native contact this encounter's own charge really landed. */
    private static int contacts;

    /** Native contacts offered by driven frames during this very scene, from the bridge's own record. */
    private static int contactAttempts() {
        return VexChargeBridge.contactAttempts() - contactAttemptsBefore;
    }
    private static float contactDamage = -1.0F;
    private static float contactApplied = -1.0F;
    private static boolean contactSourceOwned;
    private static UUID contactDamager;
    private static float ownerHealthBefore = -1.0F;
    private static int foreignDamage;
    private static int foreignApBefore = -1;

    private VexChargeSelfTest() { }

    @SubscribeEvent
    public static void onStarted(ServerStartedEvent event) {
        enabled = "vex_charge".equals(System.getProperty("tactical.selftest"));
    }

    /** The member's own real damage, filtered to this encounter's exact charge. */
    @SubscribeEvent
    public static void onDamage(LivingDamageEvent.Post event) {
        if (!enabled || level == null) return;
        LivingEntity victim = event.getEntity();
        Entity direct = event.getSource().getDirectEntity();
        Entity causing = event.getSource().getEntity();
        if (foreignBattle != null && foreignBattle == com.tactical.neoforge.battle.BattleManager.findFor(victim.getUUID())) {
            foreignDamage++;
            return;
        }
        if (victim != owner || vex == null || (direct != vex && causing != vex)) return;
        // Only the contact a driven charge frame really makes counts here: it happens inside an open frame while the
        // native charge flag is set. An ordinary melee hit of the same body has neither and is not this charge's.
        if (!VexChargeBridge.inScope() || !vex.isCharging()) return;
        contacts++;
        contactDamage = event.getOriginalDamage();
        contactApplied = event.getNewDamage();
        contactSourceOwned = causing == vex;
        contactDamager = causing == null ? null : causing.getUUID();
    }

    @SubscribeEvent
    public static void onTick(ServerTickEvent.Post event) {
        if (!enabled) return;
        ticks++;
        try {
            require(ticks < 12_000, "vex charge fixture completion deadline");
            switch (stage) {
                case 0 -> {
                    setup(event.getServer());
                    stage = 1;
                }
                case 1 -> {
                    // Nothing may charge during the member's own turn.
                    if (ticks < 100) return;
                    require(contacts == 0, "a vex never charges during the member's own turn");
                    beginCharge();
                    stage = 2;
                }
                case 2 -> {
                    if (awaitTurn("positive charge")) return;
                    checkPositive();
                    nextScenario();
                    beginWallRefusal();
                    stage = 3;
                }
                case 3 -> {
                    if (awaitTurn("wall refusal")) return;
                    checkWallRefusal();
                    nextScenario();
                    beginUnaffordable();
                    stage = 4;
                }
                case 4 -> {
                    if (awaitTurn("unaffordable charge")) return;
                    checkUnaffordable();
                    nextScenario();
                    beginPostTakeoffInterruption();
                    stage = 5;
                }
                case 5 -> {
                    if (awaitTurn("post take-off interruption")) return;
                    checkPostTakeoffInterruption();
                    nextScenario();
                    beginTargetLeaves();
                    stage = 6;
                }
                case 6 -> {
                    if (awaitTurn("target leaves")) return;
                    checkTargetLeaves();
                    nextScenario();
                    beginForeignIntrusion();
                    stage = 7;
                }
                case 7 -> {
                    // The member itself is carried to the far end of the route by the encounter's own controlled
                    // displacement, one real push per tick, so the corridor really is the seven blocks it is. Its own
                    // turn is held meanwhile and handed on only once the body has really arrived.
                    if (!battle.isPlayerTurnNow()) return;
                    if (foreignPushStep()) {
                        battle.endPlayerTurn();
                        stage = 8;
                    }
                }
                case 8 -> {
                    if (awaitTurn("foreign encounter intrusion")) return;
                    checkForeignIntrusion();
                    reportAndFinish(event.getServer());
                }
                default -> { }
            }
        } catch (AssertionError failure) {
            enabled = false;
            Tactical.LOGGER.error("[Tactical] VEX CHARGE SELFTEST FAILED at stage {} tick {}: {}", stage, ticks,
                    failure.getMessage(), failure);
            finish(event.getServer());
        } catch (RuntimeException failure) {
            enabled = false;
            Tactical.LOGGER.error("[Tactical] VEX CHARGE SELFTEST ERROR at stage {} tick {}", stage, ticks, failure);
            finish(event.getServer());
        }
    }

    // ------------------------------------------------------------------
    // scenarios
    // ------------------------------------------------------------------

    /** A real encounter with one real vex five blocks from the member, in the charge band. */
    private static void beginCharge() {
        sceneTick = ticks;
        tookOff = false;
        actedOnce = false;
        droveForcedMove = false;
        droveTargetLeave = false;
        targetLeaveAt = null;
        foreignPlaced = false;
        interruptReason = "";
        feetAfterFirstFrame = null;
        firstFrameTick = -1;
        contacts = 0;
        contactAttemptsBefore = VexChargeBridge.contactAttempts();
        contactDamage = -1.0F;
        contactApplied = -1.0F;
        contactSourceOwned = false;
        contactDamager = null;
        foreignDamage = 0;
        foreignApBefore = -1;
        afterReset();

        vex = (Vex) spawn(EntityType.VEX, 0.8D, 0.5D);
        vex.setPos(origin.getX() + 0.8D, owner.getEyeY() - 0.07D, origin.getZ() + 0.5D);
        // A rate just under the driving member's, so the vex really gets its own turn right after.
        vex.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(1.6D);
        boolean memberFirst = startBattle();
        epochAtLaunch = battle.turnEpoch();
        launchFeet = vex.position();
        apBefore = battle.actorAp(vex);
        lowestAp = apBefore;
        ownerHealthBefore = owner.getHealth();
        if (memberFirst) battle.endPlayerTurn();
    }

    /**
     * Wait until the vex's own turn really ended, driving waiting member turns through the ordinary endPlayerTurn path.
     *
     * <p>The flight runs inside the vex's own turn, so the settled state is the first tick after that turn handed the
     * encounter on: the same epoch is kept while waiting and replayed into the checks, exactly as the hand-off is
     * proved. A turn that begins and ends between two fixture ticks is judged by what the live readings already show.</p>
     *
     * @return true while this fixture still has to wait
     */
    private static boolean awaitTurn(String what) {
        if (battle == null || battle.finished()) return false;
        if (ticks - sceneTick > 700) {
            throw new AssertionError("the charge (" + what + ") neither settled nor came back in 700 ticks"
                    + diagnostics());
        }
        if (vexEpoch >= 0 && battle.turnEpoch() != vexEpoch) return false;
        if (battle.isActorTurn(vex)) {
            actedOnce = true;
            if (vexEpoch < 0) vexEpoch = battle.turnEpoch();
            watchFlight(what);
            return true;
        }
        if (ticks - sceneTick >= 2 && battle.isPlayerTurnNow()) battle.endPlayerTurn();
        return true;
    }

    /** Per-tick observation of the flight itself, so the scenario can react to it while it is running. */
    private static void watchFlight(String what) {
        if (vex == null || vex.isRemoved()) return;
        int ap = battle.actorAp(vex);
        lowestAp = Math.min(lowestAp, ap);
        if (!tookOff && vex.isCharging() && ap == apBefore - chargePrice()
                && vex.position().distanceToSqr(launchFeet) > 1.0E-12D) {
            require(vex.getDeltaMovement().equals(Vec3.ZERO), "motion is held by the charge between frames");
            tookOff = true;
            firstFrameTick = ticks;
            feetAfterFirstFrame = vex.position();
            Tactical.LOGGER.info("[Tactical] fixture vex charge took off at tick {} from {} to {} ap={}",
                    ticks, launchFeet, feetAfterFirstFrame, ap);
        }
        if (tookOff && !droveForcedMove && "post take-off interruption".equals(what)) {
            // A real body enters the corridor while the flight is in the air: the next frame's sweep has to refuse
            // it, and the take-off it already paid for is never refunded.
            droveForcedMove = true;
            feetAtInterrupt = vex.position();
            Cow plug = EntityType.COW.create(level);
            require(plug != null, "cow exists in this version");
            LivingEntity locked = vex.getTarget();
            require(locked != null, "the paid charge holds its native target");
            Vec3 ahead = vex.position().add(locked.getEyePosition().subtract(vex.position()).normalize().scale(1.15D));
            plug.setPos(ahead.x, ahead.y, ahead.z);
            plug.setNoAi(true);
            plug.setNoGravity(true);
            require(level.addFreshEntity(plug), "the plug body is really in the corridor");
            plugs.add(plug);
            interruptReason = "plug placed at " + ahead;
        }
        if (tookOff && !droveTargetLeave && "target leaves".equals(what)) {
            // The locked opponent leaves the encounter while the flight is in the air.
            droveTargetLeave = true;
            targetLeaveAt = vex.position();
            require(vex.getTarget() instanceof ServerPlayer, "the paid charge holds a real player target");
            ServerPlayer leaver = (ServerPlayer) vex.getTarget();
            require(battle.leave(leaver, "fixture: the locked opponent leaves mid flight"),
                    "the locked opponent really left the encounter mid flight");
            require(!battle.finished(), "the other participant keeps the encounter active");
            interruptReason = "target left";
        }
    }

    /** Group 1: one real flight, one paid take-off, one real native contact, one authoritative landing. */
    private static void checkPositive() {
        int price = chargePrice();
        require(TacticalConfig.INSTANCE.vexChargeApCost.get() == price,
                "the fixture's own configured price is the one the encounter quotes");
        require(VexChargeBridge.installedGoal(vex) != null,
                "the exact native charge goal is really installed in that body: " + describe(vex));
        require(tookOff, "the body really left its own feet, ap=" + apBefore + "->" + lowestAp + diagnostics());
        require(firstFrameTick > 0 && firstFrameTick - sceneTick <= 40,
                "the one paid take-off happened inside the first frames of the flight: tick " + firstFrameTick);
        require(feetAfterFirstFrame != null && feetAfterFirstFrame.distanceTo(launchFeet) > 0.0D,
                "the first frame moved the body: " + launchFeet + " -> " + feetAfterFirstFrame);
        require(lowestAp == apBefore - price,
                "the whole charge is one paid action of " + price + " (start " + apBefore + ", lowest " + lowestAp
                        + ")");
        require(contacts == 1, "exactly one native contact landed, got " + contacts + diagnostics());
        require(contactSourceOwned && contactDamager != null && contactDamager.equals(vex.getUUID()),
                "that contact really came from this exact vex");
        require(contactApplied > 0.0F && ownerHealthBefore > owner.getHealth(),
                "the member really lost health: " + ownerHealthBefore + " -> " + owner.getHealth());
        require(!VexChargeBridge.inScope(), "no charge frame is left open after the settlement");
        require(!vex.isCharging(), "the native charge flag is cleared after the settlement");
        require(journalHas(BattleText.KEY_ATTACK_VEX_CHARGE),
                "the paid take-off is published as one attack");
        require(journalHas(BattleText.KEY_ENEMY_VEX_CHARGE), "the charge itself is published once");
        // The final feet are exclusive: the body was pulled back out of the box it was allowed to enter.
        require(vex.getBoundingBox().intersects(owner.getBoundingBox()) == false,
                "the settled body is not left inside the member's own box: " + vex.position());
        GridPos realCell = new GridPos(vex.getBlockX(), vex.getBlockY(), vex.getBlockZ());
        require(realCell.equals(battle.currentActorCell(vex)), "the encounter's cell matches the settled feet");
        require(ticks - firstFrameTick < VexChargeCast.MAX_TICKS, "the near-limit approach settles within 40 ticks");
        require(clearOfBodies(vex), "the settled body really stands alone at " + vex.position());
        require(vexEpoch >= 0 && battle.turnEpoch() == vexEpoch + 1, "the charge handed back exactly one turn");
        require(!journalHas(BattleText.KEY_ENEMY_VEX_CHARGE_CANCELLED), "the real flight completed normally");
        }

    /** Group 2: a real wall between the bodies - the charge is never chosen and nothing is spent. */
    private static void beginWallRefusal() {
        sceneTick = ticks;
        afterReset();
        vex = (Vex) spawn(EntityType.VEX, 4.5D, 0.5D);
        vex.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(1.6D);
        buildWall(6);
        if (startBattle()) battle.endPlayerTurn();
        epochAtLaunch = battle.turnEpoch();
        launchFeet = vex.position();
        apBefore = battle.actorAp(vex);
        lowestAp = apBefore;
        battle.endPlayerTurn();
    }

    private static void checkWallRefusal() {
        // The body may really fly closer and even spend ordinary movement or land an ordinary melee hit; what this
        // case judges is the charge itself, so the decidable evidence is the product's own record of one: a charge
        // publishes its own start and its own paid take-off, and neither may exist through a walled channel.
        require(!journalHas(BattleText.KEY_ATTACK_VEX_CHARGE), "a walled channel never pays a take-off");
        require(!journalHas(BattleText.KEY_ENEMY_VEX_CHARGE), "and it never starts a charge to publish");
        require(VexChargeBridge.contactAttempts() == contactAttemptsBefore,
                "no native charge contact was ever offered through the wall, offered="
                        + (VexChargeBridge.contactAttempts() - contactAttemptsBefore) + diagnostics());
        require(vex.position().y > level.getMinBuildHeight(), "the body keeps a real standing position");
        clearBuilt();
    }

    /** Group 3: the quote is above the pool - no charge, nothing spent. */
    private static void beginUnaffordable() {
        sceneTick = ticks;
        afterReset();
        costBefore = TacticalConfig.INSTANCE.vexChargeApCost.get();
        TacticalConfig.INSTANCE.vexChargeApCost.set(1_000);
        vex = (Vex) spawn(EntityType.VEX, 4.5D, 0.5D);
        vex.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(1.6D);
        if (startBattle()) battle.endPlayerTurn();
        epochAtLaunch = battle.turnEpoch();
        launchFeet = vex.position();
        apBefore = battle.actorAp(vex);
        lowestAp = apBefore;
    }

    private static void checkUnaffordable() {
        require(!journalHas(BattleText.KEY_ENEMY_VEX_CHARGE), "an unaffordable quote never starts a charge");
        // An ordinary approach or melee may legitimately spend ordinary AP here; the charge's own record is what
        // proves that no charge price was ever taken.
        require(!journalHas(BattleText.KEY_ENEMY_VEX_CHARGE), "an unaffordable quote starts no charge");
        require(!journalHas(BattleText.KEY_ATTACK_VEX_CHARGE), "and never pays a take-off");
        require(lowestAp >= 0, "the pool is never pushed below zero: " + apBefore + " -> " + lowestAp);
        require(VexChargeBridge.contactAttempts() == contactAttemptsBefore,
                "an unaffordable quote never offers a native contact");
        require(contacts == 0, "no contact happened from a charge that never started");
        TacticalConfig.INSTANCE.vexChargeApCost.set(costBefore);
    }

    /** Group 4: a real body enters the corridor after take-off - the flight stops, the price stays. */
    private static void beginPostTakeoffInterruption() {
        sceneTick = ticks;
        afterReset();
        vex = (Vex) spawn(EntityType.VEX, 4.5D, 0.5D);
        vex.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(1.6D);
        boolean memberFirst = startBattle();
        epochAtLaunch = battle.turnEpoch();
        launchFeet = vex.position();
        apBefore = battle.actorAp(vex);
        lowestAp = apBefore;
        ownerHealthBefore = owner.getHealth();
        if (memberFirst) battle.endPlayerTurn();
    }

    private static void checkPostTakeoffInterruption() {
        require(tookOff, "the flight really took off before the corridor was blocked" + diagnostics());
        require(droveForcedMove, "the fixture really placed a body in the corridor");
        require(interruptReason.startsWith("plug placed"), "the fixture recorded why the flight stopped");
        require(lowestAp == apBefore - chargePrice(),
                "the take-off it already paid for is never refunded: " + apBefore + " -> " + lowestAp);
        require(contacts == 0, "no native contact happened after the flight was stopped");
        require(plugs.get(plugs.size() - 1).getHealth() == plugs.get(plugs.size() - 1).getMaxHealth(),
                "the plug body was never hurt by the flight it stopped");
        require(!vex.isCharging(), "the stopped flight clears its native charge flag");
        require(battle.turnEpoch() != epochAtLaunch, "the stopped flight handed the turn back once");
        require(journalHas(BattleText.KEY_ENEMY_VEX_CHARGE_CANCELLED),
                "the interrupted flight is published as ended");
    }

    /** Group 5: the locked opponent leaves mid flight - the flight stops, the paid take-off is kept. */
    private static void beginTargetLeaves() {
        sceneTick = ticks;
        afterReset();
        vex = (Vex) spawn(EntityType.VEX, 4.5D, -3.5D);
        vex.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(1.6D);
        // A second real member keeps the encounter alive while the locked opponent itself leaves mid flight, so the
        // flight is judged as an interrupted charge and not as the end of the whole battle.
        partner = player(level.getServer(), "tactical-vex-partner", "VexPartner", 4.5D, 4.5D);
        if (startBattle()) battle.endPlayerTurn();
        require(battle.invite(owner, partner) == BattleEligibility.Denial.NONE,
                "the second member is really invited" + diagnostics());
        require(battle.join(partner) == BattleEligibility.Denial.NONE,
                "the second member really joined the encounter" + diagnostics());
        epochAtLaunch = battle.turnEpoch();
        launchFeet = vex.position();
        apBefore = battle.actorAp(vex);
        lowestAp = apBefore;
    }

    private static void checkTargetLeaves() {
        require(tookOff, "the flight really took off before its opponent left" + diagnostics());
        require(droveTargetLeave && "target left".equals(interruptReason), "the fixture really made it leave");
        require(lowestAp == apBefore - chargePrice(),
                "a take-off already made is never refunded when the opponent leaves: " + apBefore + " -> "
                        + lowestAp);
        require(contacts == 0, "nothing was hurt after the opponent left");
        require(vexEpoch >= 0 && battle.turnEpoch() == vexEpoch + 1, "the flight handed back the original turn");
        require(journalHas(BattleText.KEY_ENEMY_VEX_CHARGE_CANCELLED), "the abandoned flight is published");
    }

    /**
     * Group 6: the other encounter's own unit reaches into this encounter's zone while its feet stay there.
     *
     * <p>Two real encounters are laid side by side on one floor: this one centred on the founder's cell {@code x=0}
     * with the six block box, its last cell {@code x=6}, and the other centred on {@code x=13.5} whose first cell is
     * {@code x=7} - adjacent and provably not overlapping. This encounter's vex stands at {@code (6.5, y+1, -3.5)},
     * the member is carried to {@code (6.5, y, 3.5)} by the encounter's own controlled displacement, so the charge's
     * corridor is seven blocks long and parallel to the two zones' shared face. The other encounter admits an adult
     * husk by its ordinary rule at {@code (7.5, y, 0.5)} - feet in the other zone, one block outside this one - and
     * only then is that husk's own native scale raised, which widens its real box across the boundary until it really
     * overlaps this corridor's swept body. The decidable precondition is that real swept intersection; what has to
     * hold is that a body this charge does not own can never be swept, hurt or claimed either way.</p>
     */
    private static void beginForeignIntrusion() {
        sceneTick = ticks;
        afterReset();
        // Two square eight block boxes side by side: this encounter's last cell is x=8 and the other's first cell is
        // x=9. The round shape would exclude exactly the corner cells this scene needs, so the square one is used.
        shapeBefore = TacticalConfig.INSTANCE.zoneShape.get();
        TacticalConfig.INSTANCE.zoneShape.set("tactical:box");
        require(com.tactical.neoforge.battle.BattleManager.zoneRadius() == 8,
                "this scenario runs with the eight block zone of its own setup");
        // This encounter: the founder's own feet cell is the zone centre, the vex stands in the last cell.
        owner.setPos(origin.getX() + 0.5D, origin.getY(), origin.getZ() + 0.5D);
        vex = (Vex) spawn(EntityType.VEX, 8.5D, -3.5D);
        // A rate well under the member's own, so the member really gets the turn that carries it across the floor
        // before the vex may act at all.
        vex.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(0.6D);
        boolean memberFirst = startBattle();
        require(memberFirst, "the member acts first, so its own route is complete before the vex may charge"
                + diagnostics());
        epochAtLaunch = battle.turnEpoch();
        launchFeet = vex.position();
        apBefore = battle.actorAp(vex);
        lowestAp = apBefore;
        pushGoal = new Vec3(origin.getX() + 8.5D, origin.getY(), origin.getZ() + 3.5D);
        // The other encounter's own unit joins the world only now: this encounter's own start is what keeps stray
        // hostiles away, so a unit placed before it would not survive to be admitted.
        // An adult husk, one block wide once its own native scale is raised: its feet stay in the other encounter
        // while its real box crosses the shared face into this one.
        otherVex = spawn(EntityType.HUSK, 9.05D, 0.5D);
        otherVex.setPos(origin.getX() + 9.05D, origin.getY(), origin.getZ() + 0.5D);
        otherVex.getAttribute(Attributes.MAX_HEALTH).setBaseValue(100);
        otherVex.setHealth(100);
        // The other founder stands far enough out that the two closed boxes cannot overlap.
        other = player(level.getServer(), "tactical-vex-other", "VexOther", 17.5D, 0.5D);
        other.setPos(origin.getX() + 17.5D, origin.getY(), origin.getZ() + 0.5D);
        require(com.tactical.neoforge.battle.BattleManager.start(other, true), "the second encounter really started");
        ServerBattle second = com.tactical.neoforge.battle.BattleManager.containing(other);
        require(second != null && second != battle, "the second encounter is a different encounter");
        foreignBattle = second;
        foreignApBefore = second.actorAp(other);
        GridPos unitCell = second.currentActorCell(otherVex);
        require(unitCell != null, "the second encounter really admitted that unit" + diagnostics());
        require(second.zone().contains(unitCell), "that unit's own feet cell is inside its encounter: " + unitCell);
        require(!battle.zone().contains(unitCell), "that unit's own feet cell is outside this encounter: "
                + unitCell);
        zoneGapBlocks = second.zone().bounds().minX() - battle.zone().bounds().maxX();
        require(zoneGapBlocks > 0, "the two zone boxes are disjoint (gap " + zoneGapBlocks + ")");
        require(com.tactical.neoforge.battle.BattleManager.findFor(otherVex.getUUID()) == second,
                "the other encounter owns that unit, not this one");
        // Only the husk's own native scale grows: its feet stay exactly where they were admitted.
        otherVex.getAttribute(Attributes.SCALE).setBaseValue(3.0D);
        otherVex.refreshDimensions();
        foreignHealthBefore = otherVex.getHealth();
        foreignFeetBefore = otherVex.position();
        foreignPlaced = true;
        // The member keeps its own turn while it is carried to the far end of the route: only then is the corridor
        // the seven blocks parallel to the shared face, and only then does the vex get its own turn.
    }

    /** One real controlled push of this encounter's own member towards the far end of the route. */
    private static boolean foreignPushStep() {
        Vec3 step = pushGoal.subtract(owner.position());
        if (step.lengthSqr() <= 1.0E-10D) {
            Vec3 eyes = owner.getEyePosition();
            Vec3 from = vex.position();
            double crossing = (otherVex.getZ() - from.z) / (eyes.z - from.z);
            require(crossing > 0.0D && crossing < 1.0D, "the foreign unit is between this actor and opponent");
            AABB atCrossing = BodyGeometry.bodyAt(vex, from.lerp(eyes, crossing));
            sweptHitsForeign = atCrossing != null && atCrossing.intersects(otherVex.getBoundingBox());
            require(sweptHitsForeign, "the real corridor crosses the other encounter's box: "
                    + atCrossing + " vs " + otherVex.getBoundingBox());
            require(battle.zone().contains(new GridPos(vex.getBlockX(), vex.getBlockY(), vex.getBlockZ())),
                    "the charging actor stands in its own encounter");
            require(vex.distanceTo(owner) > VexChargeCast.MIN_RANGE && vex.distanceTo(owner) <= VexChargeCast.MAX_RANGE,
                    "the encounter's actual opponent is inside the charge band");
            require(otherVex.position().equals(foreignFeetBefore), "the foreign actor holds its own position at planning");
            Tactical.LOGGER.info("[Tactical] VEX CHARGE fixture foreign overlap: gap={} range={} crossing={} foreign={} claim={}",
                    zoneGapBlocks, vex.distanceTo(owner), atCrossing, otherVex.getBoundingBox(), foreignBattle.sessionId());
            return true;
        }
        if (step.length() > 1.0D) step = step.normalize().scale(1.0D);
        require(battle.fixtureAdoptPush(owner, step),
                "the member is carried by the encounter's own controlled displacement, not by the fixture: "
                        + owner.position());
        return false;
    }

    private static void checkForeignIntrusion() {
        require(foreignPlaced && foreignBattle != null && !foreignBattle.finished(),
                "the second encounter is still active at the end");
        require(com.tactical.neoforge.battle.BattleManager.findFor(otherVex.getUUID()) == foreignBattle,
                "the second encounter still owns its own exact unit");
        require(com.tactical.neoforge.battle.BattleManager.findFor(otherVex.getUUID()) != battle,
                "this encounter never claimed a body that belongs to somebody else");
        require(foreignBattle.participants().contains(otherVex),
                "the second encounter still holds its own exact unit on its roster");
        require(sweptHitsForeign, "the fixture really built the precondition it judges");
        require(foreignDamage == 0, "no unit of the other encounter was hurt by this charge, got " + foreignDamage);
        require(otherVex.getHealth() == foreignHealthBefore,
                "the other encounter's unit keeps its own health: " + foreignHealthBefore + " -> "
                        + otherVex.getHealth());
        require(foreignBattle.actorAp(other) == foreignApBefore,
                "the other encounter's member AP is untouched: " + foreignApBefore + " -> "
                        + foreignBattle.actorAp(other));
        require(otherVex.position().equals(foreignFeetBefore), "the foreign actor holds its own position after fallback");
        require(!tookOff && contactAttempts() == 0, "the foreign corridor refuses all charge motion and contact");
        require(!journalHas(BattleText.KEY_ATTACK_VEX_CHARGE) && !journalHas(BattleText.KEY_ENEMY_VEX_CHARGE),
                "the blocked corridor never starts or pays for a charge");
        require(clearOfForeign(vex), "the fallback also avoids the other encounter's body");
        require(vexEpoch >= 0 && battle.turnEpoch() == vexEpoch + 1, "the blocked charge's actor handed back its turn");
    }

    // ------------------------------------------------------------------
    // observations
    // ------------------------------------------------------------------

    private static int chargePrice() {
        return TacticalConfig.INSTANCE.vexChargeApCost.get();
    }


    private static boolean clearOfBodies(LivingEntity body) {
        return level.getEntities(body, body.getBoundingBox().inflate(0.0D), other -> other != body
                && !other.isSpectator() && other.isAlive()
                && (other instanceof LivingEntity || other.canBeCollidedWith())).isEmpty();
    }

    private static boolean clearOfForeign(LivingEntity body) {
        if (otherVex == null || otherVex.isRemoved()) return true;
        return !body.getBoundingBox().intersects(otherVex.getBoundingBox());
    }

    // ------------------------------------------------------------------
    // fixture plumbing
    // ------------------------------------------------------------------

    private static void afterReset() {
        // Every scene starts on a clean floor: a hostile left over from the previous scene is a real candidate of
        // the next encounter's own admission, which would make the scene depend on what ran before it.
        clearWorkingBox();
        apBefore = -1;
        lowestAp = Integer.MAX_VALUE;
        epochAtLaunch = -1L;
        vexEpoch = -1L;
        boxesMetAt = -1L;
        launchFeet = null;
        feetAfterFirstFrame = null;
        firstFrameTick = -1;
        tookOff = false;
        actedOnce = false;
        contacts = 0;
        contactAttemptsBefore = VexChargeBridge.contactAttempts();
        contactDamage = -1.0F;
        contactApplied = -1.0F;
        contactSourceOwned = false;
        contactDamager = null;
        ownerHealthBefore = -1.0F;
        foreignDamage = 0;
    }

    private static void nextScenario() {
        if (battle != null) battle.finish(BattleText.literal("fixture: next scenario"));
        if (foreignBattle != null) foreignBattle.finish(BattleText.literal("fixture: next scenario"));
        com.tactical.neoforge.battle.BattleManager.reset();
        battle = null;
        foreignBattle = null;
        if (vex != null && !vex.isRemoved()) vex.discard();
        vex = null;
        if (otherVex != null && !otherVex.isRemoved()) otherVex.discard();
        otherVex = null;
        for (Cow plug : plugs) if (plug != null && !plug.isRemoved()) plug.discard();
        plugs.clear();
        clearBuilt();
        owner.setHealth(owner.getMaxHealth());
        owner.invulnerableTime = 0;
        owner.clearFire();
        owner.setPos(origin.getX() + 8.5D, origin.getY(), origin.getZ() + 0.5D);
        if (other != null && !other.isRemoved()) {
            other.setHealth(other.getMaxHealth());
            other.setPos(origin.getX() + 44.5D, origin.getY(), origin.getZ() + 0.5D);
        }
    }

    private static void setup(MinecraftServer server) {
        level = server.overworld();
        BlockPos spawn = level.getSharedSpawnPos();
        int y = Math.min(level.getMaxBuildHeight() - 12, spawn.getY() + 24);
        origin = new BlockPos(spawn.getX(), y, spawn.getZ());
        for (int cx = (origin.getX() - 64) >> 4; cx <= (origin.getX() + 64) >> 4; cx++) {
            for (int cz = (origin.getZ() - 64) >> 4; cz <= (origin.getZ() + 64) >> 4; cz++) {
                if (level.setChunkForced(cx, cz, true)) forced.add(new BlockPos(cx, 0, cz));
            }
        }
        capBefore = TacticalConfig.INSTANCE.participantCap.get();
        zoneBefore = TacticalConfig.INSTANCE.zoneRadius.get();
        TacticalConfig.INSTANCE.zoneRadius.set(8);
        rebuildArena();
        clearWorkingBox();
        owner = player(server, "tactical-vex-owner", "VexOwner", 8.5D, 0.5D);
    }

    /** A real stone floor with real air above it, wide enough for both encounters and the two-zone separation. */
    private static void rebuildArena() {
        if (level == null) return;
        for (int x = -8; x <= 52; x++) {
            for (int z = -6; z <= 6; z++) {
                level.setBlock(origin.offset(x, -1, z), Blocks.STONE.defaultBlockState(), 3);
                for (int dy = 0; dy < 10; dy++) {
                    level.setBlock(origin.offset(x, dy, z), Blocks.AIR.defaultBlockState(), 3);
                }
            }
        }
    }

    private static void buildWall(int x) {
        for (int dz = -3; dz <= 3; dz++) {
            for (int dy = 0; dy <= 4; dy++) {
                BlockPos pos = origin.offset(x, dy, dz);
                level.setBlock(pos, Blocks.STONE.defaultBlockState(), 3);
                placed.add(pos);
            }
        }
    }

    private static void clearBuilt() {
        for (BlockPos pos : placed) {
            if (level.getBlockState(pos).getBlock() == Blocks.STONE
                    && pos.getY() >= origin.getY()) {
                level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
            }
        }
        placed.clear();
    }

    private static void clearWorkingBox() {
        if (level == null || origin == null) return;
        net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(origin).inflate(24);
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
        player.getAttribute(com.tactical.neoforge.battle.TacticalAttributes.AP_RECOVERY).setBaseValue(0);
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

    /** A second encounter's own vex, standing in this charge's corridor. */
    private static Mob foreignSpawn(double dx, double dz) {
        Mob mob = spawn(EntityType.VEX, 3.5D + dx, 0.5D + dz);
        mob.getAttribute(Attributes.MAX_HEALTH).setBaseValue(100);
        mob.setHealth(100);
        return mob;
    }

    private static boolean startBattle() {
        ServerPackets.startCapture();
        com.tactical.neoforge.battle.BattleManager.reset();
        require(com.tactical.neoforge.battle.BattleManager.start(owner, true),
                "the charge encounter starts (owner already in " + com.tactical.neoforge.battle.BattleManager.findFor(
                        owner.getUUID()) + ", active=" + com.tactical.neoforge.battle.BattleManager.active().size()
                        + ", radius=" + com.tactical.neoforge.battle.BattleManager.zoneRadius() + ")");
        battle = com.tactical.neoforge.battle.BattleManager.current();
        require(battle != null, "the charge encounter is the live one" + diagnostics());
        if (vex != null) {
            require(battle.participants().contains(vex), "the vex is a real participant: roster "
                    + battle.participants().stream().map(VexChargeSelfTest::describe).toList());
            require(vex.isNoAi(), "the encounter really holds the vex's own AI");
        }
        owner.setHealth(owner.getMaxHealth());
        owner.invulnerableTime = 0;
        return battle.isPlayerTurnNow();
    }

    private static void reportAndFinish(MinecraftServer server) {
        enabled = false;
        Tactical.LOGGER.info("[Tactical] VEX CHARGE SELFTEST PASSED: one real native charge launched in the vex's own "
                + "turn, the first legal real displacement and the frozen price in the same server tick, exactly one "
                + "real native contact that really hurt the member, an authoritative exclusive landing point after the "
                + "contact, the one hand-back proved by the turn epoch, a walled channel that is never charged for, an "
                + "unaffordable quote that spends nothing, a real body entering the corridor after take-off that stops "
                + "the flight without refunding it, a locked opponent leaving mid flight that stops it on the same "
                + "terms, and a second live encounter whose own unit never shared this charge's box, never took damage "
                + "and never lost AP");
        finish(server);
    }

    private static void finish(MinecraftServer server) {
        enabled = false;
        com.tactical.neoforge.battle.BattleManager.reset();
        battle = null;
        foreignBattle = null;
        if (vex != null && !vex.isRemoved()) vex.discard();
        if (otherVex != null && !otherVex.isRemoved()) otherVex.discard();
        for (Cow plug : plugs) if (plug != null && !plug.isRemoved()) plug.discard();
        plugs.clear();
        BattleEffects.clear();
        ServerPackets.stopCapture();
        for (ServerPlayer player : List.of(owner, other)) {
            if (player != null && !player.isRemoved()) {
                level.removePlayerImmediately(player, Entity.RemovalReason.DISCARDED);
            }
            if (partner != null && !partner.isRemoved()) {
                level.removePlayerImmediately(partner, Entity.RemovalReason.DISCARDED);
            }
        }
        TacticalConfig.INSTANCE.participantCap.set(capBefore);
        TacticalConfig.INSTANCE.zoneRadius.set(zoneBefore);
        if (shapeBefore != null) TacticalConfig.INSTANCE.zoneShape.set(shapeBefore);
        if (costBefore > 0) TacticalConfig.INSTANCE.vexChargeApCost.set(costBefore);
        for (BlockPos chunk : forced) level.setChunkForced(chunk.getX(), chunk.getZ(), false);
        forced.clear();
        server.halt(false);
    }

    private static boolean journalHas(String key) {
        java.util.List<ServerPlayer> recipients = new java.util.ArrayList<>();
        if (owner != null) recipients.add(owner);
        if (partner != null) recipients.add(partner);
        if (other != null) recipients.add(other);
        for (ServerPlayer recipient : recipients) {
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

    private static String diagnostics() {
        return " [tick=" + ticks + " stage=" + stage + " ap=" + apBefore + "->" + lowestAp + " contacts=" + contacts
                + " tookOff=" + tookOff + " epoch=" + epochAtLaunch + " vex=" + describe(vex) + " reason="
                + interruptReason + "]";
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
