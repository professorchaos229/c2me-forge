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

package com.ishland.c2me.rewrites.chunksystem.common.compat;

import com.ishland.c2me.rewrites.chunksystem.common.Config;

/**
 * The features step's lock radius as configured, with {@code -Dc2me.featuresLockRadius=N}
 * overriding the config for an experiment; and whether that means neighbours' features run
 * concurrently (radius 0).
 */
public final class VanillaWorldGenerationDelegateConfig {

    public static final int FEATURES_LOCK_RADIUS = Math.max(0, Math.min(2,
            Integer.getInteger("c2me.featuresLockRadius", (int) Math.max(0L, Math.min(2L, Config.featuresLockRadius)))));

    private VanillaWorldGenerationDelegateConfig() {
    }

    public static boolean concurrentFeatures() {
        return FEATURES_LOCK_RADIUS == 0;
    }
}
