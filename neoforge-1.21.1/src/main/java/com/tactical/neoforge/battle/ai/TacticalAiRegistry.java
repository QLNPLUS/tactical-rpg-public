package com.tactical.neoforge.battle.ai;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** Global factories only. Mutable adapter/entity state is owned by BattleAiSession. */
public final class TacticalAiRegistry {
    private record Registration(EntityType<?> type, Function<Mob, TacticalMobAi> factory) { }
    private static final Map<ResourceLocation, Registration> ADAPTERS = new HashMap<>();

    static {
        register(ResourceLocation.withDefaultNamespace("creeper"), EntityType.CREEPER,
                ignored -> new CreeperTacticalAi());
        register(ResourceLocation.withDefaultNamespace("skeleton"), EntityType.SKELETON,
                SkeletonTacticalAi::new);
        // Strays and bogged keep vanilla's own tipped arrow: the same bow adapter only chooses the cell.
        register(ResourceLocation.withDefaultNamespace("stray"), EntityType.STRAY,
                SkeletonTacticalAi::new);
        register(ResourceLocation.withDefaultNamespace("bogged"), EntityType.BOGGED,
                SkeletonTacticalAi::new);
        register(ResourceLocation.withDefaultNamespace("pillager"), EntityType.PILLAGER,
                PillagerTacticalAi::new);
        // A witch drinks for herself and throws a real bottle; she never borrows a bow to imitate a potion.
        register(ResourceLocation.withDefaultNamespace("witch"), EntityType.WITCH,
                ignored -> new WitchTacticalAi());
        // The vindicator keeps the vanilla axe and the vanilla swing; only its route may use a wooden door.
        register(ResourceLocation.withDefaultNamespace("vindicator"), EntityType.VINDICATOR,
                ignored -> new VindicatorTacticalAi());
        register(ResourceLocation.withDefaultNamespace("phantom"), EntityType.PHANTOM,
                ignored -> new PhantomTacticalAi());
        // Exact type only: a blaze is the one caster that fires its own native small fireballs, and no other
        // monster may inherit that adapter by sharing a superclass.
        register(ResourceLocation.withDefaultNamespace("blaze"), EntityType.BLAZE,
                ignored -> new BlazeTacticalAi());
        // Exact type only: a drowned is the one actor with a native trident throw and real water movement,
        // and no husk, zombie or other swimmer may inherit either by sharing a superclass.
        register(ResourceLocation.withDefaultNamespace("drowned"), EntityType.DROWNED,
                DrownedTacticalAi::new);
        // Exact type only: a shulker, a wild enderman or any teleporting mod entity must not inherit the priced
        // teleport, the reaction budget or the water-escape behaviour by sharing a superclass.
        register(ResourceLocation.withDefaultNamespace("enderman"), EntityType.ENDERMAN,
                EndermanTacticalAi::new);
        // Exact type only, and one registration each: a spider may hold a real wall and a cave spider is narrow
        // enough to pass a one-block gap the wide one cannot, so neither may inherit the other by superclass.
        register(ResourceLocation.withDefaultNamespace("spider"), EntityType.SPIDER,
                ignored -> new SpiderTacticalAi());
        register(ResourceLocation.withDefaultNamespace("cave_spider"), EntityType.CAVE_SPIDER,
                ignored -> new SpiderTacticalAi());
        // Exact type only, and one registration each: a slime and a magma cube share vanilla's body and split,
        // but a tiny slime cannot damage anything while a tiny magma cube can, and a magma cube is fire immune
        // and jumps higher. Neither may inherit the other's answer by sharing a superclass, and no other slime
        // subclass, mod slime or scaled entity gains these tactics.
        register(ResourceLocation.withDefaultNamespace("slime"), EntityType.SLIME,
                ignored -> new SlimeTacticalAi());
        register(ResourceLocation.withDefaultNamespace("magma_cube"), EntityType.MAGMA_CUBE,
                ignored -> new SlimeTacticalAi());
        // Exact type only, and one registration each: a guardian and an elder guardian share vanilla's class but
        // not its body, its charge or its near gate - a 1.9975 block elder cannot pass a one-block water tunnel a
        // 0.85 block guardian fits, its native charge is 60 instead of 80 ticks, and it alone may fire from close
        // range. Neither may inherit the other's answer, and no other swimmer gains either by sharing a
        // superclass.
        // Exact type only: a shulker is glued to a face of its own block, its shell opens along that axis and it
        // never walks, so no other golem and no mob sharing a superclass may inherit its attachment, its native
        // bullet or its relocation.
        register(ResourceLocation.withDefaultNamespace("shulker"), EntityType.SHULKER, ShulkerTacticalAi::new);
        // Exact type only: a breeze is the one body whose only attack is a native wind charge and whose only
        // manoeuvre is a native long jump. No other monster, and no mob sharing a superclass, may inherit either.
        register(ResourceLocation.withDefaultNamespace("breeze"), EntityType.BREEZE, BreezeTacticalAi::new);
        register(ResourceLocation.withDefaultNamespace("guardian"), EntityType.GUARDIAN,
                ignored -> new GuardianTacticalAi());
        register(ResourceLocation.withDefaultNamespace("elder_guardian"), EntityType.ELDER_GUARDIAN,
                ignored -> new GuardianTacticalAi());
        register(ResourceLocation.withDefaultNamespace("evoker"), EntityType.EVOKER,
                ignored -> new EvokerTacticalAi());
        // Exact type only: a vex is the one body whose own charge attack is a real native flight with a native
        // contact check, and no other monster may inherit it by sharing a superclass.
        register(ResourceLocation.withDefaultNamespace("vex"), EntityType.VEX, ignored -> new VexTacticalAi());
    }

    private TacticalAiRegistry() { }

    /** Register during common setup. An id must name exactly the supplied vanilla/mod entity type. */
    public static synchronized void register(ResourceLocation id, EntityType<?> type,
                                             Function<Mob, TacticalMobAi> factory) {
        Objects.requireNonNull(id, "entity type id");
        Objects.requireNonNull(type, "entity type");
        Objects.requireNonNull(factory, "adapter factory");
        EntityType<?> registered = BuiltInRegistries.ENTITY_TYPE.getOptional(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown entity type: " + id));
        if (registered != type) throw new IllegalArgumentException("Entity type/id mismatch: " + id);
        if (ADAPTERS.putIfAbsent(id, new Registration(type, factory)) != null) {
            throw new IllegalStateException("Duplicate tactical AI adapter: " + id);
        }
    }

    public static synchronized TacticalMobAi create(Mob actor) {
        Objects.requireNonNull(actor, "actor");
        ResourceLocation id = BuiltInRegistries.ENTITY_TYPE.getKey(actor.getType());
        Registration registration = ADAPTERS.get(id);
        if (registration == null) return new GenericMeleeAi();
        if (registration.type != actor.getType()) throw new IllegalStateException("Unregistered actor type: " + id);
        return Objects.requireNonNull(registration.factory.apply(actor), "Adapter factory returned null: " + id);
    }
}
