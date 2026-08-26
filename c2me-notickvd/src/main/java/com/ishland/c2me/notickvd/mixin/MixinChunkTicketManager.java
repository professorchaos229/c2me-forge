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

package com.ishland.c2me.notickvd.mixin;

import com.ishland.c2me.notickvd.common.ChunkLevelManagerExtension;
import com.ishland.c2me.notickvd.common.NoTickSystem;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(DistanceManager.class)
public class MixinChunkTicketManager implements ChunkLevelManagerExtension {

    @Shadow @Final private DistanceManager.PlayerTicketTracker playerTicketManager;

    @Unique
    private NoTickSystem noTickSystem;

    /*
     * ChunkMap's constructor assigns its DistanceManager and then calls setViewDistance before it
     * returns, so updatePlayerTickets below runs while the NoTickSystem does not exist yet -- it
     * needs the fully-built ChunkMap, which is what this whole reversal was for. The requested
     * distance is remembered and applied the moment the system arrives.
     */
    @Unique
    private int c2me$pendingNoTickViewDistance = -1;

    @Override
    public void c2me$setNoTickSystem(Object noTickSystem) {
        this.noTickSystem = (NoTickSystem) noTickSystem;
        if (this.c2me$pendingNoTickViewDistance >= 0) {
            this.noTickSystem.setNoTickViewDistance(this.c2me$pendingNoTickViewDistance);
            this.c2me$pendingNoTickViewDistance = -1;
        }
    }

    @Inject(method = "addPlayer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/DistanceManager$FixedPlayerDistanceChunkTracker;update(JIZ)V", ordinal = 0, shift = At.Shift.AFTER))
    private void onHandleChunkEnter(SectionPos pos, ServerPlayer player, CallbackInfo ci) {
        this.noTickSystem.addPlayerSource(pos.chunk());
    }

    @Inject(method = "removePlayer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/DistanceManager$FixedPlayerDistanceChunkTracker;update(JIZ)V", ordinal = 0, shift = At.Shift.AFTER))
    private void onHandleChunkLeave(SectionPos pos, ServerPlayer player, CallbackInfo ci) {
        this.noTickSystem.removePlayerSource(pos.chunk());
    }

    @Inject(method = "runAllUpdates", at = @At("HEAD"))
    private void beforeTick(ChunkMap chunkStorage, CallbackInfoReturnable<Boolean> cir) {
        this.noTickSystem.beforeTicketTicks();
    }

    @Inject(method = "runAllUpdates", at = @At("RETURN"))
    private void onTick(ChunkMap chunkStorage, CallbackInfoReturnable<Boolean> cir) {
        this.noTickSystem.afterTicketTicks();
        this.noTickSystem.tick();
    }

    @Inject(method = "updateSimulationDistance", at = @At("HEAD"))
    public void mapSimulationDistance(int simulationDistance, CallbackInfo ci) {
        this.playerTicketManager.updateViewDistance(simulationDistance);
    }

    /**
     * @author ishland
     * @reason remap setWatchDistance to no-tick one
     */
    @Overwrite
    protected void updatePlayerTickets(int viewDistance) {
        if (this.noTickSystem == null) {
            this.c2me$pendingNoTickViewDistance = viewDistance + 1;
            return;
        }
        this.noTickSystem.setNoTickViewDistance(viewDistance + 1);
    }

    @Override
    @Unique
    public long c2me$getPendingLoadsCount() {
        return this.noTickSystem.getPendingLoadsCount();
    }

    @Override
    public void c2me$closeNoTickVD() {
        this.noTickSystem.close();
    }
}
