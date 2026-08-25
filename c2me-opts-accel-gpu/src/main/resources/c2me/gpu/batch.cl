// Batch entry point for a compiled density graph.
//
// One work item per position. Positions come from the host as three int arrays rather than
// being derived from the global id, because the caller's positions are not a dense cuboid:
// the noise sampler asks for cell corners and interpolation slices, which are strided.

__kernel void c2me_evaluate_batch(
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
    int i = get_global_id(0);
    out[i] = c2me_generated(xs[i], ys[i], zs[i],
                            noiseDesc, noisePerms, noiseMasks, noiseDoubles,
                            blendDesc, blendPerms, blendMasks, blendDoubles,
                            simplexPerm);
}
