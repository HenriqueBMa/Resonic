package dev.resonic.world;

import java.util.ArrayDeque;

/**
 * Carries (seed, vertical limits) from RandomState.create to our density
 * functions while vanilla wires the noise router. See RandomStateMixin and
 * ResonicDensity.mapAll.
 */
public record ResonicBinding(long seed, int minY, int height) {
    private static final ThreadLocal<ArrayDeque<ResonicBinding>> STACK = ThreadLocal.withInitial(ArrayDeque::new);

    public static ResonicBinding current() {
        return STACK.get().peek();
    }

    public static void push(long seed, int minY, int height) {
        STACK.get().push(new ResonicBinding(seed, minY, height));
    }

    public static void pop() {
        STACK.get().pop();
    }
}
