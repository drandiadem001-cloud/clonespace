package com.example.clonespace.compat;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Type-based and hierarchy-walking reflection helpers.
 * Avoids brittle hardcoded field/method lookups on MIUI and other OEM ROMs where
 * framework classes may be subclassed, wrapped, or have renamed members.
 */
public final class ReflectHelper {
    private ReflectHelper() {}

    public static Field findFieldByType(Class<?> startClass, Class<?> targetType, String... preferredNames) {
        if (startClass == null || targetType == null) return null;
        if (preferredNames != null) {
            for (String name : preferredNames) {
                Field f = findFieldByNameInHierarchy(startClass, name);
                if (f != null && (targetType.isAssignableFrom(f.getType()) || f.getType().isAssignableFrom(targetType))) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        Class<?> cur = startClass;
        while (cur != null && cur != Object.class) {
            for (Field f : cur.getDeclaredFields()) {
                if (targetType.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f;
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    public static Field findStaticFieldByType(Class<?> startClass, Class<?> targetType, String... preferredNames) {
        if (startClass == null || targetType == null) return null;
        if (preferredNames != null) {
            for (String name : preferredNames) {
                Field f = findFieldByNameInHierarchy(startClass, name);
                if (f != null && Modifier.isStatic(f.getModifiers())
                        && (targetType.isAssignableFrom(f.getType()) || f.getType().isAssignableFrom(targetType))) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        Class<?> cur = startClass;
        while (cur != null && cur != Object.class) {
            for (Field f : cur.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) && targetType.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f;
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    public static Field findFieldByTypeName(Class<?> startClass, String typeNameFragment, String... preferredNames) {
        if (startClass == null || typeNameFragment == null) return null;
        if (preferredNames != null) {
            for (String name : preferredNames) {
                Field f = findFieldByNameInHierarchy(startClass, name);
                if (f != null && f.getType().getName().contains(typeNameFragment)) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        Class<?> cur = startClass;
        while (cur != null && cur != Object.class) {
            for (Field f : cur.getDeclaredFields()) {
                if (f.getType().getName().contains(typeNameFragment)) {
                    f.setAccessible(true);
                    return f;
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    public static List<Field> findAllFieldsByType(Class<?> startClass, Class<?> targetType) {
        List<Field> out = new ArrayList<>();
        Class<?> cur = startClass;
        while (cur != null && cur != Object.class) {
            for (Field f : cur.getDeclaredFields()) {
                if (targetType.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    out.add(f);
                }
            }
            cur = cur.getSuperclass();
        }
        return out;
    }

    public static Field findFieldByNameInHierarchy(Class<?> startClass, String name) {
        Class<?> cur = startClass;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    public static Method findMethod(Class<?> startClass, String name, Class<?>... paramTypes) {
        Class<?> cur = startClass;
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod(name, paramTypes);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    public static Method findZeroArgMethodByReturnType(Class<?> startClass, Class<?> returnType, String... preferredNames) {
        if (preferredNames != null) {
            for (String name : preferredNames) {
                Method m = findMethod(startClass, name);
                if (m != null && m.getParameterTypes().length == 0
                        && (returnType == Object.class || returnType.isAssignableFrom(m.getReturnType()))) {
                    return m;
                }
            }
        }
        Class<?> cur = startClass;
        while (cur != null && cur != Object.class) {
            for (Method m : cur.getDeclaredMethods()) {
                if (m.getParameterTypes().length == 0
                        && (returnType == Object.class || returnType.isAssignableFrom(m.getReturnType()))) {
                    m.setAccessible(true);
                    return m;
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    public static Class<?>[] collectAllInterfaces(Class<?> targetClass, Class<?> primaryInterface) {
        Set<Class<?>> set = new LinkedHashSet<>();
        if (primaryInterface != null && primaryInterface.isInterface()) {
            set.add(primaryInterface);
        }
        Class<?> cur = targetClass;
        while (cur != null && cur != Object.class) {
            set.addAll(Arrays.asList(cur.getInterfaces()));
            cur = cur.getSuperclass();
        }
        return set.toArray(new Class<?>[0]);
    }

    public static <T> T newInstance(Class<T> cls) throws Exception {
        if (cls == null) {
            throw new IllegalArgumentException("Target class is null");
        }
        Constructor<T> ctor = cls.getDeclaredConstructor();
        if (!ctor.isAccessible()) {
            ctor.setAccessible(true);
        }
        return ctor.newInstance();
    }
}
