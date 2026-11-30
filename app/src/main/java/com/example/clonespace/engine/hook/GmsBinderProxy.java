package com.example.clonespace.engine.hook;

import android.content.ComponentName;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;
import android.text.TextUtils;

import com.example.clonespace.log.SandboxLog;

import java.io.FileDescriptor;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Intercepts bound Google Play Services IBinder connections inside :p0..:p9:
 * - Wraps IGmsServiceBroker AND all other com.google.android.gms.* / com.google.firebase.*
 *   service binders (e.g. IMeasurementService) at both bindService and IServiceConnection.
 * - Preserves every GMS/Firebase request Parcel unchanged. Opaque SafeParcelable/Binder payloads
 *   must never be string-scanned or rewritten because this mutates authentication parameters.
 * - Wraps IGmsCallbacks and returned service binders only, to retain sandbox service routing.
 */
public final class GmsBinderProxy extends Binder {
    private static final String TAG = "GmsBinderProxy";
    public static final String GMS_BROKER_DESCRIPTOR = "com.google.android.gms.common.internal.IGmsServiceBroker";
    public static final String IGMS_CALLBACKS_DESCRIPTOR = "com.google.android.gms.common.internal.IGmsCallbacks";
    private static final String I_SERVICE_CONNECTION_DESCRIPTOR = "android.app.IServiceConnection";
    public static final int TRANSACTION_GET_SERVICE = IBinder.FIRST_CALL_TRANSACTION + 45; // 46
    private static final int TRANSACTION_ON_POST_INIT_COMPLETE = IBinder.FIRST_CALL_TRANSACTION; // 1
    private static final int TRANSACTION_ON_POST_INIT_WITH_CONNECTION_INFO = IBinder.FIRST_CALL_TRANSACTION + 2; // 3

    private static final Map<IBinder, WeakReference<Object>> wrappedIServiceConnCache = new WeakHashMap<>();

    private final IBinder remote;
    private final String hostPkg;
    private final String clonePkg;

    private GmsBinderProxy(IBinder remote, String hostPkg, String clonePkg) {
        this.remote = remote;
        this.hostPkg = hostPkg;
        this.clonePkg = clonePkg;
    }

    public static boolean isGmsBinderDescriptor(String desc) {
        if (desc == null || desc.isEmpty()) return false;
        return GMS_BROKER_DESCRIPTOR.equals(desc)
                || desc.startsWith("com.google.android.gms.")
                || desc.startsWith("com.google.firebase.")
                || desc.startsWith("com.android.vending.");
    }

    public static boolean isPackageVerificationErrorMessage(String msg) {
        if (msg == null || msg.isEmpty()) return false;
        return msg.contains("PackageVerificationRslt")
                || msg.contains("GoogleCertificatesRslt")
                || msg.contains("Caller isn't signed with recognized keys")
                || msg.contains("Unknown calling package name")
                || (msg.contains("not allowed: pkg=") && msg.contains("sha256="));
    }

