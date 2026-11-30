package com.example.clonespace.stub;

import android.content.ContentProvider;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentValues;
import android.content.OperationApplicationException;
import android.content.pm.ProviderInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;

import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.log.SandboxLog;

import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sandbox proxy ContentProvider spanning processes :p0..:p9.
 * Shares the exact ContentProvider map initialized by VirtualAppRuntime before Application.onCreate(),
 * falling back to lazy instantiation for multi-process/late providers and forwarding file/asset opens.
 */
public abstract class StubProvider extends ContentProvider {
    private static final String TAG = "StubProvider";
    private final Map<String, ContentProvider> fallbackProviders = new ConcurrentHashMap<>();

    @Override
    public boolean onCreate() {
        return true;
    }

    private ContentProvider resolveTargetProvider(Uri uri) {
        VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
        if (runtime == null || uri == null) {
            return null;
        }
        String authority = uri.getAuthority();
        if (authority == null) return null;

        ContentProvider startup = runtime.getProviderForAuthority(authority);
        if (startup != null) return startup;

        ContentProvider cached = fallbackProviders.get(authority);
        if (cached != null) return cached;

        if (runtime.getParsedManifest() == null) return null;
        ProviderInfo pi = runtime.getParsedManifest().providerAuthorityMap.get(authority);
        if (pi == null || pi.name == null) return null;

        try {
            Class<?> cls = runtime.getClassLoader().loadClass(pi.name);
            ContentProvider cp = (ContentProvider) ReflectHelper.newInstance(cls);
            cp.attachInfo(runtime.getVirtualContext(), pi);
            runtime.registerStartupProvider(pi, cp);
            fallbackProviders.put(authority, cp);
            return cp;
        } catch (Throwable t) {
            SandboxLog.diagFailure("PROVIDER_INIT", "StubProvider.resolveTargetProvider",
                    "Failed creating virtual provider " + pi.name + " auth=" + authority, t);
            return null;
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        ContentProvider target = resolveTargetProvider(uri);
        return target != null ? target.query(uri, projection, selection, selectionArgs, sortOrder) : null;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, Bundle queryArgs, CancellationSignal cancellationSignal) {
        ContentProvider target = resolveTargetProvider(uri);
        if (target != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                return target.query(uri, projection, queryArgs, cancellationSignal);
            }
            return target.query(uri, projection, null, null, null, cancellationSignal);
        }
        return null;
    }

    @Override
    public String getType(Uri uri) {
        ContentProvider target = resolveTargetProvider(uri);
        return target != null ? target.getType(uri) : null;
    }

