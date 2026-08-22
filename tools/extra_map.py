"""Supplementary Yarn -> Mojmap class mappings, each validated against the real
1.20.1 Mojmap sources ForgeGradle produced. Anything that fails validation is a class
that does not exist in 1.20.1 and needs a version-backport decision, not a rename.
"""
import json, os

SRC = r"S:\claude_code\c2me\mc-1.20.1-sources"
SCRATCH = os.path.dirname(os.path.abspath(__file__))

EXTRA = {
    "net.minecraft.client.MinecraftClient": "net.minecraft.client.Minecraft",
    "net.minecraft.client.gui.screen.Screen": "net.minecraft.client.gui.screens.Screen",
    "net.minecraft.client.gui.widget.ButtonWidget": "net.minecraft.client.gui.components.Button",
    "net.minecraft.client.gui.widget.GridWidget": "net.minecraft.client.gui.layouts.GridLayout",
    "net.minecraft.client.gui.widget.MultilineTextWidget": "net.minecraft.client.gui.components.MultiLineTextWidget",
    "net.minecraft.client.gui.widget.Positioner": "net.minecraft.client.gui.layouts.LayoutSettings",
    "net.minecraft.client.gui.widget.SimplePositioningWidget": "net.minecraft.client.gui.layouts.FrameLayout",
    "net.minecraft.client.gui.widget.TextWidget": "net.minecraft.client.gui.components.StringWidget",
    "net.minecraft.entity.player.PlayerEntity": "net.minecraft.world.entity.player.Player",
    "net.minecraft.fluid.FlowableFluid": "net.minecraft.world.level.material.FlowingFluid",
    "net.minecraft.fluid.Fluid": "net.minecraft.world.level.material.Fluid",
    "net.minecraft.fluid.FluidState": "net.minecraft.world.level.material.FluidState",
    "net.minecraft.network.ClientConnection": "net.minecraft.network.Connection",
    "net.minecraft.network.NetworkThreadUtils": "net.minecraft.network.PacketUtils",
    "net.minecraft.network.PacketByteBuf": "net.minecraft.network.FriendlyByteBuf",
    "net.minecraft.network.listener.TickablePacketListener": "net.minecraft.network.TickablePacketListener",
    "net.minecraft.registry.entry.RegistryEntry": "net.minecraft.core.Holder",
    "net.minecraft.screen.ScreenTexts": "net.minecraft.network.chat.CommonComponents",
    "net.minecraft.server.WorldGenerationProgressListener": "net.minecraft.server.level.progress.ChunkProgressListener",
    "net.minecraft.server.dedicated.DedicatedServerWatchdog": "net.minecraft.server.dedicated.ServerWatchdog",
    "net.minecraft.structure.JigsawJunction": "net.minecraft.world.level.levelgen.structure.pools.JigsawJunction",
    "net.minecraft.structure.StructurePieceType": "net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType",
    "net.minecraft.text.Style": "net.minecraft.network.chat.Style",
    "net.minecraft.util.BlockMirror": "net.minecraft.world.level.block.Mirror",
    "net.minecraft.util.BlockRotation": "net.minecraft.world.level.block.Rotation",
    "net.minecraft.util.crash.CrashReport": "net.minecraft.CrashReport",
    "net.minecraft.util.crash.CrashReportSection": "net.minecraft.CrashReportCategory",
    "net.minecraft.util.math.BlockPos": "net.minecraft.core.BlockPos",
    "net.minecraft.util.math.Direction": "net.minecraft.core.Direction",
    "net.minecraft.util.math.noise.DoublePerlinNoiseSampler": "net.minecraft.world.level.levelgen.synth.NormalNoise",
    "net.minecraft.util.math.noise.InterpolatedNoiseSampler": "net.minecraft.world.level.levelgen.synth.BlendedNoise",
    "net.minecraft.util.math.noise.SimplexNoiseSampler": "net.minecraft.world.level.levelgen.synth.SimplexNoise",
    "net.minecraft.util.math.random.RandomSplitter": "net.minecraft.world.level.levelgen.PositionalRandomFactory",
    "net.minecraft.world.BlockView": "net.minecraft.world.level.BlockGetter",
    "net.minecraft.world.WorldView": "net.minecraft.world.level.LevelReader",
    "net.minecraft.world.biome.Biome": "net.minecraft.world.level.biome.Biome",
    "net.minecraft.world.biome.source.util.MultiNoiseUtil": "net.minecraft.world.level.biome.Climate",
    "net.minecraft.world.chunk.ReadableContainer": "net.minecraft.world.level.chunk.PalettedContainerRO",
    "net.minecraft.world.gen.StructureAccessor": "net.minecraft.world.level.StructureManager",
    "net.minecraft.world.gen.chunk.ChunkNoiseSampler": "net.minecraft.world.level.levelgen.NoiseChunk",
    "net.minecraft.world.gen.densityfunction.DensityFunction": "net.minecraft.world.level.levelgen.DensityFunction",
    "net.minecraft.world.gen.densityfunction.DensityFunctionTypes": "net.minecraft.world.level.levelgen.DensityFunctions",
    "net.minecraft.world.gen.densityfunction.DensityFunctions": "net.minecraft.world.level.levelgen.NoiseRouterData",
    "net.minecraft.world.gen.noise.NoiseConfig": "net.minecraft.world.level.levelgen.RandomState",
    "net.minecraft.world.poi.PointOfInterestStorage": "net.minecraft.world.entity.ai.village.poi.PoiManager",
    "net.minecraft.world.storage.ChunkCompressionFormat": "net.minecraft.world.level.chunk.storage.RegionFileVersion",
    "net.minecraft.world.tick.SerializableTickScheduler": "net.minecraft.world.ticks.SerializableTickContainer",
    "net.minecraft.world.tick.Tick": "net.minecraft.world.ticks.SavedTick",
    "net.minecraft.world.SimulationDistanceLevelPropagator": "net.minecraft.server.level.SimulationChunkTracker",
}

