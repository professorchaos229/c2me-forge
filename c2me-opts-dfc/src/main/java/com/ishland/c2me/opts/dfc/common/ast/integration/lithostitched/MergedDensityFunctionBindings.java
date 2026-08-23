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

package com.ishland.c2me.opts.dfc.common.ast.integration.lithostitched;

import com.ishland.c2me.base.common.compat.LoaderUtil;
import com.ishland.c2me.opts.dfc.common.ast.AstEmitter;
import com.ishland.c2me.opts.dfc.common.ast.FrontendRegistry;
import com.ishland.c2me.opts.dfc.common.ast.McToAst;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Compiles lithostitched's {@code MergedDensityFunction}.
 *
 * <p>Every other lithostitched binding in this package targets the package layout of the
 * 1.21-era mod ({@code ...impl.worldgen.densityfunction.*}). The Forge 1.20.1 build (1.4.11)
 * has an entirely different layout and only four density functions, so those bindings all
 * self-disable here. This one covers the single 1.20.1 type that can appear in a finished
 * noise router; the other three are markers that lithostitched resolves away while applying
 * worldgen modifiers.
 *
 * <p>{@code MergedDensityFunction} is a record of (original, wrapped, full) whose value is
 * simply {@code full} -- the other two are kept for the modifier machinery to inspect. So it
 * compiles to whatever {@code full} compiles to, and costs nothing at runtime.
 */
public class MergedDensityFunctionBindings {

    private static final Logger LOGGER = LoggerFactory.getLogger(MergedDensityFunctionBindings.class);

    private static final Class<?> CLASS_Merged;
    private static final MethodHandle MH_full;
    private static final boolean AVAILABLE;

    static {
        Class<?> class_merged = null;
        MethodHandle mh_full = null;
        boolean available = false;

        if (LoaderUtil.isModLoaded("lithostitched")) {
            try {
                class_merged = Class.forName(
                        "dev.worldgen.lithostitched.worldgen.densityfunction.MergedDensityFunction");
                mh_full = MethodHandles.lookup().findVirtual(
                        class_merged, "full", MethodType.methodType(DensityFunction.class));

                LOGGER.info("Bound to lithostitched MergedDensityFunction");
                available = true;
            } catch (ClassNotFoundException e) {
                // Expected on 1.21-era lithostitched, which has no such class.
                LOGGER.debug("lithostitched MergedDensityFunction not present", e);
            } catch (Throwable t) {
                LOGGER.warn("Failed to bind to lithostitched MergedDensityFunction", t);
            }
        }

        CLASS_Merged = class_merged;
        MH_full = mh_full;
        AVAILABLE = available;
    }

    @SuppressWarnings("unchecked")
    public static void register(FrontendRegistry<AstEmitter<? extends DensityFunction>> registry) {
        if (!AVAILABLE) return;

        registry.registerExactMatch((Class<? extends DensityFunction>) CLASS_Merged, function -> {
            try {
                return McToAst.toAst((DensityFunction) MH_full.invoke(function));
            } catch (Throwable e) {
                throw new RuntimeException(e);
            }
        });
    }
}
