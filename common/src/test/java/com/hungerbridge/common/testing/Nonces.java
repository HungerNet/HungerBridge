package com.hungerbridge.common.testing;

import com.hungerbridge.common.security.TokenManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

/** The replay protection inside a {@link TokenManager}, for tests that let nonces expire. */
public final class Nonces {

    private Nonces() {}

    private static Object guard(TokenManager tokens) throws ReflectiveOperationException {
        Field f = TokenManager.class.getDeclaredField("replays");
        f.setAccessible(true);
        return f.get(tokens);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Long> expiries(TokenManager tokens) throws ReflectiveOperationException {
        Object guard = guard(tokens);
        Field f = guard.getClass().getDeclaredField("nonceExpiries");
        f.setAccessible(true);
        return (Map<String, Long>) f.get(guard);
    }

    public static void sweep(TokenManager tokens) throws ReflectiveOperationException {
        Method m = TokenManager.class.getDeclaredMethod("sweepNonces");
        m.setAccessible(true);
        m.invoke(tokens);
    }
}
