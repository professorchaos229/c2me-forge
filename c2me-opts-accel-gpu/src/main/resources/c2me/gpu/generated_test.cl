// Exercises a kernel produced by CLKernelGen itself: the generated function is appended to
// this source and called here. This is the end-to-end check -- code generator, emitters and
// noise table together -- as opposed to the hand-written helpers tested above.
__kernel void c2me_test_generated(
        __global const int* xs,
        __global const int* ys,
        __global const int* zs,
        __global const int* desc,
        __global const uchar* perms,
        __global const uchar* masks,
        __global const double* doubles,
        __global double* out) {
    int i = get_global_id(0);
    out[i] = c2me_generated(xs[i], ys[i], zs[i], desc, perms, masks, doubles);
}
