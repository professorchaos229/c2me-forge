package com.ishland.c2me.opts.worldgen.vanilla.mixin.height_cache;

import com.ishland.c2me.opts.worldgen.vanilla.common.Config;
import it.unimi.dsi.fastutil.longs.Long2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import org.apache.commons.lang3.mutable.MutableObject;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;
import java.util.OptionalInt;
import java.util.function.Predicate;

/**
 * Remembers terrain-height queries, which structure placement asks over and over.
 *
 * <h2>Why</h2>
 *
 * <p>Sampling profiles of a 1024-chunk run put <b>26.6% of all worldgen CPU</b> inside
 * {@code iterateNoiseColumn} reached from structure placement -- more density evaluation than the
 * {@code noise} step itself does. Finding the ground means walking a column and computing each
 * block's state, and because the height predicate asks "is this opaque", the aquifer has to run
 * too: water is not opaque, so its fluid computation changes the answer. 82% of the noise sampling
 * under {@code createStructures} is inside {@code Aquifer.computeFluid} for exactly that reason.
 *
 * <p>So the work cannot be skipped. It can be reused: 238 structure sets are tested against the
 * same chunk, and the ones that ask about a position ask about the same few positions. Measured
 * before building this, with a counter modelling a 64-entry per-thread cache: 15737 queries, of
 * which <b>61.3% repeated one the same thread had just answered</b>.
 *
 * <h2>Why it cannot change generation</h2>
 *
 * <p>{@code iterateNoiseColumn} is a pure function of the column position, the height predicate,
 * the level's build limits and the world's {@link RandomState}. It reads no mutable state and
 * writes none. Memoising a pure function returns what recomputing it would have returned, so the
 * only way this changes a result is by keying it wrongly -- which is what the scoping below is
 * for:
 *
 * <ul>
 *   <li>the cache lives on the <b>generator instance</b>, so two dimensions with different noise
 *       settings cannot share an entry, and a world reload starts a fresh one;</li>
 *   <li>it is keyed by <b>predicate identity</b>, so {@code WORLD_SURFACE_WG} and
 *       {@code OCEAN_FLOOR_WG} asking about one column stay separate. Vanilla passes
 *       {@code Heightmap.Types.isOpaque()}, a field held per enum constant, so the identity is
 *       stable across calls;</li>
 *   <li>it is <b>per thread</b>, so there is no sharing to synchronise and no visibility question;
 *       the cost is a lower hit rate than a shared cache, which the measurement above already
 *       accounts for.</li>
 * </ul>
 *
 * <p>Only the {@code getBaseHeight} path is cached. The other caller, {@code getBaseColumn}, hands
 * in a {@code MutableObject} to be filled with the whole column; its result is not the return
 * value, so it is left alone rather than reasoned about.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class MixinNoiseBasedChunkGeneratorHeightCache {

    /** Absent from the cache. Outside any possible build height, so it cannot be a real answer. */
    @Unique
    private static final int C2ME$ABSENT = Integer.MIN_VALUE;

    /** Cached, and the answer was {@link OptionalInt#empty()} -- no opaque block in the column. */
    @Unique
    private static final int C2ME$EMPTY = Integer.MIN_VALUE + 1;

    /** Entries per predicate per thread. A chunk's structure queries cluster far below this. */
    @Unique
    private static final int C2ME$CAPACITY = 256;

    @Unique
    private final ThreadLocal<Map<Predicate<BlockState>, Long2IntLinkedOpenHashMap>>
            c2me$heightCache = ThreadLocal.withInitial(Reference2ObjectOpenHashMap::new);

    @Unique
    private static long c2me$key(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    @Unique
    private Long2IntLinkedOpenHashMap c2me$cacheFor(Predicate<BlockState> predicate) {
        return this.c2me$heightCache.get().computeIfAbsent(predicate, unused -> {
            Long2IntLinkedOpenHashMap map = new Long2IntLinkedOpenHashMap(C2ME$CAPACITY, 0.75f);
            map.defaultReturnValue(C2ME$ABSENT);
            return map;
        });
    }

    @Inject(method = "iterateNoiseColumn", at = @At("HEAD"), cancellable = true)
    private void c2me$readHeightCache(LevelHeightAccessor level, RandomState randomState,
                                      int x, int z, MutableObject<NoiseColumn> column,
                                      Predicate<BlockState> predicate,
                                      CallbackInfoReturnable<OptionalInt> cir) {
        if (!Config.cacheStructureHeightQueries) return;
        if (column != null || predicate == null) return;  // the getBaseColumn path; not ours

        // getAndMoveToLast keeps the map in least-recently-used order, so eviction below drops
        // the entry that has gone longest unused rather than the oldest one written.
        final int cached = this.c2me$cacheFor(predicate).getAndMoveToLast(c2me$key(x, z));
        if (cached == C2ME$ABSENT) return;
        cir.setReturnValue(cached == C2ME$EMPTY ? OptionalInt.empty() : OptionalInt.of(cached));
    }

    @Inject(method = "iterateNoiseColumn", at = @At("RETURN"))
    private void c2me$writeHeightCache(LevelHeightAccessor level, RandomState randomState,
                                       int x, int z, MutableObject<NoiseColumn> column,
                                       Predicate<BlockState> predicate,
                                       CallbackInfoReturnable<OptionalInt> cir) {
        if (!Config.cacheStructureHeightQueries) return;
        if (column != null || predicate == null) return;

        // Not reached on a cache hit: the HEAD injection returns before the body runs, so this
        // never rewrites an entry it just read.
        final OptionalInt result = cir.getReturnValue();
        final Long2IntLinkedOpenHashMap cache = this.c2me$cacheFor(predicate);
        cache.put(c2me$key(x, z), result.isPresent() ? result.getAsInt() : C2ME$EMPTY);
        while (cache.size() > C2ME$CAPACITY) {
            cache.removeFirstInt();
        }
    }
}
