// Test kernel for the noise parity check. Appended to noise.cl.
//
// Exercises c2me_perlin_noise (and through it c2me_improved_noise), which is the whole of the
// transcription. One work item per sample position; positions come from the host rather than
// from the global id so awkward regions can be probed deliberately -- negative coordinates and
// values far from the origin, where floor and wrap semantics are most likely to diverge.

__kernel void c2me_test_perlin_noise(
        __global const int* xs,
        __global const int* ys,
        __global const int* zs,
        __global const uchar*  perm,
        __global const double* origins,
        __global const double* amplitudes,
        __global const uchar*  mask,
        const int octaves,
        const double inputFactor,
        const double valueFactor,
        __global double* out) {
    int i = get_global_id(0);
    out[i] = c2me_perlin_noise(perm, origins, amplitudes, mask, octaves,
                               inputFactor, valueFactor,
                               (double) xs[i], (double) ys[i], (double) zs[i]);
}

// Exercises the indexed path: descriptor decoding plus the offset arithmetic into the shared
// permutation/mask/double buffers. Deliberately separate from the direct test, because an
// error here is an addressing bug rather than a maths one and would otherwise be masked.
__kernel void c2me_test_indexed_noise(
        __global const int* xs,
        __global const int* ys,
        __global const int* zs,
        __global const int* noiseIndices,
        __global const int* desc,
        __global const uchar* perms,
        __global const uchar* masks,
        __global const double* doubles,
        __global double* out) {
    int i = get_global_id(0);
    out[i] = c2me_noise_at(noiseIndices[i], desc, perms, masks, doubles,
                           (double) xs[i], (double) ys[i], (double) zs[i]);
}

__kernel void c2me_test_blended_noise(
        __global const int* xs,
        __global const int* ys,
        __global const int* zs,
        __global const int* desc,
        __global const uchar* perms,
        __global const uchar* masks,
        __global const double* doubles,
        __global double* out) {
    int i = get_global_id(0);
    out[i] = c2me_blended_noise(0, desc, perms, masks, doubles, xs[i], ys[i], zs[i]);
}
