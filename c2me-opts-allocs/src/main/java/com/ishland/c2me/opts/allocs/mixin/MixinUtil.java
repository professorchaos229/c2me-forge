/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2021-2026 ishland
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package com.ishland.c2me.opts.allocs.mixin;

import com.ibm.asyncutil.util.Combinators;
import net.minecraft.Util;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

@Mixin(Util.class)
public abstract class MixinUtil {

    /*
     * Upstream overwrites three future combinators here. Only two are carried over, and not the
     * ones the names suggest.
     *
     * Yarn's combine/combineSafe/combineCancellable are Mojang's
     * sequence/sequenceFailFast/sequenceFailFastAndCancel, but the *contracts* do not line up
     * with upstream's bodies. combineSafe is a plain Combinators.collect, which waits for every
     * stage; 1.20.1's sequenceFailFast must abandon the rest on the first failure. Carrying the
     * mapping across by name would have quietly removed fail-fast from a method whose entire
     * purpose is fail-fast, and worldgen depends on it: a chunk step that has already failed
     * would keep its siblings running.
     *
     * So the fail-fast body -- collect, plus completing the result exceptionally as soon as any
     * input fails -- is used for sequenceFailFast, and the cancelling variant for
     * sequenceFailFastAndCancel. Vanilla's plain sequence() is left alone. It is already
     * allocation-light (allOf over an array, then a stream), and it is the one method here whose
     * contract is "wait for all", which no upstream body provides.
     */

    /**
     * @author ishland
     * @reason avoid the per-future allocations in vanilla's fallibleSequence
     */
    @Overwrite
    public static <V> CompletableFuture<List<V>> sequenceFailFast(List<? extends CompletableFuture<? extends V>> futures) {
        return c2me$collectFailFast(futures, false);
    }

    /**
     * @author ishland
     * @reason avoid the per-future allocations in vanilla's fallibleSequence
     */
    @Overwrite
    public static <V> CompletableFuture<List<V>> sequenceFailFastAndCancel(List<? extends CompletableFuture<? extends V>> futures) {
        return c2me$collectFailFast(futures, true);
    }

    @Unique
    private static <V> CompletableFuture<List<V>> c2me$collectFailFast(
            List<? extends CompletableFuture<? extends V>> futures, boolean cancelOnFailure) {
        // The wildcard is only ever read from, so narrowing it is safe and saves copying the
        // list purely to satisfy Combinators' signature.
        @SuppressWarnings("unchecked")
        final List<CompletableFuture<V>> typed = (List<CompletableFuture<V>>) (List<?>) futures;
        final CompletableFuture<List<V>> future =
                Combinators.collect(typed, Collectors.<V>toList()).toCompletableFuture();
        final BiConsumer<V, Throwable> action = (v, throwable) -> {
            if (throwable != null && future.completeExceptionally(throwable) && cancelOnFailure) {
                for (CompletableFuture<V> sibling : typed) {
                    sibling.cancel(true);
                }
            }
        };
        for (CompletableFuture<V> completableFuture : typed) {
            completableFuture.whenComplete(action);
        }
        return future;
    }

}
