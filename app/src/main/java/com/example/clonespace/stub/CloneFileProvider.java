package com.example.clonespace.stub;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import com.example.clonespace.engine.VirtualAppRepository;

import java.io.File;
import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Host File ContentProvider (${applicationId}.fileprovider) allowing cloned apps and the host
 * file explorer to safely share/open files across process and scoped-storage boundaries via
 * content:// URIs without triggering FileUriExposedException.
 */
public final class CloneFileProvider extends ContentProvider {
    private static final String[] DEFAULT_COLUMNS = {
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE
    };
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public static String getAuthority(Context context) {
        String pkg = context != null ? context.getPackageName() : "com.aistudio.clonespace.vbxkrm";
        return pkg + ".fileprovider";
    }

    public static Uri getUriForFile(Context context, File file) {
        if (context == null || file == null) return null;
        String canonicalPath;
        try {
            canonicalPath = file.getCanonicalPath();
        } catch (Throwable t) {
            canonicalPath = file.getAbsolutePath();
        }
        if (!isPathAllowedForContext(context, canonicalPath)) {
            return null;
        }
        String parentPath = new File(canonicalPath).getParent();
        if (parentPath == null || parentPath.isEmpty()) {
            parentPath = "/";
        }
        String token = encodePathToken(parentPath);
        return new Uri.Builder()
                .scheme("content")
                .authority(getAuthority(context))
                .appendPath("fs")
                .appendPath(token)
                .appendPath(file.getName())
                .build();
    }

    public static File resolveFileFromUri(Context context, Uri uri) {
        if (context == null || uri == null) return null;
        if (!"content".equalsIgnoreCase(uri.getScheme())) return null;
        if (!getAuthority(context).equals(uri.getAuthority())) return null;
        List<String> segs = uri.getPathSegments();
        if (segs == null || segs.size() < 3 || !"fs".equals(segs.get(0))) {
            return null;
        }
        String parentPath = decodePathToken(segs.get(1));
        String fileName = segs.get(2);
        if (parentPath == null || parentPath.isEmpty() || fileName == null || fileName.isEmpty()) {
            return null;
        }
        if (fileName.contains("/") || fileName.contains("\\") || "..".equals(fileName) || ".".equals(fileName)) {
            return null;
        }
        File candidate = new File(parentPath, fileName);
        String canonical;
        try {
            canonical = candidate.getCanonicalPath();
        } catch (Throwable t) {
            canonical = candidate.getAbsolutePath();
        }
        if (!isPathAllowedForContext(context, canonical)) {
            return null;
        }
        return new File(canonical);
    }

    public static String encodePathToken(String path) {
        if (path == null) return "";
        byte[] bytes = path.getBytes(StandardCharsets.UTF_8);
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    public static String decodePathToken(String token) {
        if (token == null || token.isEmpty() || (token.length() % 2) != 0) {
            return null;
        }
        byte[] bytes = new byte[token.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            int hi = Character.digit(token.charAt(i * 2), 16);
            int lo = Character.digit(token.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            bytes[i] = (byte) ((hi << 4) | lo);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    public static boolean isPathAllowedForContext(Context context, String canonicalPath) {
        if (canonicalPath == null || canonicalPath.isEmpty()) return false;
        List<String> roots = new ArrayList<>();
        if (context != null) {
            try {
                File vRoot = VirtualAppRepository.getInstance(context).getVirtualRootDir();
                if (vRoot != null) roots.add(vRoot.getCanonicalPath());
            } catch (Throwable ignored) {
            }
            try {
                File cacheDir = context.getCacheDir();
                if (cacheDir != null) roots.add(cacheDir.getCanonicalPath());
            } catch (Throwable ignored) {
            }
            try {
                File filesDir = context.getFilesDir();
                if (filesDir != null) roots.add(filesDir.getCanonicalPath());
            } catch (Throwable ignored) {
            }
            try {
                File extDir = context.getExternalFilesDir(null);
                if (extDir != null) roots.add(extDir.getCanonicalPath());
            } catch (Throwable ignored) {
            }
        }
        try {
            File envExt = Environment.getExternalStorageDirectory();
            if (envExt != null) roots.add(envExt.getCanonicalPath());
        } catch (Throwable ignored) {
        }
        roots.add("/storage/emulated/0");
        roots.add("/sdcard");
        roots.add("/storage/self/primary");
        roots.add("/mnt/sdcard");
        return isPathWithinAllowedRoots(canonicalPath, roots);
    }

    public static boolean isPathWithinAllowedRoots(String canonicalPath, List<String> allowedRoots) {
        if (canonicalPath == null || canonicalPath.isEmpty() || allowedRoots == null) return false;
        if (canonicalPath.contains("/../") || canonicalPath.endsWith("/..")) return false;
        for (String root : allowedRoots) {
            if (root == null || root.isEmpty()) continue;
            String cleanRoot = trimTrailingSlashes(root);
            if (canonicalPath.equals(cleanRoot) || canonicalPath.startsWith(cleanRoot + "/")) {
                return true;
            }
        }
        return false;
    }

    private static String trimTrailingSlashes(String s) {
        int len = s.length();
        while (len > 1 && s.charAt(len - 1) == '/') {
            len--;
        }
        return s.substring(0, len);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File file = resolveFileFromUri(getContext(), uri);
        if (file == null) return null;
        String[] cols = (projection == null || projection.length == 0) ? DEFAULT_COLUMNS : projection;
        String[] resolvedCols = new String[cols.length];
        Object[] values = new Object[cols.length];
        int count = 0;
        for (String col : cols) {
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                resolvedCols[count] = OpenableColumns.DISPLAY_NAME;
                values[count++] = file.getName();
            } else if (OpenableColumns.SIZE.equals(col)) {
                resolvedCols[count] = OpenableColumns.SIZE;
                values[count++] = file.exists() ? file.length() : 0L;
            }
        }
        String[] finalCols = new String[count];
        Object[] finalVals = new Object[count];
        System.arraycopy(resolvedCols, 0, finalCols, 0, count);
        System.arraycopy(values, 0, finalVals, 0, count);
        MatrixCursor cursor = new MatrixCursor(finalCols, 1);
        cursor.addRow(finalVals);
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        File file = resolveFileFromUri(getContext(), uri);
        if (file == null) return "application/octet-stream";
        String name = file.getName();
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            String ext = name.substring(dot + 1).toLowerCase(Locale.US);
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (mime != null && !mime.isEmpty()) {
                return mime;
            }
        }
        return "application/octet-stream";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = resolveFileFromUri(getContext(), uri);
        if (file == null) {
            throw new FileNotFoundException("Invalid or disallowed URI: " + uri);
        }
        int parsedMode = ParcelFileDescriptor.parseMode(mode != null ? mode : "r");
        if ((parsedMode & ParcelFileDescriptor.MODE_CREATE) != 0) {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
        }
        return ParcelFileDescriptor.open(file, parsedMode);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Insert not supported");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        File file = resolveFileFromUri(getContext(), uri);
        if (file != null && file.exists() && file.delete()) {
            return 1;
        }
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Update not supported");
    }
}
