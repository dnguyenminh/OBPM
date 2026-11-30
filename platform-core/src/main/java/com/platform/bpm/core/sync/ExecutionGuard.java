package com.platform.bpm.core.sync;

import java.util.function.Supplier;

/**
 * Prevents re-entrancy loops between ObjectService / ObjectRelationService and the Flowable Engine
 * using Java 21 ScopedValue (safe across Virtual Threads).
 */
public final class ExecutionGuard {

    private static final ScopedValue<Boolean> INSIDE_ENGINE = ScopedValue.newInstance();

    private ExecutionGuard() {
    }

    public static boolean isInsideEngine() {
        return INSIDE_ENGINE.isBound() && Boolean.TRUE.equals(INSIDE_ENGINE.get());
    }

    public static void runProtected(Runnable action) {
        ScopedValue.where(INSIDE_ENGINE, Boolean.TRUE).run(action);
    }

    public static <T> T callProtected(Supplier<T> action) {
        try {
            return ScopedValue.where(INSIDE_ENGINE, Boolean.TRUE).call(action::get);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Protected execution failed", ex);
        }
    }
}
