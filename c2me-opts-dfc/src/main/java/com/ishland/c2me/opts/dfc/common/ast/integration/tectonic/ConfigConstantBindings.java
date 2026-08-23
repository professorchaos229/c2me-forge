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

package com.ishland.c2me.opts.dfc.common.ast.integration.tectonic;

import com.ishland.c2me.base.common.compat.LoaderUtil;
import com.ishland.c2me.opts.dfc.common.ast.AstEmitter;
import com.ishland.c2me.opts.dfc.common.ast.FrontendRegistry;
import com.ishland.c2me.opts.dfc.common.ast.misc.ConstantNode;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Compiles Tectonic's {@code ConfigConstant} density function.
 *
 * <p>Not present upstream. Tectonic ships four custom density functions and upstream binds
 * three of them; without this one, any density graph that reaches a {@code ConfigConstant}
 * cannot be compiled, and the whole graph silently falls back to the interpreted path. That is
 * exactly the failure mode worth avoiding, because it looks identical to acceleration that is
 * installed and simply not helping.
 *
 * <p>{@code ConfigConstant} is a record wrapping a single double read from Tectonic's config at
 * load time. Its value is fixed for the lifetime of the world, so it folds to a plain constant.
 */
public class ConfigConstantBindings {

    private static final Logger LOGGER = LoggerFactory.getLogger(ConfigConstantBindings.class);

    private static final Class<?> CLASS_ConfigConstant;
    private static final MethodHandle MH_value;
    private static final boolean AVAILABLE;

    static {
        Class<?> class_ConfigConstant = null;
        MethodHandle mh_value = null;
        boolean available = false;

        if (LoaderUtil.isModLoaded("tectonic")) {
            try {
                class_ConfigConstant = Class.forName("dev.worldgen.tectonic.worldgen.densityfunction.ConfigConstant");
                mh_value = MethodHandles.lookup().findVirtual(
                        class_ConfigConstant,
                        "value",
                        MethodType.methodType(double.class)
                );

                LOGGER.info("Bound to tectonic dev.worldgen.tectonic.worldgen.densityfunction.ConfigConstant");
                available = true;
            } catch (Throwable t) {
                LOGGER.warn("Failed to bind to tectonic dev.worldgen.tectonic.worldgen.densityfunction.ConfigConstant", t);
            }
        }

        CLASS_ConfigConstant = class_ConfigConstant;
        MH_value = mh_value;
        AVAILABLE = available;
    }

    @SuppressWarnings("unchecked")
    public static void register(FrontendRegistry<AstEmitter<? extends DensityFunction>> registry) {
        if (!AVAILABLE) return;

        registry.registerExactMatch((Class<? extends DensityFunction>) CLASS_ConfigConstant, function -> {
            try {
                return new ConstantNode((double) MH_value.invoke(function));
            } catch (Throwable e) {
                throw new RuntimeException(e);
            }
        });
    }
}
