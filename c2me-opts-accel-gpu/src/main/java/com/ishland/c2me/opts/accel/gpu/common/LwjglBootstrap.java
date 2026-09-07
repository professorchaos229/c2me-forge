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

package com.ishland.c2me.opts.accel.gpu.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Makes a dedicated server able to reach a GPU it has but cannot use.
 *
 * <h2>The situation this exists for</h2>
 *
 * <p>A Minecraft dedicated server ships no LWJGL: it renders nothing, so the whole library is
 * left out of the server's class path. This mod nests the OpenCL <em>binding</em>
 * ({@code lwjgl-opencl}) but deliberately not LWJGL core, because the client already has a core
 * and a second one in the same JVM breaks the first.
 *
 * <p>The consequence is a machine that has a GPU, has a working OpenCL driver, and has
 * {@code useGpuAcceleration} switched on, and still logs "No usable OpenCL device" -- the same
 * line a machine with no driver at all produces. The admin has no way to tell the two apart, and
 * the fix, two jars on the launch class path, was not something a mod could reach.
 *
 * <p>So this reaches it. When it finds that combination -- dedicated server, acceleration asked
 * for, an OpenCL driver present, LWJGL absent -- it writes LWJGL core and the natives for this
 * platform into the server's own {@code libraries} directory, appends them to the class path in
 * the argument file the server was actually launched from, and asks for a restart. The jars ride
 * inside this mod, so no network is involved.
 *
 * <h2>What it will not do</h2>
 *
 * <ul>
 *   <li><b>Touch a client.</b> A client has LWJGL; adding a second copy is the failure this whole
 *       arrangement exists to avoid.</li>
 *   <li><b>Restart anything.</b> When a server goes down is the operator's call, and a mod that
 *       bounces a live server to enable an optimisation would be a bad trade at any speed. It
 *       prints what it changed and stops.</li>
 *   <li><b>Edit a file it did not understand.</b> The argument file must contain exactly one
 *       {@code -DlegacyClassPath=} entry, and is copied to {@code .c2me-backup} before a byte is
 *       written. Anything unexpected and it explains what to add by hand instead.</li>
 *   <li><b>Retry forever.</b> Once the class path carries the entries the only thing left is the
 *       restart, and it says so rather than writing again.</li>
 * </ul>
 *
 * <p>Every failure here is non-fatal by construction: the server generates terrain on the CPU
 * exactly as it did before, and the worst outcome is a log line.
 */
public final class LwjglBootstrap {

    private static final Logger LOGGER = LoggerFactory.getLogger("C2ME GPU");

    /**
     * The LWJGL the nested OpenCL binding was built against.
     *
     * <p>Must match {@code lwjgl_version} in gradle.properties: the binding and the core are
     * released as a set and are not cross-compatible. It is also the directory the jars are
     * installed into, which is the layout the vanilla launcher already uses.
     */
    private static final String VERSION = "3.3.1";

    /** Where the payload sits inside this mod's own jar. */
    private static final String PAYLOAD = "/c2me/lwjgl/";

    private LwjglBootstrap() {
    }

    /**
     * Runs the check once, from the module's constructor.
     *
     * <p>Swallows everything. This runs during mod construction, where an exception takes the
     * server down, and nothing it does is worth a boot failure.
     */
    public static void check() {
        try {
            run();
        } catch (Throwable t) {
            LOGGER.warn("Could not check whether this server can reach its GPU; "
                    + "generation is unaffected and stays on the CPU", t);
        }
    }

