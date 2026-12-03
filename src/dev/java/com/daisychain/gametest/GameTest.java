package com.daisychain.gametest;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Step P4 (26.1 port): marks a game test. Minecraft 1.21.5 dropped its own @GameTest annotation (tests are now
 * registry entries); this one keeps the same fields and defaults, and {@link DevGameTests} registers every method
 * that carries it. The test methods themselves stay as they were on 1.21.1.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface GameTest {
    /** Structure name in data/daisychain/structure (always "empty" here). */
    String template();

    /** Ticks before the test fails for taking too long (1.21.1's default was 100). */
    int timeoutTicks() default 100;

    /**
     * Tests in the same batch run side by side; batches run one after another. A named batch runs alone (or with the
     * game rules in {@link DevGameTests}). Empty: the shared default batch.
     */
    String batch() default "";
}
