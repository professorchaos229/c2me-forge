// Batch entry point for a compiled program of one or more density graphs.
//
// One work item per position, computing every graph: the generated c2me_generated fills a
// per-item result array with all C2ME_GRAPHS values at once, sharing the sub-graphs the
// graphs have in common -- which, for one dimension's interpolators, is most of them. The
// result array is indexed only by constants after unrolling, so it lives in registers.
//
// Output stays graph-major over the batch (graph g's block starts at g * positions), which is
// the layout the host-side member copies expect.
//
// Positions come from the host as three int arrays rather than being derived from the global
// id, because the caller's positions are not a dense cuboid: the noise sampler asks for cell
// corners and interpolation slices, which are strided.

__kernel void c2me_evaluate_batch(
        const int positions,
        __global const int* xs,
        __global const int* ys,
        __global const int* zs,
        __global const int* noiseDesc,
        __global const uchar* noisePerms,
        __global const uchar* noiseMasks,
        __global const double* noiseDoubles,
        __global const int* blendDesc,
        __global const uchar* blendPerms,
        __global const uchar* blendMasks,
        __global const double* blendDoubles,
        __global const int* simplexPerm,
        __global double* out) {
    int p = get_global_id(0);
    C2ME_REAL results[C2ME_GRAPHS];
    c2me_generated(xs[p], ys[p], zs[p],
                   noiseDesc, noisePerms, noiseMasks, noiseDoubles,
                   blendDesc, blendPerms, blendMasks, blendDoubles,
                   simplexPerm, results);
    for (int g = 0; g < C2ME_GRAPHS; g++) {
        out[g * positions + p] = (double) results[g];
    }
}
