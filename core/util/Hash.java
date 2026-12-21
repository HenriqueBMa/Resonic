package core.util;

/**
 * Stateless integer hashing. This is the ONLY source of randomness in core/.
 *
 * There is deliberately no java.util.Random anywhere in generation code: a
 * shared RNG makes results depend on call order, and chunks are generated in
 * arbitrary order on several threads. Every "random" value is a pure function
 * of (seed, coordinates, salt).
 */
public final class Hash {
    private Hash() {}

    /** splitmix64 finalizer: a good 64-bit bit mixer. */
    public static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    public static long of(long seed, long a) {
        return mix(seed + 0x9E3779B97F4A7C15L * (a + 1));
    }

    public static long of(long seed, long a, long b) {
        return mix(mix(seed + 0x9E3779B97F4A7C15L * (a + 1)) + 0xC2B2AE3D27D4EB4FL * (b + 1));
    }

    public static long of(long seed, long a, long b, long c) {
        return mix(of(seed, a, b) + 0x165667B19E3779F9L * (c + 1));
    }

    /** Uniform double in [0, 1). */
    public static double unit(long h) {
        return (h >>> 11) * 0x1.0p-53;
    }

    /** Uniform double in [-1, 1). */
    public static double signed(long h) {
        return unit(h) * 2.0 - 1.0;
    }

    /** Uniform double in [lo, hi). */
    public static double range(long h, double lo, double hi) {
        return lo + unit(h) * (hi - lo);
    }
}
