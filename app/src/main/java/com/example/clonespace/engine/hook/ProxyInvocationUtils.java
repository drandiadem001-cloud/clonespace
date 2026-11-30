package com.example.clonespace.engine.hook;

import com.example.clonespace.log.SandboxLog;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.UndeclaredThrowableException;

/**
 * Shared dynamic-proxy invocation helper used by all java.lang.reflect.InvocationHandler classes:
 * - Executes pre/post hook interception safely; failures are logged without throwing.
 * - Unwraps InvocationTargetException and UndeclaredThrowableException to their true root cause.
 * - Wraps undeclared checked exceptions in RuntimeException so Proxy never emits UndeclaredThrowableException.
 */
public final class ProxyInvocationUtils {
    private ProxyInvocationUtils() {}

    public static Object invokeTarget(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getTargetException() != null ? ite.getTargetException() : ite;
            throw adaptExceptionForMethod(method, cause);
        }
    }

    public static Throwable unwrapUndeclared(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 12) {
            if (cur instanceof UndeclaredThrowableException) {
                Throwable undeclared = ((UndeclaredThrowableException) cur).getUndeclaredThrowable();
                if (undeclared != null && undeclared != cur) {
                    cur = undeclared;
                    continue;
                }
                if (cur.getCause() != null && cur.getCause() != cur) {
                    cur = cur.getCause();
                    continue;
                }
            } else if (cur instanceof InvocationTargetException) {
                Throwable targetEx = ((InvocationTargetException) cur).getTargetException();
                if (targetEx != null && targetEx != cur) {
                    cur = targetEx;
                    continue;
                }
                if (cur.getCause() != null && cur.getCause() != cur) {
                    cur = cur.getCause();
                    continue;
                }
            }
            break;
        }
        return cur;
    }

    public static Throwable adaptExceptionForMethod(Method method, Throwable cause) {
        if (cause == null) {
            return new RuntimeException("Unknown invocation failure");
        }
        Throwable unwrapped = unwrapUndeclared(cause);
        if (unwrapped instanceof RuntimeException || unwrapped instanceof Error) {
            return unwrapped;
        }
        if (method != null) {
            Class<?>[] declared = method.getExceptionTypes();
            if (declared != null) {
                for (Class<?> exType : declared) {
                    if (exType != null && exType.isAssignableFrom(unwrapped.getClass())) {
                        return unwrapped;
                    }
                }
            }
        }
        return new RuntimeException(unwrapped);
    }

    public static void logHookWarning(String tag, String methodName, Throwable t) {
        try {
            Throwable real = unwrapUndeclared(t);
            String msg = real != null ? (real.getClass().getSimpleName() + ": " + real.getMessage()) : "unknown";
            SandboxLog.w(tag, "Hook interception fallback on " + methodName + ": " + msg);
            com.example.clonespace.log.SecurityMonitor.onHookWarning(tag, methodName, real != null ? real : t);
        } catch (Throwable ignored) {
        }
    }
}
