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

package com.ishland.c2me.base.common.compat;

import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.forgespi.language.IModInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * The Forge side of everything upstream reaches {@code FabricLoader} for.
 *
 * <p>Kept in one place so the rest of the port never has to care which loader it is on.
 */
public final class LoaderUtil {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME LoaderUtil");

    private LoaderUtil() {
    }

    /** The game directory: FabricLoader.getGameDir() has no Forge counterpart but FMLPaths does. */
    public static Path getGameDir() {
        return FMLPaths.GAMEDIR.get();
    }

    /** The config directory, or null when running outside a Forge launch. */
    public static Path getConfigDir() {
        try {
            return FMLPaths.CONFIGDIR.get();
        } catch (Throwable t) {
            // FMLPaths is not initialised outside the game -- the standalone GPU benchmark, for
            // one. Callers treat null as "nowhere to cache", which is the truth.
            return null;
        }
    }

    public static boolean isModLoaded(String modId) {
        // ModList is null very early in startup; treat that as "not loaded" rather than throwing,
        // since these checks gate optional integrations.
        ModList list = ModList.get();
        return list != null && list.isLoaded(modId);
    }

    /** FabricLoader.isDevelopmentEnvironment(); Forge answers this through FMLLoader. */
    public static boolean isDevelopmentEnvironment() {
        return !FMLEnvironment.production;
    }

    public static boolean isClient() {
        return FMLEnvironment.dist.isClient();
    }

    public static List<IModInfo> getAllMods() {
        ModList list = ModList.get();
        return list == null ? List.of() : list.getMods();
    }

    public static Optional<IModInfo> getMod(String modId) {
        return getAllMods().stream().filter(info -> info.getModId().equals(modId)).findFirst();
    }

    public static String getModVersion(IModInfo info) {
        return info.getVersion().toString();
    }

    /**
     * Whether {@code modId} is present and its version satisfies {@code predicate}.
     *
     * <p>Upstream uses Fabric's version-predicate syntax here, but every call site in C2ME
     * passes {@code "*"}. Rather than half-implement that syntax against Forge's Maven
     * versioning and risk a wrong answer, anything other than {@code "*"} is treated as
     * matching and logged, so an unsupported predicate is visible instead of silent.
     */
    public static boolean isModLoadedMatching(String modId, String predicate) {
        Optional<IModInfo> mod = getMod(modId);
        if (mod.isEmpty()) return false;
        if (!"*".equals(predicate)) {
            LOGGER.warn("Unsupported version predicate '{}' for mod {}; treating as any version",
                    predicate, modId);
        }
        return true;
    }

    /**
     * Reads a mod-declared property, upstream's {@code fabric.mod.json} custom-value mechanism.
     *
     * <p>On Forge the equivalent is a {@code [modproperties.<modid>]} table in mods.toml, so a
     * mod declares an incompatibility as
     * {@code [modproperties.yourmod] "c2me:incompatibleConfig" = ["some.config.key"]}.
     */
    public static List<String> getModPropertyStringList(IModInfo info, String key) {
        Object value = info.getModProperties().get(key);
        if (value instanceof List<?> list) {
            return list.stream().filter(String.class::isInstance).map(String.class::cast).toList();
        }
        if (value instanceof String s) {
            return List.of(s);
        }
        return List.of();
    }
}