    public static boolean isPackageVerificationSecurityException(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 16) {
            if (cur instanceof SecurityException && isPackageVerificationErrorMessage(cur.getMessage())) {
                return true;
            }
            if (cur instanceof java.lang.reflect.UndeclaredThrowableException) {
                Throwable undeclared = ((java.lang.reflect.UndeclaredThrowableException) cur).getUndeclaredThrowable();
                if (undeclared != null && undeclared != cur) {
                    cur = undeclared;
                    depth++;
                    continue;
                }
            }
            if (cur instanceof java.lang.reflect.InvocationTargetException) {
                Throwable target = ((java.lang.reflect.InvocationTargetException) cur).getTargetException();
                if (target != null && target != cur) {
                    cur = target;
                    depth++;
                    continue;
                }
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    public static boolean isGmsBinder(IBinder binder) {
        if (binder == null) return false;
        if (binder instanceof GmsBinderProxy) return true;
        try {
            return isGmsBinderDescriptor(binder.getInterfaceDescriptor());
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isGmsBrokerBinder(IBinder binder) {
        if (binder == null) return false;
        if (binder instanceof GmsBinderProxy) {
            return GMS_BROKER_DESCRIPTOR.equals(((GmsBinderProxy) binder).getInterfaceDescriptor());
        }
        try {
            String desc = binder.getInterfaceDescriptor();
            return GMS_BROKER_DESCRIPTOR.equals(desc);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static IBinder wrapIfNeeded(IBinder binder, String hostPkg, String clonePkg) {
        if (binder == null || TextUtils.isEmpty(hostPkg)) return binder;
        if (binder instanceof GmsBinderProxy) return binder;
        if (!isGmsBinder(binder)) return binder;
        return new GmsBinderProxy(binder, hostPkg, clonePkg);
    }

    private static IBinder wrapCallbackReturnedBinder(IBinder binder, String hostPkg, String clonePkg) {
        if (binder == null || TextUtils.isEmpty(hostPkg)) return binder;
        if (binder instanceof GmsBinderProxy) return binder;
        try {
            String desc = binder.getInterfaceDescriptor();
            if (desc == null || desc.isEmpty() || isGmsBinderDescriptor(desc) || desc.startsWith("com.google.")) {
                return new GmsBinderProxy(binder, hostPkg, clonePkg);
            }
        } catch (Throwable ignored) {
            return new GmsBinderProxy(binder, hostPkg, clonePkg);
        }
        return binder;
    }

    public static ServiceConnection wrapServiceConnection(
            ServiceConnection orig,
            String hostPkg,
            String clonePkg) {
        if (orig == null || TextUtils.isEmpty(hostPkg)) return orig;
        return new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                IBinder effective = wrapIfNeeded(service, hostPkg, clonePkg);
                orig.onServiceConnected(name, effective);
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                orig.onServiceDisconnected(name);
            }

            @Override
            public void onBindingDied(ComponentName name) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    try {
                        orig.onBindingDied(name);
                    } catch (AbstractMethodError ignored) {
                    }
                }
            }

            @Override
            public void onNullBinding(ComponentName name) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        orig.onNullBinding(name);
                    } catch (AbstractMethodError ignored) {
                    }
                }
            }
        };
    }

    public static Object wrapIServiceConnection(Object origConn, String hostPkg, String clonePkg) {
        if (origConn == null || TextUtils.isEmpty(hostPkg) || !(origConn instanceof IInterface)) {
            return origConn;
        }
        try {
            IBinder realBinder = ((IInterface) origConn).asBinder();
            if (realBinder == null) return origConn;

            synchronized (wrappedIServiceConnCache) {
                WeakReference<Object> cachedRef = wrappedIServiceConnCache.get(realBinder);
                Object cached = cachedRef != null ? cachedRef.get() : null;
                if (cached != null) return cached;
            }

            Class<?> iServiceConnCls = Class.forName(I_SERVICE_CONNECTION_DESCRIPTOR);
            if (!iServiceConnCls.isInstance(origConn)) {
                return origConn;
            }

            ServiceConnectionBinderWrapper binderWrapper =
                    new ServiceConnectionBinderWrapper(realBinder, hostPkg, clonePkg);
            Object proxy = Proxy.newProxyInstance(
                    iServiceConnCls.getClassLoader(),
                    new Class<?>[]{iServiceConnCls},
                    new IServiceConnectionInvocationHandler(origConn, binderWrapper, hostPkg, clonePkg)
            );

            synchronized (wrappedIServiceConnCache) {
                wrappedIServiceConnCache.put(realBinder, new WeakReference<>(proxy));
            }
            return proxy;
        } catch (Throwable t) {
            SandboxLog.w(TAG, "wrapIServiceConnection skipped: " + t.getMessage());
            return origConn;
        }
    }

    public static Object findWrappedIServiceConnection(Object origConn) {
        if (!(origConn instanceof IInterface)) return origConn;
        try {
            IBinder realBinder = ((IInterface) origConn).asBinder();
            if (realBinder == null) return origConn;
            synchronized (wrappedIServiceConnCache) {
                WeakReference<Object> ref = wrappedIServiceConnCache.get(realBinder);
                Object wrapped = ref != null ? ref.get() : null;
                return wrapped != null ? wrapped : origConn;
            }
        } catch (Throwable ignored) {
            return origConn;
        }
    }

    @Override
    public String getInterfaceDescriptor() {
        try {
            String desc = remote.getInterfaceDescriptor();
            return desc != null ? desc : GMS_BROKER_DESCRIPTOR;
        } catch (Throwable ignored) {
            return GMS_BROKER_DESCRIPTOR;
        }
    }

    @Override
    public boolean pingBinder() {
        return remote.pingBinder();
    }

    @Override
    public boolean isBinderAlive() {
        return remote.isBinderAlive();
    }

    @Override
    public IInterface queryLocalInterface(String descriptor) {
        return null;
    }

    @Override
    public void dump(FileDescriptor fd, String[] args) {
        try {
            remote.dump(fd, args);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void linkToDeath(DeathRecipient recipient, int flags) {
        try {
            remote.linkToDeath(recipient, flags);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public boolean unlinkToDeath(DeathRecipient recipient, int flags) {
        return remote.unlinkToDeath(recipient, flags);
    }

    public static final int SAFE_PARCEL_OBJECT_MAGIC = 0x4F45;
    public static final int FIELD_CALLING_PACKAGE = 4;

    public static boolean isSafeParcelObjectHeader(int header) {
        return (header & 0xFFFF) == SAFE_PARCEL_OBJECT_MAGIC;
    }

    public static int decodeSafeParcelFieldId(int header) {
        return header & 0xFFFF;
    }

    public static int decodeSafeParcelPayloadSize(int header) {
        return (header >>> 16) & 0xFFFF;
    }

    public static int encodeSafeParcelShortHeader(int idOrMagic, int payloadSize) {
        return ((payloadSize & 0xFFFF) << 16) | (idOrMagic & 0xFFFF);
    }

    public static int computeUpdatedSafeParcelObjectSize(int originalObjSize, int oldFieldBytes, int newFieldBytes) {
        return originalObjSize - oldFieldBytes + newFieldBytes;
    }

    public static boolean shouldRewriteCallingPackage(String callingPkg, String hostPkg, String clonePkg) {
        if (callingPkg == null || callingPkg.isEmpty() || hostPkg == null || hostPkg.isEmpty()) {
            return false;
        }
        if (callingPkg.equals(hostPkg)) {
            return false;
        }
        return clonePkg == null || clonePkg.isEmpty() || callingPkg.equals(clonePkg);
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        String desc = getInterfaceDescriptor();
        if (data != null && code == TRANSACTION_GET_SERVICE && GMS_BROKER_DESCRIPTOR.equals(desc)) {
            Parcel rewritten = null;
            try {
                rewritten = rewriteGetServiceBrokerTransaction(data, hostPkg, clonePkg);
            } catch (Throwable t) {
                SandboxLog.w(TAG, "GMS broker rewrite skipped; forwarding original request: " + t.getMessage());
                com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                        null, "GMS_AUDIT", "GMS_BROKER_REWRITE_SKIPPED",
                        "IGmsServiceBroker.getService", t.getMessage(), t);
            }
            if (rewritten != null) {
                try {
                    return remote.transact(code, rewritten, reply, flags);
                } finally {
                    rewritten.recycle();
                }
            }
        }
        if (data != null) {
            data.setDataPosition(0);
        }
        return remote.transact(code, data, reply, flags);
    }

    /**
     * Rewrites IGmsCallbacks (wrapping returned binders) AND strictly rewrites ONLY
     * GetServiceRequest SafeParcel field #4 (callingPackage: clonePkg -> hostPkg) inside
     * IGmsServiceBroker.getService(). All other fields, scopes, Bundles, and non-broker
     * GMS/OAuth parcels remain untouched byte-for-byte.
     */
    static Parcel rewriteGetServiceBrokerTransaction(Parcel data, String hostPkg, String clonePkg) {
        if (data == null || TextUtils.isEmpty(hostPkg)) return null;
        try {
            data.setDataPosition(0);
            data.enforceInterface(GMS_BROKER_DESCRIPTOR);
            int callbackBinderPosition = data.dataPosition();
            IBinder callbacks = data.readStrongBinder();
            int requestStart = data.dataPosition();

            boolean wrapCallback = callbacks != null && !(callbacks instanceof GmsCallbacksProxy);
            IBinder effectiveCb = wrapCallback
                    ? new GmsCallbacksProxy(callbacks, hostPkg, clonePkg)
                    : callbacks;

            // Try targeted SafeParcel field #4 (callingPackage) rewrite
            if (requestStart + 8 <= data.dataSize()) {
                int nonNullMarker = data.readInt();
                if (nonNullMarker == 1) {
                    int objHeaderPos = data.dataPosition();
                    int objHeader = data.readInt();
                    if (isSafeParcelObjectHeader(objHeader)) {
                        int objLen = decodeSafeParcelPayloadSize(objHeader);
                        boolean extendedObjHeader = (objLen == 0xFFFF);
                        if (extendedObjHeader && data.dataPosition() + 4 <= data.dataSize()) {
                            objLen = data.readInt();
                        }
                        int objPayloadStart = data.dataPosition();
                        int objEnd = objPayloadStart + objLen;
                        if (objLen > 0 && objEnd <= data.dataSize()) {
                            while (data.dataPosition() + 4 <= objEnd) {
                                int fieldHeaderPos = data.dataPosition();
                                int fieldHeader = data.readInt();
                                int fieldId = decodeSafeParcelFieldId(fieldHeader);
                                int fieldLen = decodeSafeParcelPayloadSize(fieldHeader);
                                boolean extendedField = (fieldLen == 0xFFFF);
                                if (extendedField) {
                                    if (data.dataPosition() + 4 > objEnd) break;
                                    fieldLen = data.readInt();
                                }
                                int fieldPayloadStart = data.dataPosition();
                                int fieldEnd = fieldPayloadStart + fieldLen;
                                if (fieldLen < 0 || fieldEnd > objEnd) {
                                    break;
                                }
                                if (fieldId == FIELD_CALLING_PACKAGE) {
                                    String callingPkg = data.readString();
                                    if (shouldRewriteCallingPackage(callingPkg, hostPkg, clonePkg)) {
                                        Parcel out = Parcel.obtain();
                                        try {
                                            out.appendFrom(data, 0, callbackBinderPosition);
                                            out.writeStrongBinder(effectiveCb);
                                            int outRequestStart = out.dataPosition();
                                            int prefixLen = fieldHeaderPos - requestStart;
                                            if (prefixLen > 0) {
                                                out.appendFrom(data, requestStart, prefixLen);
                                            }
                                            int outObjHeaderPos = outRequestStart + (objHeaderPos - requestStart);
                                            int outObjPayloadStart = outRequestStart + (objPayloadStart - requestStart);

                                            int outFieldHeaderPos = out.dataPosition();
                                            out.writeInt(0); // placeholder for field header
                                            int outFieldPayloadStart = out.dataPosition();
                                            out.writeString(hostPkg);
                                            int newFieldLen = out.dataPosition() - outFieldPayloadStart;
                                            if (newFieldLen >= 0xFFFF) {
                                                out.recycle();
                                                break;
                                            }

                                            int objRestLen = objEnd - fieldEnd;
                                            if (objRestLen > 0) {
                                                out.appendFrom(data, fieldEnd, objRestLen);
                                            }
                                            int newObjLen = out.dataPosition() - outObjPayloadStart;
                                            if (!extendedObjHeader && newObjLen >= 0xFFFF) {
                                                out.recycle();
                                                break;
                                            }

                                            int tailLen = data.dataSize() - objEnd;
                                            if (tailLen > 0) {
                                                out.appendFrom(data, objEnd, tailLen);
                                            }

                                            out.setDataPosition(outFieldHeaderPos);
                                            out.writeInt(encodeSafeParcelShortHeader(FIELD_CALLING_PACKAGE, newFieldLen));
                                            out.setDataPosition(outObjHeaderPos);
                                            if (!extendedObjHeader) {
                                                out.writeInt(encodeSafeParcelShortHeader(SAFE_PARCEL_OBJECT_MAGIC, newObjLen));
                                            } else {
                                                out.writeInt(encodeSafeParcelShortHeader(SAFE_PARCEL_OBJECT_MAGIC, 0xFFFF));
                                                out.writeInt(newObjLen);
                                            }
                                            out.setDataPosition(0);
                                            return out;
                                        } catch (Throwable t) {
                                            out.recycle();
                                            break;
                                        }
                                    }
                                    break;
                                }
                                data.setDataPosition(fieldEnd);
                            }
                        }
                    }
                }
            }

            if (!wrapCallback) {
                return null;
            }
            Parcel out = Parcel.obtain();
            try {
                out.appendFrom(data, 0, callbackBinderPosition);
                out.writeStrongBinder(effectiveCb);
                int remaining = data.dataSize() - requestStart;
                if (remaining > 0) {
                    out.appendFrom(data, requestStart, remaining);
                }
                out.setDataPosition(0);
                return out;
            } catch (Throwable t) {
                out.recycle();
                return null;
            }
        } catch (Throwable t) {
            return null;
        } finally {
            try {
                data.setDataPosition(0);
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class GmsCallbacksProxy extends Binder {
        private final IBinder realCallbacks;
        private final String hostPkg;
        private final String clonePkg;

        GmsCallbacksProxy(IBinder realCallbacks, String hostPkg, String clonePkg) {
            this.realCallbacks = realCallbacks;
            this.hostPkg = hostPkg;
            this.clonePkg = clonePkg;
        }

        @Override
        public String getInterfaceDescriptor() {
            try {
                String desc = realCallbacks.getInterfaceDescriptor();
                return desc != null ? desc : IGMS_CALLBACKS_DESCRIPTOR;
            } catch (Throwable ignored) {
                return IGMS_CALLBACKS_DESCRIPTOR;
            }
        }

        @Override
        public boolean pingBinder() {
            return realCallbacks.pingBinder();
        }

        @Override
        public boolean isBinderAlive() {
            return realCallbacks.isBinderAlive();
        }

        @Override
        public IInterface queryLocalInterface(String descriptor) {
            return null;
        }

        @Override
        public void dump(FileDescriptor fd, String[] args) {
            try {
                realCallbacks.dump(fd, args);
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void linkToDeath(DeathRecipient recipient, int flags) {
            try {
                realCallbacks.linkToDeath(recipient, flags);
            } catch (Throwable ignored) {
            }
        }

        @Override
        public boolean unlinkToDeath(DeathRecipient recipient, int flags) {
            return realCallbacks.unlinkToDeath(recipient, flags);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (data != null && (code == TRANSACTION_ON_POST_INIT_COMPLETE
                    || code == TRANSACTION_ON_POST_INIT_WITH_CONNECTION_INFO)) {
                try {
                    data.setDataPosition(0);
                    data.enforceInterface(IGMS_CALLBACKS_DESCRIPTOR);
                    int statusCode = data.readInt();
                    IBinder serviceBinder = data.readStrongBinder();
                    if (serviceBinder != null && !(serviceBinder instanceof GmsBinderProxy)) {
                        int tailStart = data.dataPosition();
                        IBinder wrapped = wrapCallbackReturnedBinder(serviceBinder, hostPkg, clonePkg);
                        if (wrapped != serviceBinder) {
                            Parcel out = Parcel.obtain();
                            try {
                                out.writeInterfaceToken(IGMS_CALLBACKS_DESCRIPTOR);
                                out.writeInt(statusCode);
                                out.writeStrongBinder(wrapped);
                                int tailLen = data.dataSize() - tailStart;
                                if (tailLen > 0) {
                                    out.appendFrom(data, tailStart, tailLen);
                                }
                                out.setDataPosition(0);
                                return realCallbacks.transact(code, out, reply, flags);
                            } finally {
                                out.recycle();
                            }
                        }
                    }
                } catch (Throwable t) {
                    SandboxLog.w(TAG, "IGmsCallbacks wrap passthrough: " + t.getMessage());
                    com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                            null, "GMS_AUDIT", "GMS_CALLBACK_PASSTHROUGH",
                            "IGmsCallbacks.onTransact code=" + code, t.getMessage(), t);
                } finally {
                    try {
                        data.setDataPosition(0);
                    } catch (Throwable ignored) {
                    }
                }
            } else if (data != null) {
                data.setDataPosition(0);
            }
            return realCallbacks.transact(code, data, reply, flags);
        }
    }

    private static final class ServiceConnectionBinderWrapper extends Binder {
        private final IBinder realBinder;
        private final String hostPkg;
        private final String clonePkg;

        ServiceConnectionBinderWrapper(IBinder realBinder, String hostPkg, String clonePkg) {
            this.realBinder = realBinder;
            this.hostPkg = hostPkg;
            this.clonePkg = clonePkg;
        }

        @Override
        public String getInterfaceDescriptor() {
            return I_SERVICE_CONNECTION_DESCRIPTOR;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == IBinder.FIRST_CALL_TRANSACTION && data != null) {
                try {
                    data.setDataPosition(0);
                    data.enforceInterface(I_SERVICE_CONNECTION_DESCRIPTOR);
                    ComponentName comp = (data.readInt() != 0)
                            ? ComponentName.CREATOR.createFromParcel(data) : null;
                    IBinder service = data.readStrongBinder();
                    if (service != null && isGmsBinder(service)) {
                        int tailStart = data.dataPosition();
                        IBinder wrapped = wrapIfNeeded(service, hostPkg, clonePkg);
                        Parcel out = Parcel.obtain();
                        try {
                            out.writeInterfaceToken(I_SERVICE_CONNECTION_DESCRIPTOR);
                            if (comp != null) {
                                out.writeInt(1);
                                comp.writeToParcel(out, 0);
                            } else {
                                out.writeInt(0);
                            }
                            out.writeStrongBinder(wrapped);
                            int remaining = data.dataSize() - tailStart;
                            if (remaining > 0) {
                                out.appendFrom(data, tailStart, remaining);
                            }
                            out.setDataPosition(0);
                            return realBinder.transact(code, out, reply, flags);
                        } finally {
                            out.recycle();
                        }
                    }
                } catch (Throwable t) {
                    SandboxLog.w(TAG, "IServiceConnection onTransact passthrough: " + t.getMessage());
                    com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                            null, "GMS_AUDIT", "GMS_CONN_PASSTHROUGH",
                            "IServiceConnection.onTransact code=" + code, t.getMessage(), t);
                } finally {
                    try {
                        data.setDataPosition(0);
                    } catch (Throwable ignored) {
                    }
                }
            }
            return realBinder.transact(code, data, reply, flags);
        }
    }

    private static final class IServiceConnectionInvocationHandler implements InvocationHandler {
        private final Object origConn;
        private final IBinder wrappedBinder;
        private final String hostPkg;
        private final String clonePkg;

        IServiceConnectionInvocationHandler(Object origConn, IBinder wrappedBinder, String hostPkg, String clonePkg) {
            this.origConn = origConn;
            this.wrappedBinder = wrappedBinder;
            this.hostPkg = hostPkg;
            this.clonePkg = clonePkg;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("asBinder".equals(name) && (args == null || args.length == 0)) {
                return wrappedBinder;
            }
            if ("connected".equals(name) && args != null) {
                for (int i = 0; i < args.length; i++) {
                    if (args[i] instanceof IBinder && isGmsBinder((IBinder) args[i])) {
                        args[i] = wrapIfNeeded((IBinder) args[i], hostPkg, clonePkg);
                    }
                }
            }
            if ("equals".equals(name) && args != null && args.length == 1) {
                return proxy == args[0] || origConn.equals(args[0]);
            }
            return ProxyInvocationUtils.invokeTarget(origConn, method, args);
        }
    }
}