    @Override
    public String[] getStreamTypes(Uri uri, String mimeTypeFilter) {
        ContentProvider target = resolveTargetProvider(uri);
        return target != null ? target.getStreamTypes(uri, mimeTypeFilter) : null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        ContentProvider target = resolveTargetProvider(uri);
        return target != null ? target.insert(uri, values) : null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values, Bundle extras) {
        ContentProvider target = resolveTargetProvider(uri);
        if (target != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                return target.insert(uri, values, extras);
            }
            return target.insert(uri, values);
        }
        return null;
    }

    @Override
    public int bulkInsert(Uri uri, ContentValues[] values) {
        ContentProvider target = resolveTargetProvider(uri);
        return target != null ? target.bulkInsert(uri, values) : 0;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        ContentProvider target = resolveTargetProvider(uri);
        return target != null ? target.delete(uri, selection, selectionArgs) : 0;
    }

    @Override
    public int delete(Uri uri, Bundle extras) {
        ContentProvider target = resolveTargetProvider(uri);
        if (target != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                return target.delete(uri, extras);
            }
            return target.delete(uri, null, null);
        }
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        ContentProvider target = resolveTargetProvider(uri);
        return target != null ? target.update(uri, values, selection, selectionArgs) : 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, Bundle extras) {
        ContentProvider target = resolveTargetProvider(uri);
        if (target != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                return target.update(uri, values, extras);
            }
            return target.update(uri, values, null, null);
        }
        return 0;
    }

    @Override
    public ContentProviderResult[] applyBatch(ArrayList<ContentProviderOperation> operations)
            throws OperationApplicationException {
        if (operations != null && !operations.isEmpty() && operations.get(0) != null) {
            ContentProvider target = resolveTargetProvider(operations.get(0).getUri());
            if (target != null) {
                return target.applyBatch(operations);
            }
        }
        return super.applyBatch(operations);
    }

    @Override
    public ContentProviderResult[] applyBatch(String authority, ArrayList<ContentProviderOperation> operations)
            throws OperationApplicationException {
        if (authority != null && !authority.isEmpty()) {
            ContentProvider target = resolveTargetProvider(Uri.parse("content://" + authority));
            if (target != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    return target.applyBatch(authority, operations);
                }
                return target.applyBatch(operations);
            }
        }
        return applyBatch(operations);
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        ContentProvider target = resolveTargetProvider(uri);
        if (target != null) {
            return target.openFile(uri, mode);
        }
        return super.openFile(uri, mode);
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode, CancellationSignal signal) throws FileNotFoundException {
        ContentProvider target = resolveTargetProvider(uri);
        if (target != null) {
            return target.openFile(uri, mode, signal);
        }
        return super.openFile(uri, mode, signal);
    }

    @Override
    public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
        ContentProvider target = resolveTargetProvider(uri);
        if (target != null) {
            return target.openAssetFile(uri, mode);
        }
        return super.openAssetFile(uri, mode);
    }

    @Override
    public AssetFileDescriptor openAssetFile(Uri uri, String mode, CancellationSignal signal) throws FileNotFoundException {
        ContentProvider target = resolveTargetProvider(uri);
        if (target != null) {
            return target.openAssetFile(uri, mode, signal);
        }
        return super.openAssetFile(uri, mode, signal);
    }

    @Override
    public AssetFileDescriptor openTypedAssetFile(Uri uri, String mimeTypeFilter, Bundle opts) throws FileNotFoundException {
        ContentProvider target = resolveTargetProvider(uri);
        if (target != null) {
            return target.openTypedAssetFile(uri, mimeTypeFilter, opts);
        }
        return super.openTypedAssetFile(uri, mimeTypeFilter, opts);
    }

    @Override
    public AssetFileDescriptor openTypedAssetFile(Uri uri, String mimeTypeFilter, Bundle opts, CancellationSignal signal)
            throws FileNotFoundException {
        ContentProvider target = resolveTargetProvider(uri);
        if (target != null) {
            return target.openTypedAssetFile(uri, mimeTypeFilter, opts, signal);
        }
        return super.openTypedAssetFile(uri, mimeTypeFilter, opts, signal);
    }

    @Override
    public Bundle call(String authority, String method, String arg, Bundle extras) {
        if (authority != null && !authority.isEmpty()) {
            ContentProvider target = resolveTargetProvider(Uri.parse("content://" + authority));
            if (target != null) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        Bundle res = target.call(authority, method, arg, extras);
                        if (res != null) return res;
                    } else {
                        Bundle res = target.call(method, arg, extras);
                        if (res != null) return res;
                    }
                } catch (Throwable t) {
                    SandboxLog.w(TAG, "Provider call(auth=" + authority + ") warning: " + t.getMessage());
                }
            }
        }
        return call(method, arg, extras);
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
        if (runtime != null) {
            for (ContentProvider cp : runtime.getAllStartupProviders()) {
                try {
                    Bundle res = cp.call(method, arg, extras);
                    if (res != null) return res;
                } catch (Throwable t) {
                    SandboxLog.w(TAG, "Provider call() warning on " + cp.getClass().getName() + ": " + t.getMessage());
                }
            }
            if (runtime.getParsedManifest() != null) {
                for (ProviderInfo pi : runtime.getParsedManifest().providerList) {
                    if (pi == null || pi.authority == null) continue;
                    try {
                        Uri probeUri = Uri.parse("content://" + pi.authority.split(";")[0].trim());
                        ContentProvider cp = resolveTargetProvider(probeUri);
                        if (cp != null) {
                            Bundle res = cp.call(method, arg, extras);
                            if (res != null) return res;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return super.call(method, arg, extras);
    }

    public static final class P0 extends StubProvider {}
    public static final class P1 extends StubProvider {}
    public static final class P2 extends StubProvider {}
    public static final class P3 extends StubProvider {}
    public static final class P4 extends StubProvider {}
    public static final class P5 extends StubProvider {}
    public static final class P6 extends StubProvider {}
    public static final class P7 extends StubProvider {}
    public static final class P8 extends StubProvider {}
    public static final class P9 extends StubProvider {}
}
