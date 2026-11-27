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

import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL;
import org.lwjgl.opencl.CL10;
import org.lwjgl.opencl.CL12;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * OpenCL platform and device discovery.
 *
 * <p>Selection is deliberately conservative. Worldgen runs in double precision, so a device
 * without {@code cl_khr_fp64} is not merely slower but wrong, and is rejected outright rather
 * than silently downgraded. Devices known to miscompile or to be slower than the CPU path are
 * skipped for the same reason: a GPU that produces different terrain, or that loses to the
 * CPU, is worse than no GPU at all.
 */
public final class CLDevices {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    private CLDevices() {
    }

    public record DeviceInfo(long platformId, long deviceId, String name, String vendor,
                             String version, boolean hasFp64, long globalMemBytes,
                             int computeUnits) {

        @Override
        public String toString() {
            return String.format(Locale.ROOT, "%s (%s, %s, %d CU, %d MiB, fp64=%s)",
                    this.name, this.vendor, this.version, this.computeUnits,
                    this.globalMemBytes / (1024 * 1024), this.hasFp64);
        }
    }

    /** Why a device was rejected, or null if it is usable. */
    public static String rejectionReason(DeviceInfo device) {
        if (!device.hasFp64()) {
            return "no cl_khr_fp64; Minecraft worldgen is double precision throughout and "
                    + "single precision would not match the CPU result";
        }
        String name = device.name().toLowerCase(Locale.ROOT);

        // AMD's proprietary driver miscompiles kernels of this size on GCN (gfx6-gfx9 and the
        // Ellesmere/Polaris line). This is a driver defect, not something the kernel can work
        // around, so those devices are skipped.
        if (name.startsWith("gfx6") || name.startsWith("gfx7")
                || name.startsWith("gfx8") || name.startsWith("gfx9")
                || name.equals("ellesmere")) {
            return "AMD GCN on the proprietary driver miscompiles kernels of this size";
        }
        return null;
    }

