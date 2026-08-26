"""Yarn -> Mojmap inner-class renames, verified against the 1.20.1 sources.

The class map handles top-level types; inner classes are renamed independently and are not
derivable from imports, so they live here. Ordered longest-first so nested names
(A.B.C) are rewritten before their prefixes.
"""
import os, re, sys

INNER = [
    # net.minecraft.util.CubicSpline (Yarn: util.math.Spline)
    ("CubicSpline.FixedFloatFunction", "CubicSpline.Constant"),
    ("CubicSpline.Implementation", "CubicSpline.Multipoint"),
    # DensityFunction
    ("DensityFunction.DensityFunctionVisitor", "DensityFunction.Visitor"),
    ("DensityFunction.NoisePos", "DensityFunction.FunctionContext"),
    ("DensityFunction.EachApplier", "DensityFunction.ContextProvider"),
    ("DensityFunction.Noise", "DensityFunction.NoiseHolder"),
    # DensityFunctions (Yarn: DensityFunctionTypes)
    ("DensityFunctions.CubicSpline.SplinePos", "DensityFunctions.Spline.Point"),
    ("DensityFunctions.CubicSpline.DensityFunctionWrapper", "DensityFunctions.Spline.Coordinate"),
    ("DensityFunctions.Spline.SplinePos", "DensityFunctions.Spline.Point"),
    ("DensityFunctions.Spline.DensityFunctionWrapper", "DensityFunctions.Spline.Coordinate"),
    ("DensityFunctions.CubicSpline", "DensityFunctions.Spline"),
    ("DensityFunctions.EndIslands", "DensityFunctions.EndIslandDensityFunction"),
    ("DensityFunctions.RegistryEntryHolder", "DensityFunctions.HolderHolder"),
    ("DensityFunctions.Wrapping.Type", "DensityFunctions.Marker.Type"),
    ("DensityFunctions.Wrapping", "DensityFunctions.Marker"),
    ("DensityFunctions.UnaryOperation.Type", "DensityFunctions.Mapped.Type"),
    ("DensityFunctions.UnaryOperation", "DensityFunctions.Mapped"),
    ("DensityFunctions.LinearOperation.SpecificType", "DensityFunctions.MulOrAdd.Type"),
    ("DensityFunctions.LinearOperation", "DensityFunctions.MulOrAdd"),
    ("DensityFunctions.BinaryOperationLike", "DensityFunctions.TwoArgumentSimpleFunction"),
    ("DensityFunctions.BinaryOperation", "DensityFunctions.Ap2"),
    ("DensityFunctions.Beardifier", "DensityFunctions.BeardifierMarker"),
    # NoiseChunk (Yarn: ChunkNoiseSampler)
    ("NoiseChunk.DensityInterpolator", "NoiseChunk.NoiseInterpolator"),
    ("NoiseChunk.CellCache", "NoiseChunk.CacheAllInCell"),
    ("NoiseChunk.BlendAlphaDensityFunction", "NoiseChunk.BlendAlpha"),
    ("NoiseChunk.BlendOffsetDensityFunction", "NoiseChunk.BlendOffset"),
    # Climate (Yarn: MultiNoiseUtil)
    ("Climate.SearchTree.TreeBranchNode", "Climate.RTree.SubTree"),
    ("Climate.SearchTree.TreeLeafNode", "Climate.RTree.Leaf"),
    ("Climate.SearchTree.TreeNode", "Climate.RTree.Node"),
    ("Climate.SearchTree", "Climate.RTree"),
    ("Climate.Entries", "Climate.ParameterList"),
    ("Climate.ParameterRange", "Climate.Parameter"),
    # misc
    ("NoiseRouterData.CaveScaler", "NoiseRouterData.QuantizedSpaghettiRarity"),
    ("Aquifer.FluidLevelSampler", "Aquifer.FluidPicker"),
    ("Aquifer.Impl", "Aquifer.NoiseBasedAquifer"),
    ("LegacyRandomSource.Splitter", "LegacyRandomSource.LegacyPositionalRandomFactory"),
    ("XoroshiroRandomSource.Splitter", "XoroshiroRandomSource.XoroshiroPositionalRandomFactory"),
    ("DistanceManager.DistanceFromNearestPlayerTracker", "DistanceManager.FixedPlayerDistanceChunkTracker"),
    ("ChunkMap.TicketManager", "ChunkMap.DistanceManager"),
    ("ThreadedLevelLightEngine.Stage", "ThreadedLevelLightEngine.TaskType"),
    ("IOWorker.Result", "IOWorker.PendingStore"),
    # net.minecraft.world.level.levelgen.SurfaceRules (Yarn: world.gen.surfacebuilder.MaterialRules).
    # Yarn's "MaterialRule"/"BlockStateRule" pair is Mojang's "RuleSource"/"SurfaceRule": a
    # RuleSource is the datapack-facing description, a SurfaceRule the thing it compiles to.
    # Note the trap -- Yarn's *MaterialRule* maps to RuleSource, not to Mojang's SurfaceRule,
    # despite "MaterialRule" and "SurfaceRule" reading like the same words.
    ("SurfaceRules.SequenceBlockStateRule", "SurfaceRules.SequenceRule"),
    ("SurfaceRules.SequenceMaterialRule", "SurfaceRules.SequenceRuleSource"),
    ("SurfaceRules.MaterialRuleContext", "SurfaceRules.Context"),
    ("SurfaceRules.BlockStateRule", "SurfaceRules.SurfaceRule"),
    ("SurfaceRules.MaterialRule", "SurfaceRules.RuleSource"),
    ("BlockPos.Mutable", "BlockPos.MutableBlockPos"),
]

target = sys.argv[1]
apply_changes = "--apply" in sys.argv
n = 0
for dp, _, fs in os.walk(target):
    for f in fs:
        if not f.endswith(".java"):
            continue
        p = os.path.join(dp, f)
        s = open(p, encoding="utf-8", errors="replace").read()
        o = s
        for a, b in INNER:
            s = re.sub(r"\b" + re.escape(a) + r"\b", b, s)
        if s != o:
            n += 1
            if apply_changes:
                open(p, "w", encoding="utf-8", newline="\n").write(s)
print(f"{'rewrote' if apply_changes else 'would rewrite'} {n} files")
