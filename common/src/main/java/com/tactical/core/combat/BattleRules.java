package com.tactical.core.combat;

/** Shared tuning constants for the battle ruleset. */
public final class BattleRules {

    public static final int ZONE_RADIUS = 24;
    public static final int ZONE_HEIGHT = 16;
    public static final int PARTICIPANT_CAP = 16;

    public static final int BOW_COST = 15;
    public static final int CROSSBOW_COST = 20;
    /**
     * Base price of one blaze fireball salvo: the mod's own design value, not a vanilla fact.
     *
     * <p>A blaze fires up to three native fireballs in one own turn, but they are one main action, so the
     * price is one salvo price and never a per-projectile price.</p>
     */
    public static final int BLAZE_VOLLEY_COST = 20;
    /**
     * Base price of one drowned trident throw: this ruleset's value, not a vanilla fact.
     *
     * <p>Vanilla fires its trident on a fixed 40 tick interval; a turn-based encounter maps that interval to
     * "once per own turn", and one throw is one main action, so it shares the same successful-action
     * surcharge as every other main action.</p>
     */
    public static final int DROWNED_TRIDENT_COST = 20;
    /**
     * Base price of one enderman teleport: this ruleset's value, not a vanilla fact.
     *
     * <p>Vanilla's enderman teleports for free whenever it is hurt or lost; an encounter prices one real native
     * teleport as a main action, so the same successful-action surcharge applies. A reaction teleport pays the
     * same base price out of the unit's own AP and never counts as a main action.</p>
     */
    public static final int ENDERMAN_TELEPORT_COST = 20;
    /** How far a teleport search looks from the unit, in blocks of real distance. */
    public static final double ENDERMAN_TELEPORT_RANGE = 8.0D;
    /** Bounded candidate columns per teleport search, so one action is never a zone scan. */
    public static final int ENDERMAN_TELEPORT_CANDIDATES = 32;
    /** Bounded candidates per single hurt, shared by every one of the native attempts it drives. */
    public static final int ENDERMAN_HURT_CANDIDATES = 16;
    /** Hard cap on native teleport attempts for one hurt, shared result and all. */
    public static final int ENDERMAN_NATIVE_CALLS = 64;
    /** Below this real distance the unit walks instead of teleporting, unless the environment forces it out. */
    public static final double ENDERMAN_SHORT_RANGE = 6.0D;
    /**
     * Base price of one short leap: this ruleset's value, not a vanilla fact.
     *
     * <p>Vanilla's leap goal is free and randomly scheduled; an encounter spends one main action on it, so it
     * shares the same successful-action surcharge as every other main action. At the default prices a spider
     * that has not acted yet pays 10 for the leap and then the ordinary 13 for the follow-up bite.</p>
     */
    public static final int SPIDER_LEAP_COST = 10;
    /** The fixed animation length of one short leap, in server ticks. */
    public static final int SPIDER_LEAP_TICKS = 12;
    /**
     * Base price of one guardian beam: this ruleset's value, not a vanilla fact.
     *
     * <p>The swim budget reserves the quoted price of this main action. The beam freezes that quote with the
     * shared successful-action surcharge and charges it exactly once when a native hit succeeds; two refused
     * native parts leave both the AP pool and the paid-action count untouched.</p>
     */
    public static final int GUARDIAN_BEAM_COST = 20;
    /** Base AP for one accepted Evoker fang cast, regardless of the number of fangs. */
    public static final int EVOKER_FANGS_COST = 20;
    /** Horizontal targeting limit, from the last native fang at 16 × 1.25 blocks. */
    public static final double EVOKER_FANGS_RANGE = 20.0D;
    /**
     * Base AP for one vex summon batch, regardless of how many of the three native candidates really joined.
     *
     * <p>Vanilla's own summon spell creates up to three vexes from one cast and pays one gesture, so the price
     * belongs to the batch: at least one registered child owes it exactly once, and a release every candidate of
     * which was refused owes nothing. The number is this ruleset's value, not a vanilla fact.</p>
     */
    public static final int EVOKER_SUMMON_VEX_COST = 30;
    /**
     * How many living summons one evoker may hold in this encounter at once.
     *
     * <p>This is vanilla's own batch size, used as this ruleset's per-parent ceiling: one cast is one batch, so an
     * encounter never stacks a second batch on a body that still has three children standing.</p>
     */
    public static final int EVOKER_SUMMON_VEX_BATCH = 3;
    /**
     * Base price of one vex charge: this ruleset's value, not a vanilla fact.
     *
     * <p>Vanilla's charge goal is free and randomly scheduled; an encounter spends one main action on it, so it
     * shares the same successful-action surcharge as every other main action. The price belongs to the one
     * take-off: the first legal real displacement in a server tick commits it, and an interruption later in the
     * flight never refunds it - while a charge refused before it left its own feet owes nothing.</p>
     */
    public static final int VEX_CHARGE_COST = 15;

    /** The native band a charge is really chosen in: the opponent is further than this many blocks away. */
    public static final double VEX_CHARGE_MIN_RANGE = 2.0D;

    /** Maximum range of a tactical charge, in blocks from the starting feet. */
    public static final double VEX_CHARGE_MAX_RANGE = 8.0D;

    /** Maximum duration of a tactical charge, in server ticks. */
    public static final int VEX_CHARGE_MAX_TICKS = 40;

    public static final int FLEE_COST = 50;

    public static final int FLEE_IMMUNITY_TICKS = 200;

    public static final double FLEE_BASE_CHANCE = 0.5D;
    public static final double FLEE_SPEED_BONUS = 2.0D;
    public static final double FLEE_PER_ENEMY_PENALTY = 0.05D;

    private BattleRules() {
    }
}