    private static void run() throws IOException {
        if (!Config.autoInstallLwjgl) return;
        if (lwjglPresent()) return;          // a client, or a server already fixed and restarted
        if (!isDedicatedServer()) return;    // never touch a client's LWJGL

        String driver = openClDriver();
        if (driver == null) {
            // No driver, so nothing is being missed: "no usable device" is the truth here rather
            // than a symptom, and there is nothing to install.
            return;
        }

        // A vendor file proves a driver is installed. It does not prove OpenCL can be reached:
        // the ICD loader is a separate package, and NVIDIA ships the implementation without it.
        // Found exactly that on a freshly driven host -- nvidia.icd present, libOpenCL.so.1
        // absent -- where installing LWJGL would have bought nothing and the restart it asked
        // for would have changed nothing. Name the missing piece instead.
        if (!icdLoaderPresent()) {
            report(driver, null, List.of(),
                    "There is no OpenCL ICD loader behind it, so nothing can open the driver: "
                            + missingLoaderAdvice() + " Then restart the server.");
            return;
        }

        Path gameDir = gameDir();
        Path argsFile = launchArgumentFile(gameDir);
        String platform = platformClassifier();

        if (platform == null) {
            report(driver, null, List.of(),
                    "This platform is not one the bundled natives cover (" + osName() + ", "
                            + System.getProperty("os.arch") + "). Install org.lwjgl:lwjgl:"
                            + VERSION + " and its natives for this platform, then add both to "
                            + "the server's class path.");
            return;
        }

        List<String> entries = List.of(
                libraryPath("lwjgl-" + VERSION + ".jar"),
                libraryPath("lwjgl-" + VERSION + "-natives-" + platform + ".jar"));

        // Already on the class path: the files are in place and the argument file names them, so
        // the only thing between this server and its GPU is the restart.
        if (argsFile != null && classPathAlreadyHas(argsFile, entries)) {
            report(driver, argsFile, entries,
                    "The class path already lists them. Restart the server to pick them up.");
            return;
        }

        List<String> installed = new ArrayList<>();
        for (String entry : entries) {
            String name = entry.substring(entry.lastIndexOf('/') + 1);
            Path target = gameDir.resolve(entry);
            if (Files.exists(target) && Files.size(target) > 0) continue;
            Files.createDirectories(target.getParent());
            try (InputStream in = LwjglBootstrap.class.getResourceAsStream(PAYLOAD + name)) {
                if (in == null) {
                    report(driver, argsFile, entries,
                            "This build does not carry " + name + ". Install org.lwjgl:lwjgl:"
                                    + VERSION + " by hand and add it to the class path.");
                    return;
                }
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
            installed.add(entry);
        }

        if (argsFile == null) {
            report(driver, null, entries,
                    "The jars are installed, but the launch argument file could not be found, so "
                            + "the class path was left alone. Add both paths to the server's class "
                            + "path and restart.");
            return;
        }

        appendToClassPath(argsFile, entries);
        report(driver, argsFile, entries, installed.isEmpty()
                ? "The jars were already present; the class path now lists them. Restart the server."
                : "Installed and added to the class path. Restart the server to enable the GPU.");
    }

    // ---------------------------------------------------------------------------------------
    // Detection

    /**
     * Whether LWJGL core is reachable from here.
     *
     * <p>{@code MemoryUtil} rather than something in {@code org.lwjgl.opencl}: the binding is
     * nested in this mod and always resolves, while core is the half that is missing on a server.
     */
    private static boolean lwjglPresent() {
        try {
            Class.forName("org.lwjgl.system.MemoryUtil", false,
                    LwjglBootstrap.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isDedicatedServer() {
        try {
            Class<?> loader = Class.forName("net.minecraftforge.fml.loading.FMLLoader");
            Object dist = loader.getMethod("getDist").invoke(null);
            return Boolean.TRUE.equals(
                    dist.getClass().getMethod("isDedicatedServer").invoke(dist));
        } catch (Throwable t) {
            // Not on Forge, or the API moved. A client is the dangerous case and a client always
            // has LWJGL, which was checked first, so treating the unknown as a server is safe.
            return true;
        }
    }

    /**
     * A human-readable reason to believe this machine has a usable OpenCL stack, or null.
     *
     * <p>Deliberately evidence about the <em>driver</em> rather than about the hardware. Without
     * LWJGL nothing here can enumerate devices, and a GPU with no OpenCL runtime installed is not
     * a GPU this mod can use -- so the question worth asking is whether a driver is installed,
     * which is a question about files.
     */
    private static String openClDriver() {
        String os = osName();
        if (os.contains("win")) {
            String root = System.getenv("SystemRoot");
            String[] candidates = root != null
                    ? new String[]{root + "\\System32\\OpenCL.dll", "C:\\Windows\\System32\\OpenCL.dll"}
                    : new String[]{"C:\\Windows\\System32\\OpenCL.dll"};
            for (String dll : candidates) {
                if (Files.isRegularFile(Paths.get(dll))) return "an OpenCL loader at " + dll;
            }
            return null;
        }
        // Linux and the BSDs: the ICD loader dispatches to whatever the vendor files describe, so
        // a vendor file is the thing that says a device is actually driven.
        Path vendors = Paths.get("/etc/OpenCL/vendors");
        if (Files.isDirectory(vendors)) {
            try (Stream<Path> icds = Files.list(vendors)) {
                Optional<Path> icd = icds
                        .filter(p -> p.getFileName().toString().endsWith(".icd"))
                        .findFirst();
                if (icd.isPresent()) return "an OpenCL vendor ICD at " + icd.get();
            } catch (IOException ignored) {
            }
        }
        for (String so : new String[]{
                "/usr/lib/x86_64-linux-gnu/libOpenCL.so.1",
                "/usr/lib64/libOpenCL.so.1",
                "/usr/lib/libOpenCL.so.1"}) {
            if (Files.isRegularFile(Paths.get(so))) return "an OpenCL loader at " + so;
        }
        return null;
    }

    /**
     * Whether the ICD loader -- the library LWJGL actually opens -- exists.
     *
     * <p>Separate from {@link #openClDriver()} on purpose. A vendor ICD file says a driver is
     * installed; this says something can dispatch to it. They come from different packages and a
     * machine can genuinely have one without the other, in which case installing LWJGL is wasted
     * work and the restart it asks for is a wasted restart.
     */
    private static boolean icdLoaderPresent() {
        if (osName().contains("win")) return true;  // the loader is the same DLL probed above
        for (String so : new String[]{
                "/usr/lib/x86_64-linux-gnu/libOpenCL.so.1",
                "/lib/x86_64-linux-gnu/libOpenCL.so.1",
                "/usr/lib64/libOpenCL.so.1",
                "/usr/lib/libOpenCL.so.1"}) {
            if (Files.isRegularFile(Paths.get(so))) return true;
        }
        return false;
    }

    /** The package name to name in the log, for the package manager this machine looks like. */
    private static String missingLoaderAdvice() {
        if (Files.isRegularFile(Paths.get("/usr/bin/apt"))
                || Files.isRegularFile(Paths.get("/usr/bin/apt-get"))) {
            return "install ocl-icd-libopencl1.";
        }
        if (Files.isRegularFile(Paths.get("/usr/bin/dnf"))
                || Files.isRegularFile(Paths.get("/usr/bin/yum"))) {
            return "install ocl-icd.";
        }
        if (Files.isRegularFile(Paths.get("/usr/bin/pacman"))) {
            return "install ocl-icd.";
        }
        return "install your distribution's OpenCL ICD loader (libOpenCL.so.1).";
    }

    private static String osName() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    }

    /** LWJGL's own name for this platform's natives artifact, or null if none is bundled. */
    private static String platformClassifier() {
        String os = osName();
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        // Only 64-bit x86 is bundled. LWJGL publishes arm64 variants, but a Forge 1.20.1 server
        // on arm64 is rare enough that carrying two more megabytes for it is the wrong trade.
        if (!arch.equals("amd64") && !arch.equals("x86_64")) return null;
        if (os.contains("win")) return "windows";
        if (os.contains("nux") || os.contains("nix")) return "linux";
        return null;
    }

    // ---------------------------------------------------------------------------------------
    // The server's own layout

    private static Path gameDir() {
        try {
            Class<?> paths = Class.forName("net.minecraftforge.fml.loading.FMLPaths");
            Object gamedir = paths.getField("GAMEDIR").get(null);
            return (Path) gamedir.getClass().getMethod("get").invoke(gamedir);
        } catch (Throwable t) {
            return Paths.get(".").toAbsolutePath().normalize();
        }
    }

    private static String libraryPath(String jar) {
        return "libraries/org/lwjgl/lwjgl/" + VERSION + "/" + jar;
    }

    /**
     * The argument file this JVM was actually launched with.
     *
     * <p>Read from the process's own command line rather than guessed, because a server may be
     * started from a script naming a file other than the stock one -- and patching the file
     * nobody launches from would be an edit that silently does nothing. On Linux this comes from
     * {@code /proc/self/cmdline} and is exact. Where the OS will not hand over arguments
     * (Windows, commonly), it falls back to the launcher's own file, of which a server install
     * has exactly one.
     */
    private static Path launchArgumentFile(Path gameDir) {
        try {
            Optional<String[]> args = ProcessHandle.current().info().arguments();
            if (args.isPresent()) {
                for (String arg : args.get()) {
                    if (arg.startsWith("@") && arg.toLowerCase(Locale.ROOT).endsWith("args.txt")) {
                        Path p = gameDir.resolve(arg.substring(1));
                        if (Files.isRegularFile(p)) return p;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        Path forge = gameDir.resolve("libraries/net/minecraftforge/forge");
        if (!Files.isDirectory(forge)) return null;
        // An install ships both files regardless of platform, so the name has to be chosen rather
        // than discovered -- matching on "either" finds two and answers nothing useful.
        String wanted = osName().contains("win") ? "win_args.txt" : "unix_args.txt";
        try (Stream<Path> tree = Files.walk(forge, 2)) {
            List<Path> candidates = tree
                    .filter(p -> p.getFileName().toString().equals(wanted))
                    .toList();
            // More than one means more than one Forge version installed, and nothing here can
            // tell which one the server was started from. Say so rather than guess.
            return candidates.size() == 1 ? candidates.get(0) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean classPathAlreadyHas(Path argsFile, List<String> entries)
            throws IOException {
        String text = Files.readString(argsFile, StandardCharsets.UTF_8);
        for (String entry : entries) {
            if (!text.contains(entry)) return false;
        }
        return true;
    }

    /**
     * Appends the entries to the one {@code -DlegacyClassPath=} line, after backing the file up.
     *
     * <p>That property is the class path BootstrapLauncher hands the transforming class loader,
     * which is the one the game and its mods are loaded through -- the module path above it
     * carries only the launcher itself. Appending is safe in a way that rewriting is not: order
     * within the class path does not matter here, and everything already on it is untouched.
     */
    private static void appendToClassPath(Path argsFile, List<String> entries) throws IOException {
        String text = Files.readString(argsFile, StandardCharsets.UTF_8);
        String key = "-DlegacyClassPath=";
        int at = text.indexOf(key);
        if (at < 0 || text.indexOf(key, at + 1) >= 0) {
            throw new IOException("expected exactly one " + key + " in " + argsFile);
        }
        int end = text.indexOf('\n', at);
        if (end < 0) end = text.length();
        // The line may carry a trailing carriage return; keep it where it is.
        int cut = end;
        while (cut > at && text.charAt(cut - 1) == '\r') cut--;

        String separator = osName().contains("win") ? ";" : ":";
        StringBuilder added = new StringBuilder();
        for (String entry : entries) {
            added.append(separator).append(entry);
        }

        Files.copy(argsFile, argsFile.resolveSibling(argsFile.getFileName() + ".c2me-backup"),
                StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(argsFile,
                text.substring(0, cut) + added + text.substring(cut),
                StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------------------------------

    /**
     * The one thing an operator has to read.
     *
     * <p>Framed rather than logged as a single line because it asks for an action -- a restart --
     * and a request like that scrolling past between two hundred mod initialisations is a request
     * nobody sees.
     */
    private static void report(String driver, Path argsFile, List<String> entries, String outcome) {
        LOGGER.warn("+---------------------------------------------------------------+");
        LOGGER.warn("|  C2ME: this server has a GPU it could not reach               |");
        LOGGER.warn("+---------------------------------------------------------------+");
        LOGGER.warn("  GPU acceleration is enabled and this machine has {},", driver);
        LOGGER.warn("  but a dedicated server ships no LWJGL, so the OpenCL binding had");
        LOGGER.warn("  nothing to bind to and generation stayed on the CPU.");
        if (argsFile != null) {
            LOGGER.warn("  Launch arguments: {}", argsFile);
            LOGGER.warn("  Backup of the original: {}.c2me-backup", argsFile.getFileName());
        }
        for (String entry : entries) {
            LOGGER.warn("    + {}", entry);
        }
        LOGGER.warn("  {}", outcome);
        LOGGER.warn("  Set vanillaWorldGenOptimizations.gpuAutoInstallLwjgl = false to stop this.");
        LOGGER.warn("+---------------------------------------------------------------+");
    }
}
