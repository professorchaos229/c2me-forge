// Exercises a kernel produced by CLKernelGen itself: the generated function is appended to
// this source and called here. This is the end-to-end check -- code generator, emitters, noise
// tables -- as opposed to the hand-written helpers tested separately.
__kernel void c2me_test_generated(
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
