package com.qzj.hyperwifiswitch;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * 轻量纯 Java 反射与 Hook 工具（替代旧版 XposedHelpers / XposedBridge.hookAll*）。
 * 带字段/方法缓存，兼容 libxposed API 101。
 */
final class XposedReflect {
    private static final Map<String, Field> FIELD_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Method> METHOD_CACHE = new ConcurrentHashMap<>();

    private XposedReflect() {}

    static Class<?> findClassIfExists(String className, ClassLoader cl) {
        if (className == null || cl == null) return null;
        try {
            return Class.forName(className, false, cl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Field findField(Class<?> cls, String name) throws NoSuchFieldException {
        String key = cls.getName() + "#" + name;
        Field cached = FIELD_CACHE.get(key);
        if (cached != null) return cached;
        Class<?> cur = cls;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                FIELD_CACHE.put(key, f);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        throw new NoSuchFieldException(key);
    }

    static Object getObjectField(Object obj, String fieldName) {
        try {
            return findField(obj.getClass(), fieldName).get(obj);
        } catch (Throwable t) {
            throw new RuntimeException("getObjectField failed: " + fieldName, t);
        }
    }

    static boolean getBooleanField(Object obj, String fieldName) {
        try {
            return findField(obj.getClass(), fieldName).getBoolean(obj);
        } catch (Throwable t) {
            throw new RuntimeException("getBooleanField failed: " + fieldName, t);
        }
    }

    static Object callMethod(Object obj, String methodName, Object... args) {
        try {
            Method m = resolveMethod(obj.getClass(), methodName, args);
            return m.invoke(obj, args);
        } catch (Throwable t) {
            throw new RuntimeException("callMethod failed: " + methodName, t);
        }
    }

    private static Method resolveMethod(Class<?> cls, String name, Object[] args) throws NoSuchMethodException {
        int argc = args == null ? 0 : args.length;
        StringBuilder kb = new StringBuilder(cls.getName()).append('#').append(name).append('(').append(argc).append(':');
        for (int i = 0; i < argc; i++) {
            kb.append(args[i] == null ? "null" : args[i].getClass().getName()).append(',');
        }
        kb.append(')');
        String key = kb.toString();
        Method cached = METHOD_CACHE.get(key);
        if (cached != null) return cached;

        Class<?> cur = cls;
        while (cur != null) {
            for (Method m : cur.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length != argc) continue;
                if (matchParams(p, args)) {
                    m.setAccessible(true);
                    METHOD_CACHE.put(key, m);
                    return m;
                }
            }
            cur = cur.getSuperclass();
        }
        throw new NoSuchMethodException(key);
    }

    private static boolean matchParams(Class<?>[] paramTypes, Object[] args) {
        if (args == null) return paramTypes.length == 0;
        for (int i = 0; i < paramTypes.length; i++) {
            Object a = args[i];
            Class<?> pt = paramTypes[i];
            if (a == null) {
                if (pt.isPrimitive()) return false;
                continue;
            }
            Class<?> at = a.getClass();
            if (pt.isPrimitive()) {
                if (pt == int.class && at != Integer.class) return false;
                if (pt == boolean.class && at != Boolean.class) return false;
                if (pt == long.class && at != Long.class) return false;
                if (pt == double.class && at != Double.class) return false;
                if (pt == float.class && at != Float.class) return false;
                if (pt == byte.class && at != Byte.class) return false;
                if (pt == short.class && at != Short.class) return false;
                if (pt == char.class && at != Character.class) return false;
            } else if (!pt.isAssignableFrom(at)) {
                return false;
            }
        }
        return true;
    }

    static Method findMethodExact(Class<?> cls, String name, Class<?>... paramTypes) throws NoSuchMethodException {
        Class<?> cur = cls;
        while (cur != null) {
            try {
                Method m = cur.getDeclaredMethod(name, paramTypes);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        throw new NoSuchMethodException(cls.getName() + "#" + name);
    }

    static XposedInterface.HookHandle hookMethod(
            XposedInterface xp, Class<?> cls, String name, XposedInterface.Hooker hooker, Class<?>... paramTypes)
            throws NoSuchMethodException {
        Method m = findMethodExact(cls, name, paramTypes);
        return xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(hooker);
    }

    static List<XposedInterface.HookHandle> hookAllMethods(
            XposedInterface xp, Class<?> cls, String name, XposedInterface.Hooker hooker) {
        List<XposedInterface.HookHandle> out = new ArrayList<>();
        if (cls == null) return out;
        for (Method m : cls.getDeclaredMethods()) {
            if (!m.getName().equals(name)) continue;
            try {
                out.add(xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(hooker));
            } catch (Throwable ignored) {}
        }
        return out;
    }

    static List<XposedInterface.HookHandle> hookAllConstructors(
            XposedInterface xp, Class<?> cls, XposedInterface.Hooker hooker) {
        List<XposedInterface.HookHandle> out = new ArrayList<>();
        if (cls == null) return out;
        for (Constructor<?> c : cls.getDeclaredConstructors()) {
            try {
                out.add(xp.hook(c)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(hooker));
            } catch (Throwable ignored) {}
        }
        return out;
    }
}
