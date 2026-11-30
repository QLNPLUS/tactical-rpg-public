package com.tactical.neoforge.battle.ai;

import com.tactical.core.grid.GridPos;
import com.tactical.neoforge.battle.SpiderSurface;
import com.tactical.neoforge.skill.SkillTarget;
import net.minecraft.resources.ResourceLocation;

import java.util.List;
import java.util.Objects;

/** An intent, not a callback: roster mutation and skill cost/effects resolve on the server. */
public record AiAction(Kind kind, List<GridPos> path, int attackIndex,
                       ResourceLocation skill, SkillTarget skillTarget, WitchBrew brew,
                       DoorRoutePlanner.Door door, List<SpiderSurface.Node> surface,
                       List<com.tactical.neoforge.battle.SlimeGround.Node> hop,
                       List<com.tactical.neoforge.battle.GuardianMovement.Node> swim) {
    public enum Kind {
        MOVE, DIVE, MELEE, RANGED, SKILL, PREPARE_EXPLOSION, DETONATE, END_TURN,
        /** Drink one self-brew; ends the own turn and starts the shared drink cooldown. */
        DRINK_POTION,
        /** Throw one brew at the locked opponent; the real splash potion is created on the server. */
        THROW_POTION,
        /**
         * Throw the trident this actor really holds in its hands at the locked opponent.
         *
         * <p>Deliberately its own kind and not {@code RANGED}: a trident is not a bow or a crossbow, it has no
         * ammunition, no charge and no reload, and its flight is the thrown projectile's own. Routing it
         * through the bow path would price it against a bow and validate it against an arrow.</p>
         */
        THROW_TRIDENT,
        /**
         * One blaze salvo at the locked opponent: the vanilla charge and up to three native fireballs.
         *
         * <p>The intent carries nothing the server would trust - the opponent, the price and the geometry are
         * re-resolved from the same state that charges the action - so a stale plan cannot fire at a target the
         * turn never locked.</p>
         */
        FIREBALL_VOLLEY,
        /** Break one closed wooden door pair; ends the own turn and keeps the remaining AP. */
        BREAK_DOOR,
        /**
         * One native enderman teleport: a relocation, not an attack.
         *
         * <p>The intent carries no destination on purpose. Vanilla resolves the landing point inside its own
         * private {@code teleport(DDD)} - after the {@code EnderEntityEvent.Teleport} listeners had their say -
         * so a destination named here would be a plan the world may already have replaced. What the server
         * commits is the point the native entry really landed on, validated before the entity is moved.</p>
         */
        TELEPORT,
        /**
         * One surface route: cells that carry their own support surface, for a spider only.
         *
         * <p>Deliberately its own kind and not {@code MOVE}: a {@link GridPos} is a floor cell, and a body that
         * holds a wall needs the surface it holds as well. Flattening those nodes into plain cells would let a
         * stale plan confront the server with a route the wall underneath no longer supports. The server
         * re-validates every node and every leg against the live world, and charges per edge exactly as an
         * ordinary move does.</p>
         */
        SURFACE_MOVE,
        /**
         * One short leap: an arc from a real floor to a real floor, for a spider only.
         *
         * <p>Deliberately its own kind and never a {@code MOVE} with a long edge: the leap is not a surface
         * route, it has one fixed arc, one fixed animation and its own price. It carries no destination at all,
         * because the proposal is the encounter's own bounded answer - a payload here would let a stale plan
         * name a landing the live world has already refused. The server re-resolves the same cached proposal,
         * re-proves every frame of the arc and charges only when the body really left the ground.</p>
         */
        SPIDER_LEAP,
        /**
         * One hop route for the slime family: real ground nodes, one horizontal cell per edge.
         *
         * <p>Deliberately its own kind and never a {@code MOVE} with a plain path: a hop is an arc, and a body
         * that is 2.08 blocks wide and tall is not a point walking between cells. The nodes carry the feet the
         * body really holds, the server re-proves every edge and every frame against the live world, and the
         * price is the ordinary per-edge move price - the animation costs nothing extra.</p>
         */
        SLIME_HOP,
        /**
         * The one native contact this family really has: {@code dealDamage}, not a melee swing.
         *
         * <p>Deliberately its own kind: routing it through {@code MELEE} would price and validate it as a
         * generic swing, let a size-1 slime hit at one point of damage, and lose the native attack box that
         * really reaches across two cells for a large body.</p>
         */
        SLIME_CONTACT,
        /**
         * One swim route for the guardian family: real water nodes, one 3D neighbouring cell per edge.
         *
         * <p>Deliberately its own kind and never a plain {@code MOVE}: a {@link GridPos} is a floor cell, and a
         * guardian holds a point under water with fractional feet, an eye that has to stay submerged and a body
         * that is {@code 0.85} or {@code 1.9975} blocks wide. Flattening those nodes into cells would let a stale
         * plan name a position the water no longer covers. The server re-proves every node, every swept edge and
         * every animated frame against the live world, and charges per edge exactly as an ordinary move does.</p>
         */
        GUARDIAN_SWIM,
        /**
         * One native charged beam for the guardian family: that body's own attack goal, started and ticked once per
         * server tick until its two native hits settle.
         *
         * <p>Deliberately its own kind and never a {@code RANGED}: a guardian's attack is not a bow, has no
         * ammunition and no arrow, and its presentation is the native charge with the synched attack target and
         * event {@code 21}. Routing it through the bow path would price it against a bow and validate it against a
         * projectile that never exists. The intent carries nothing the server would trust - the opponent, the price
         * and every geometry gate are re-resolved from the same state that charges the action - so a stale plan can
         * never fire at a body this turn never locked.</p>
         */
        GUARDIAN_BEAM,
        /**
         * One native shulker bullet at the opponent this own turn locked.
         *
         * <p>Deliberately its own kind: the projectile is a real {@code ShulkerBullet} whose own tick curves it
         * around cover, whose own hit deals its native damage and its native levitation, and which can be destroyed
         * in flight. Routing it through {@code RANGED} would price it as a bow, validate it against an arrow and
         * pretend a straight line-of-sight shot is what it is. The intent carries no target and no vector - the
         * opponent, the axis, the price and every gate are re-resolved from the state that charges it.</p>
         */
        SHULKER_SHOT,
        /**
         * One native shulker relocation: a change of attachment, not an attack.
         *
         * <p>Like the enderman's relocation the intent carries no destination: vanilla resolves the landing point
         * inside its own private search, after the cancelable {@code EnderEntity} event had its say, so a point
         * named here could be one the world already replaced. What the encounter commits is where the body really
         * ended up, validated as a whole shulker attachment before anything is charged.</p>
         */
        SHULKER_TELEPORT,
        /**
         * One native breeze wind charge at the opponent this own turn locked.
         *
         * <p>Deliberately its own kind and never a {@code RANGED}: the projectile is a real
         * {@code BreezeWindCharge} with the native origin, the native {@code 0.7} speed and the difficulty's own
         * spread, whose own burst carries vanilla's radius, falloff, exposure and resistance - none of which is a
         * bow, an arrow or a line-of-sight shot. The intent carries no target, no vector and no price: the
         * opponent, the facing decision, the price and every gate are re-resolved from the state that charges it,
         * after the native inhale, and nothing is charged unless the world really took the charge.</p>
         */
        BREEZE_SHOT,
        /**
         * One native breeze long jump: an arc from a real standing spot to a real standing spot.
         *
         * <p>Deliberately its own kind and never a {@code MOVE} with a longer edge: the jump is one fixed arc
         * solved by {@code LongJumpUtil} from the native angle list, it has one native animation and one price,
         * and it exists to buy a firing position. Like every other bounded proposal it carries no destination: the
         * encounter re-proves the same cached arc frame by frame and charges only when the body really left the
         * ground, so a stale plan can never name a landing the live world has already refused.</p>
         */
        BREEZE_JUMP,
        /** One native Evoker fang cast at the opponent locked for this turn. */
        EVOKER_FANGS,
        /**
         * One native Evoker vex summon: the vanilla gesture and whatever children its own spell really creates.
         *
         * <p>Deliberately its own kind and never a {@code SKILL}: the birth points, the difficulty roll, the owner,
         * the bound origin, the limited life and the three-child limit are all vanilla's own, and the encounter only
         * decides which of those real children it may take in. The intent carries nothing the server would trust -
         * the opponent, the price and every gate are re-resolved from the state that charges it - so a stale plan
         * can never summon on a body that has left the fight.</p>
         */
        EVOKER_SUMMON_VEX,
        /**
         * One vex charge: that body's own native charge attack, driven frame by frame.
         *
         * <p>Deliberately its own kind and never a {@code MOVE} or a {@code MELEE}: the charge is vanilla's own
         * {@code VexChargeAttackGoal} with its own wanted eye point, its own acceleration, its own charge pose and
         * sound and its own body-box intersection before {@code doHurtTarget}. The intent carries no destination,
         * no vector and no price - the opponent, the price and every geometry gate are re-resolved from the state
         * that charges it, so a stale plan can never launch a flight the live world already refuses.</p>
         */
        VEX_CHARGE
    }

    /** Preserve existing adapters' constructors. */
    public AiAction(Kind kind, List<GridPos> path) { this(kind, path, -1, null, null, null, null, null, null, null); }
    public AiAction(Kind kind, List<GridPos> path, int attackIndex) { this(kind, path, attackIndex, null, null, null, null, null, null, null); }
    public AiAction(Kind kind, List<GridPos> path, int attackIndex, ResourceLocation skill, SkillTarget skillTarget) {
        this(kind, path, attackIndex, skill, skillTarget, null, null, null, null, null);
    }
    public AiAction(Kind kind, List<GridPos> path, int attackIndex, ResourceLocation skill, SkillTarget skillTarget,
                    WitchBrew brew) {
        this(kind, path, attackIndex, skill, skillTarget, brew, null, null, null, null);
    }
    public AiAction(Kind kind, List<GridPos> path, int attackIndex, ResourceLocation skill, SkillTarget skillTarget,
                    WitchBrew brew, DoorRoutePlanner.Door door) {
        this(kind, path, attackIndex, skill, skillTarget, brew, door, null, null, null);
    }

    public AiAction {
        Objects.requireNonNull(kind, "kind");
        path = List.copyOf(path);
        surface = surface == null ? List.of() : List.copyOf(surface);
        hop = hop == null ? List.of() : List.copyOf(hop);
        swim = swim == null ? List.of() : List.copyOf(swim);
        boolean moving = kind == Kind.MOVE || kind == Kind.DIVE;
        if (moving == path.isEmpty()) throw new IllegalArgumentException("Only MOVE/DIVE have a non-empty path");
        if (kind == Kind.SURFACE_MOVE ? surface.isEmpty() || !path.isEmpty() : !surface.isEmpty()) {
            throw new IllegalArgumentException("Only SURFACE_MOVE carries a non-empty surface route, and it has no plain path");
        }
        if (kind == Kind.SLIME_HOP ? hop.isEmpty() || !path.isEmpty() : !hop.isEmpty()) {
            throw new IllegalArgumentException("Only SLIME_HOP carries a non-empty hop route, and it has no plain path");
        }
        if (kind == Kind.GUARDIAN_SWIM ? swim.isEmpty() || !path.isEmpty() : !swim.isEmpty()) {
            throw new IllegalArgumentException("Only GUARDIAN_SWIM carries a non-empty water route, and it has no plain path");
        }
        if (kind == Kind.DIVE ? attackIndex < 0 || attackIndex >= path.size() - 1 : attackIndex != -1) {
            throw new IllegalArgumentException("DIVE requires a zero-based attack index followed by a return path");
        }
        if (kind == Kind.SKILL) {
            Objects.requireNonNull(skill, "skill");
            Objects.requireNonNull(skillTarget, "skillTarget");
        } else if (skill != null || skillTarget != null) {
            throw new IllegalArgumentException("Only SKILL carries skill parameters");
        }
        // The brew is a typed payload, not a free-form callback: it may only appear on the two potion
        // actions, and those may only name a brew of the kind they can really perform.
        if (kind == Kind.DRINK_POTION) {
            if (brew == null || !brew.selfDrink()) {
                throw new IllegalArgumentException("DRINK_POTION carries one self-drink brew");
            }
        } else if (kind == Kind.THROW_POTION) {
            if (brew == null || !brew.thrown()) {
                throw new IllegalArgumentException("THROW_POTION carries one thrown brew");
            }
        } else if (brew != null) {
            throw new IllegalArgumentException("Only potion actions carry a brew");
        }
        // The door is the same kind of payload: one explicit pair, and only on the break action.
        if (kind == Kind.BREAK_DOOR) {
            if (door == null) throw new IllegalArgumentException("BREAK_DOOR carries exactly one door pair");
        } else if (door != null) {
            throw new IllegalArgumentException("Only BREAK_DOOR carries a door");
        }
    }

    public static AiAction move(List<GridPos> path) { return new AiAction(Kind.MOVE, path); }
    public static AiAction dive(List<GridPos> roundTrip, int attackIndex) {
        return new AiAction(Kind.DIVE, roundTrip, attackIndex);
    }
    public static AiAction skill(ResourceLocation id, SkillTarget target) {
        return new AiAction(Kind.SKILL, List.of(), -1, id, target, null);
    }
    /** One self-drink of an explicitly chosen brew; the server re-checks cooldown, price and effect. */
    public static AiAction drink(WitchBrew brew) {
        return new AiAction(Kind.DRINK_POTION, List.of(), -1, null, null, brew);
    }
    /** One thrown potion of an explicitly chosen brew, at the opponent this turn locked. */
    public static AiAction throwPotion(WitchBrew brew) {
        return new AiAction(Kind.THROW_POTION, List.of(), -1, null, null, brew);
    }
    /** Break exactly this closed door pair; the server re-checks the world, the protection and the price. */
    public static AiAction breakDoor(DoorRoutePlanner.Door door) {
        return new AiAction(Kind.BREAK_DOOR, List.of(), -1, null, null, null, door);
    }
    public static AiAction of(Kind kind) { return new AiAction(kind, List.of()); }
    public static AiAction endTurn() { return of(Kind.END_TURN); }
    /** One surface route (a spider's floor/wall nodes); the server owns every gate and every edge price. */
    public static AiAction surfaceMove(List<SpiderSurface.Node> route) {
        return new AiAction(Kind.SURFACE_MOVE, List.of(), -1, null, null, null, null, route, null, null);
    }
    /** One salvo at the opponent this own turn locked; the server owns charge, count and price. */
    public static AiAction fireballVolley() { return of(Kind.FIREBALL_VOLLEY); }
    /** One trident throw at the opponent this own turn locked; the server owns the real entity and its price. */
    public static AiAction throwTrident() { return of(Kind.THROW_TRIDENT); }
    /** One native teleport; the server owns the landing point, the price and every safety gate. */
    public static AiAction teleport() { return of(Kind.TELEPORT); }
    /** One short leap; the server owns the proposal, the arc, the price and every safety gate. */
    public static AiAction spiderLeap() { return of(Kind.SPIDER_LEAP); }
    /** One hop route for this family; the server owns the edges, the arcs, the price and every safety gate. */
    public static AiAction slimeHop(List<com.tactical.neoforge.battle.SlimeGround.Node> route) {
        return new AiAction(Kind.SLIME_HOP, List.of(), -1, null, null, null, null, null, route, null);
    }
    /** One water route for this family; the server owns every node, edge, frame, price and safety gate. */
    public static AiAction guardianSwim(List<com.tactical.neoforge.battle.GuardianMovement.Node> route) {
        return new AiAction(Kind.GUARDIAN_SWIM, List.of(), -1, null, null, null, null, null, null, route);
    }
    /** One native contact at the opponent this turn locked; the server owns every gate and the real hurt result. */
    public static AiAction slimeContact() { return of(Kind.SLIME_CONTACT); }
    /** One native charged beam at the opponent this turn locked; the server owns the goal, the price and the receipt. */
    public static AiAction guardianBeam() { return of(Kind.GUARDIAN_BEAM); }
    /** One native shulker relocation; the encounter owns the landing gate, the price and the commit. */
    public static AiAction shulkerTeleport() { return of(Kind.SHULKER_TELEPORT); }
    /** One native breeze wind charge at the opponent this turn locked; the encounter owns the whole commit. */
    public static AiAction breezeShot() { return of(Kind.BREEZE_SHOT); }
    /** One native breeze long jump; the encounter owns the arc, the price and every safety gate. */
    public static AiAction breezeJump() { return of(Kind.BREEZE_JUMP); }
    /** The server supplies the target, native goal and price when it starts the cast. */
    public static AiAction evokerFangs() { return of(Kind.EVOKER_FANGS); }
    /** The server supplies the target, native summon goal and price when it starts the summon. */
    public static AiAction evokerSummonVex() { return of(Kind.EVOKER_SUMMON_VEX); }
    /** The server supplies the target, native charge goal and price when it starts the charge. */
    public static AiAction vexCharge() { return of(Kind.VEX_CHARGE); }
}
