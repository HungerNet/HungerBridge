package com.hungerbridge.common.testing;

import com.hungerbridge.common.security.TokenManager;

import java.lang.reflect.Constructor;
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
    private static Map<String, Object> remembered(TokenManager tokens) throws ReflectiveOperationException {
        Object guard = guard(tokens);
        Field f = guard.getClass().getDeclaredField("nonces");
        f.setAccessible(true);
        return (Map<String, Object>) f.get(guard);
    }

    public static int count(TokenManager tokens) throws ReflectiveOperationException {
        return remembered(tokens).size();
    }

    /** Adds one that the next {@link #sweep} forgets. */
    public static void addExpired(TokenManager tokens) throws ReflectiveOperationException {
        Constructor<?> expiry = Class.forName(guard(tokens).getClass().getName() + "$Expiry").getDeclaredConstructors()[0];
        expiry.setAccessible(true);
        Constructor<?> share = Class.forName(guard(tokens).getClass().getName() + "$Share").getDeclaredConstructors()[0];
        share.setAccessible(true);
        remembered(tokens).put("expired-nonce", expiry.newInstance(System.currentTimeMillis() / 1000L - 10L, System.nanoTime() - 1L, share.newInstance()));
    }

    public static void sweep(TokenManager tokens) throws ReflectiveOperationException {
        Method m = TokenManager.class.getDeclaredMethod("sweepNonces");
        m.setAccessible(true);
        m.invoke(tokens);
    }
}
