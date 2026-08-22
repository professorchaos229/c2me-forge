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