    /** Enumerates every OpenCL device the platform exposes, usable or not. */
    public static List<DeviceInfo> enumerate() {
        List<DeviceInfo> out = new ArrayList<>();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer count = stack.mallocInt(1);
            int err = CL10.clGetPlatformIDs(null, count);
            if (err != CL10.CL_SUCCESS || count.get(0) == 0) {
                LOGGER.info("No OpenCL platforms found (err={})", err);
                return out;
            }
            PointerBuffer platforms = stack.mallocPointer(count.get(0));
            CL10.clGetPlatformIDs(platforms, (IntBuffer) null);

            for (int p = 0; p < platforms.capacity(); p++) {
                long platform = platforms.get(p);
                IntBuffer devCount = stack.mallocInt(1);
                if (CL10.clGetDeviceIDs(platform, CL10.CL_DEVICE_TYPE_GPU, null, devCount) != CL10.CL_SUCCESS
                        || devCount.get(0) == 0) {
                    continue;
                }
                PointerBuffer devices = stack.mallocPointer(devCount.get(0));
                CL10.clGetDeviceIDs(platform, CL10.CL_DEVICE_TYPE_GPU, devices, (IntBuffer) null);

                for (int d = 0; d < devices.capacity(); d++) {
                    long device = devices.get(d);
                    String extensions = infoString(device, CL10.CL_DEVICE_EXTENSIONS);
                    out.add(new DeviceInfo(
                            platform,
                            device,
                            infoString(device, CL10.CL_DEVICE_NAME).trim(),
                            infoString(device, CL10.CL_DEVICE_VENDOR).trim(),
                            infoString(device, CL10.CL_DEVICE_VERSION).trim(),
                            extensions.contains("cl_khr_fp64"),
                            infoLong(device, CL10.CL_DEVICE_GLOBAL_MEM_SIZE),
                            infoInt(device, CL10.CL_DEVICE_MAX_COMPUTE_UNITS)));
                }
            }
        } catch (Throwable t) {
            LOGGER.warn("OpenCL device enumeration failed", t);
        }
        return out;
    }

    /**
     * Picks the device to use, or null if none is suitable.
     *
     * <p>Every rejection is logged at INFO. Silence here would be the worst outcome: the mod
     * would look installed and working while quietly doing nothing.
     */
    public static DeviceInfo select() {
        if (!isAvailable()) {
            LOGGER.info("OpenCL is not available on this system; GPU acceleration disabled");
            return null;
        }
        List<DeviceInfo> devices = enumerate();
        if (devices.isEmpty()) {
            LOGGER.info("No OpenCL GPU devices found; GPU acceleration disabled");
            return null;
        }
        String requested = System.getProperty("c2me.gpu.device", "").trim().toLowerCase(Locale.ROOT);
        DeviceInfo best = null;
        for (DeviceInfo device : devices) {
            if (!requested.isEmpty() && !device.name().toLowerCase(Locale.ROOT).contains(requested)) {
                continue;
            }
            String reason = rejectionReason(device);
            if (reason != null) {
                LOGGER.info("Skipping OpenCL device {}: {}", device, reason);
                continue;
            }
            // Prefer the device with the most compute units; a reasonable proxy for throughput
            // without benchmarking at startup.
            if (best == null || device.computeUnits() > best.computeUnits()) {
                best = device;
            }
        }
        if (best == null) {
            LOGGER.warn("Found {} OpenCL device(s) but none usable for device filter '{}'; GPU acceleration disabled",
                    devices.size(), requested);
        } else {
            LOGGER.info("Selected OpenCL device: {}", best);
        }
        return best;
    }

    /**
     * Whether an OpenCL ICD could be loaded at all.
     *
     * <p>The two ways this fails look the same from here and mean entirely different things:
     * the machine has no OpenCL driver, or the binding classes never made it onto this mod's
     * class path. The second is a packaging mistake and has to say so, because "no OpenCL on
     * this system" sends anyone reading the log to check their drivers instead.
     */
    public static boolean isAvailable() {
        try {
            return CL.getFunctionProvider() != null;
        } catch (LinkageError e) {
            // Two very different situations, and telling an admin the wrong one sends them
            // hunting a bug that is not there. A dedicated server ships no LWJGL at all -- it
            // renders nothing -- so the binding having nothing to bind to is expected and the
            // feature is simply unavailable. On a client LWJGL is always present, so the same
            // failure really would mean this mod was packaged wrong.
            if (net.minecraftforge.fml.loading.FMLEnvironment.dist.isDedicatedServer()) {
                // Deliberately not bundled. lwjgl-opencl is nested in this jar, but LWJGL core
                // is not: nesting it would put a second core into a client JVM alongside the one
                // Minecraft already loaded, sharing the org.lwjgl.system package across two
                // module layers. That trade buys a feature which measured slower than the CPU
                // anyway (docs/gpu-why-it-loses.md), so the server keeps the working client.
                LOGGER.info("OpenCL is unavailable: a dedicated server ships no LWJGL, and this "
                        + "jar nests only the OpenCL binding, not LWJGL core -- bundling core "
                        + "would mean two of them on a client. To enable it here, add "
                        + "org.lwjgl:lwjgl:3.3.1 and its natives-<platform> classifier to the "
                        + "server class path. Note that GPU evaluation measured slower than the "
                        + "worldgen threads on the hardware it was developed against; run the "
                        + "standalone benchmark before committing a world to it.");
            } else {
                LOGGER.warn("The LWJGL OpenCL binding is missing from this mod's class path; "
                        + "this is a packaging problem, not a driver one", e);
            }
            return false;
        } catch (Throwable t) {
            LOGGER.info("No OpenCL driver could be loaded: {}", t.toString());
            return false;
        }
    }

    /**
     * Everything about a device that can invalidate a compiled binary.
     *
     * <p>The driver version matters as much as the device: a binary is the output of that
     * particular compiler, and a driver update makes every stored one stale.
     */
    public static String describeForCache(long device) {
        return infoString(device, CL10.CL_DEVICE_NAME)
                + ' ' + infoString(device, CL10.CL_DEVICE_VERSION)
                + ' ' + infoString(device, CL10.CL_DRIVER_VERSION);
    }

    private static String infoString(long device, int param) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer size = stack.mallocPointer(1);
            if (CL10.clGetDeviceInfo(device, param, (ByteBuffer) null, size) != CL10.CL_SUCCESS) {
                return "";
            }
            ByteBuffer buf = stack.malloc((int) size.get(0));
            if (CL10.clGetDeviceInfo(device, param, buf, null) != CL10.CL_SUCCESS) {
                return "";
            }
            return org.lwjgl.system.MemoryUtil.memUTF8(buf, (int) size.get(0) - 1);
        } catch (Throwable t) {
            return "";
        }
    }

    private static int infoInt(long device, int param) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer buf = stack.mallocInt(1);
            if (CL10.clGetDeviceInfo(device, param, buf, null) != CL10.CL_SUCCESS) {
                return 0;
            }
            return buf.get(0);
        } catch (RuntimeException | LinkageError t) {
            return 0;
        }
    }

    private static long infoLong(long device, int param) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            java.nio.LongBuffer buf = stack.mallocLong(1);
            if (CL12.clGetDeviceInfo(device, param, buf, null) != CL10.CL_SUCCESS) {
                return 0L;
            }
            return buf.get(0);
        } catch (Throwable t) {
            return 0L;
        }
    }
}