# Known to have NO 1.20.1 counterpart -- these are backport decisions, not renames.
NO_1201 = {
    "net.minecraft.network.codec.PacketCodec": "1.20.5+ codec API",
    "net.minecraft.network.packet.CustomPayload": "1.20.5+ custom payload API",
    "net.minecraft.network.packet.c2s.common.SyncedClientOptions": "1.20.2+",
    "net.minecraft.network.packet.c2s.common.ResourcePackStatusC2SPacket": "1.20.2+ common phase",
    "net.minecraft.network.listener.ServerConfigurationPacketListener": "1.20.2+ configuration phase",
    "net.minecraft.server.network.ServerCommonNetworkHandler": "1.20.2+",
    "net.minecraft.server.network.ServerConfigurationNetworkHandler": "1.20.2+",
    "net.minecraft.server.network.ConnectedClientData": "1.20.2+",
    "net.minecraft.world.storage.StorageKey": "1.20.5+ storage refactor",
    "net.minecraft.world.storage.ChunkPosKeyedStorage": "1.20.5+ storage refactor",
    "net.minecraft.world.chunk.ChunkGenerationContext": "1.21+ pipeline (WorldGenContext)",
}


def exists(fqn):
    return os.path.exists(os.path.join(SRC, *fqn.split("."))+".java")


base = json.load(open(os.path.join(SCRATCH, "yarn2moj.json"), encoding="utf-8"))
ok, bad = {}, []
for y, m in EXTRA.items():
    (ok.__setitem__(y, m) if exists(m) else bad.append((y, m)))

# also re-validate the auto-derived map against real 1.20.1 sources
stale = [(y, m) for y, m in base.items() if not exists(m)]

print(f"extra validated: {len(ok)} / {len(EXTRA)}")
if bad:
    print("\nEXTRA ENTRIES THAT DO NOT EXIST IN 1.20.1:")
    for y, m in bad:
        print(f"   {y}  ->  {m}")
print(f"\nauto-derived entries not present in 1.20.1: {len(stale)}")
for y, m in sorted(stale):
    print(f"   {y}  ->  {m}")

merged = dict(base)
merged.update(ok)
json.dump(merged, open(os.path.join(SCRATCH, "yarn2moj.json"), "w", encoding="utf-8"),
          indent=1, sort_keys=True)
json.dump(NO_1201, open(os.path.join(SCRATCH, "no_1201.json"), "w", encoding="utf-8"),
          indent=1, sort_keys=True)
print(f"\ntotal map size: {len(merged)}")
