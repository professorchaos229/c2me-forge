/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2026 Sebastian Frenz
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

package com.ishland.c2me.rewrites.chunksystem.mixin.debug;

import net.minecraft.util.ThreadingDetector;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * DIAGNOSTIC ONLY, and deliberately unsafe when applied. Turns vanilla's threading detector
 * into a no-op so that {@code -Dc2me.unsafeLockRadius=0} can run a whole region instead of
 * throwing out of the first two feature steps that write one chunk at once.
 *
 * <p>The point is a number that was never obtained: what generation costs with the worldgen
 * locks gone. The detector is the only thing that makes concurrent writes to a chunk's block
 * storage fail loudly; without it they silently race, so a world generated this way is not a
 * world, it is a timing. If the wall clock does not move with the locks gone, no scheme for
 * loosening them can pay and the question closes without a design; if it does, the number bounds
 * what any scheme can recover and what it is worth risking at the edges for.
 *
 * <p>Applied only with {@code -Dc2me.unsafeIgnoreThreadingDetector=true}, which the mixin plugin
 * checks; never on a world anyone keeps.
 */
@Mixin(ThreadingDetector.class)
public class MixinThreadingDetectorUnsafe {

    @Inject(method = "checkAndLock", at = @At("HEAD"), cancellable = true)
    private void c2me$skipLock(CallbackInfo ci) {
        ci.cancel();
    }

    @Inject(method = "checkAndUnlock", at = @At("HEAD"), cancellable = true)
    private void c2me$skipUnlock(CallbackInfo ci) {
        ci.cancel();
    }
}
