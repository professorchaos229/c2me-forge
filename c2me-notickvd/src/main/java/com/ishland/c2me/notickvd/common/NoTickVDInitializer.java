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

package com.ishland.c2me.notickvd.common;

import com.ishland.c2me.notickvd.ModuleEntryPoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Startup for no-tick view distance.
 *
 * <p>Upstream also registers the extended-render-distance protocol here: a custom packet that
 * tells a client to render further than the server simulates. That is not ported, and cannot be
 * ported as written. It is built on the 1.20.2 configuration phase and on SyncedClientOptions,
 * a record 1.20.1 does not have -- 1.20.1 stores the client's options as individual fields on
 * ServerPlayer and has no configuration-phase handler to attach to. The Fabric API networking
 * calls would need replacing with a Forge channel as well.
 *
 * <p>No-tick view distance itself -- keeping chunks loaded past simulation distance without
 * ticking them, which is what the module is for -- is unaffected. Only the protocol that raises
 * a client's own render distance to match is missing, so a client sees as far as its own
 * setting allows. The config option is kept and warns rather than silently doing nothing.
 */
public class NoTickVDInitializer {

    private static final Logger LOGGER = LoggerFactory.getLogger(NoTickVDInitializer.class);

    public static void onInitialize() {
        if (ModuleEntryPoint.enabled && Config.enableExtRenderDistanceProtocol) {
            LOGGER.warn("notickvd: enableExtRenderDistanceProtocol is set, but the extended "
                    + "render distance protocol is not available on 1.20.1 -- it needs the "
                    + "configuration phase added in 1.20.2. No-tick view distance is unaffected.");
        }
    }
}
