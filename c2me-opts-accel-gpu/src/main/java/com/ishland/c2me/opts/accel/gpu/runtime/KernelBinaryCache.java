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

package com.ishland.c2me.opts.accel.gpu.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;

/**
 * Compiled kernels, kept on disk between sessions.
 *
 * <p>Building the overworld terrain kernel takes about 700 ms of driver time, every world load,
 * for a result that does not change. This is worth having specifically because the generated
 * source was designed not to embed the world: noise state travels in uploaded buffers rather
 * than as literals, so one cached binary serves every seed, and only a genuine change to the
 * density functions or to this module's code generation invalidates it.
 *
 * <h2>What the key has to cover</h2>
 *
 * <p>An OpenCL binary is not portable. It is specific to the device, and on AMD it is specific to
 * the driver build as well -- feeding a stale one to a newer driver fails at best. The key is
 * therefore the device name, its OpenCL version, the driver version, the build options and the
 * full source. Anything that could change the compiled result changes the file name.
 *
 * <p>Every failure here is non-fatal by construction: a missing, truncated, corrupt or rejected
 * binary simply means compiling from source, which is what would have happened anyway. Nothing
 * in this class can make the module produce different terrain -- the binary either is the
 * program that was compiled from that exact source, or it is not loaded.
 */
public final class KernelBinaryCache {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /** Off switch, for when a driver's binaries turn out to be less stable than advertised. */
    public static final boolean ENABLED = !Boolean.getBoolean("c2me.gpu.noBinaryCache");

    private static volatile Path directory;
    private static volatile boolean unavailable;

    private KernelBinaryCache() {
    }

    /**
     * Where binaries live, or null if there is nowhere to put them.
     *
     * <p>Under the config directory rather than the game directory so it travels with the
     * instance, and in a directory of its own so it is obvious what may be deleted.
     */
    private static Path directory() {
        if (unavailable) return null;
        Path existing = directory;
        if (existing != null) return existing;
        synchronized (KernelBinaryCache.class) {
            if (directory != null) return directory;
            try {
                // Null outside a Forge launch -- the standalone benchmark runs without FML, and
                // there is nothing wrong with that. Caching kernels is an optimisation, so the
                // absence of somewhere to put them is worth one line, not a stack trace.
                Path config = com.ishland.c2me.base.common.compat.LoaderUtil.getConfigDir();
                if (config == null) {
                    LOGGER.info("No config directory (running outside the game); kernels will be "
                            + "compiled fresh");
                    unavailable = true;
                    return null;
                }
                Path dir = config.resolve("c2me-gpu-kernels");
                Files.createDirectories(dir);
                directory = dir;
                return dir;
            } catch (Throwable t) {
                LOGGER.warn("No usable kernel cache directory; kernels will be compiled every "
                        + "time this game starts", t);
                unavailable = true;
                return null;
            }
        }
    }

    /** File name for this exact combination of device, driver, options and source. */
    static Path fileFor(String deviceKey, String options, String source) {
        Path dir = directory();
        if (dir == null) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(deviceKey.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(String.valueOf(options).getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(source.getBytes(StandardCharsets.UTF_8));
            StringBuilder name = new StringBuilder(64);
            for (byte b : digest.digest()) {
                name.append(Character.forDigit((b >> 4) & 0xF, 16));
                name.append(Character.forDigit(b & 0xF, 16));
            }
            return dir.resolve(name + ".clbin");
        } catch (Throwable t) {
            return null;
        }
    }

    static byte[] read(Path file) {
        if (file == null || !ENABLED) return null;
        try {
            return Files.exists(file) ? Files.readAllBytes(file) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Writes a binary, via a temporary file so a crash mid-write cannot leave a half-written one
     * that a later session would try to load.
     */
    static void write(Path file, byte[] binary) {
        if (file == null || binary == null || binary.length == 0 || !ENABLED) return;
        try {
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(temp, binary);
            Files.move(temp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable t) {
            LOGGER.debug("Could not store a compiled kernel; it will be rebuilt next time", t);
        }
    }

    /** Discards a binary the driver refused, so the next session does not retry it. */
    static void discard(Path file) {
        if (file == null) return;
        try {
            Files.deleteIfExists(file);
        } catch (Throwable ignored) {
            // The rebuild has already happened; a stale file is a wasted read, not a problem.
        }
    }
}
