package com.example.clonespace.perm;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Parcelable;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;
import android.webkit.MimeTypeMap;

import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualLauncher;
import com.example.clonespace.log.SandboxLog;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Coordinates Android Storage Access Framework (SAF / ACTION_OPEN_DOCUMENT_TREE "Use this folder")
 * for both cloned games (e.g. Free Fire's com.garena.msdk guest storage) and CloneSpace's own
 * File Explorer:
 * - Builds native ACTION_OPEN_DOCUMENT_TREE Intents pointing EXTRA_INITIAL_URI directly at the target
 *   folder (e.g. primary:com.garena.msdk) and ensures the folder exists before launching DocumentsUI.
 * - Takes persistable read/write URI grants and stores them both on ContentResolver & VirtualAppInfo.
 * - Reads, lists, creates, overwrites, and two-way-syncs files (such as guest100067.dat) between
 *   phone SAF folders and sandbox isolated directories without requiring broad storage workarounds.
 */
public final class SafStorageHelper {
    private static final String TAG = "SafStorageHelper";
    private static final String PREFS_SAF = "clonespace_saf_prefs";
    private static final String KEY_GLOBAL_TREES = "global_tree_uris";
    private static final String KEY_PKG_PREFIX = "pkg_tree_";
    private static final String KEY_GARENA_TREE = "garena_tree_uri";
    private static final String EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents";
    public static final String REL_GARENA_MSDK = "com.garena.msdk";

    public static final class SafDocItem {
        public final String documentId;
        public final Uri uri;
        public final String displayName;
        public final String mimeType;
        public final boolean isDirectory;
        public final long size;
        public final long lastModified;

        public SafDocItem(
                String documentId,
                Uri uri,
                String displayName,
                String mimeType,
                boolean isDirectory,
                long size,
                long lastModified) {
            this.documentId = documentId;
            this.uri = uri;
            this.displayName = displayName;
            this.mimeType = mimeType;
            this.isDirectory = isDirectory;
            this.size = size;
            this.lastModified = lastModified;
        }
    }

    private SafStorageHelper() {}

    /**
     * Pure-Java helper safe for JVM unit tests: extracts e.g. "com.garena.msdk" from a SAF URI string
     * like "content://com.android.externalstorage.documents/tree/primary%3Acom.garena.msdk".
     */
    public static String extractPrimaryRelativePathFromUriString(String uriStr) {
        if (uriStr == null || uriStr.isEmpty()) return "";
        String decoded = safeUrlDecode(uriStr);
        String candidate = decoded;
        int docIdx = decoded.lastIndexOf("/document/");
        int treeIdx = decoded.lastIndexOf("/tree/");
        if (docIdx >= 0) {
            candidate = decoded.substring(docIdx + "/document/".length());
        } else if (treeIdx >= 0) {
            candidate = decoded.substring(treeIdx + "/tree/".length());
        }
        int colon = candidate.indexOf(':');
        if (colon >= 0) {
            candidate = candidate.substring(colon + 1);
        } else {
            int pIdx = decoded.lastIndexOf("primary:");
            if (pIdx >= 0) {
                candidate = decoded.substring(pIdx + "primary:".length());
            } else {
                return "";
            }
        }
        while (candidate.startsWith("/")) {
            candidate = candidate.substring(1);
        }
        while (candidate.endsWith("/")) {
            candidate = candidate.substring(0, candidate.length() - 1);
        }
        return candidate;
    }

    public static boolean isGarenaUriString(String uriStr) {
        String rel = extractPrimaryRelativePathFromUriString(uriStr);
        if (REL_GARENA_MSDK.equalsIgnoreCase(rel)) {
            return true;
        }
        if (uriStr == null) return false;
        return safeUrlDecode(uriStr).toLowerCase(Locale.US).contains(REL_GARENA_MSDK);
    }

    private static String safeUrlDecode(String raw) {
        try {
            // Preserve literal '+' signs in file/folder names before URLDecoder converts '%..'
            return URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8");
        } catch (Throwable ignored) {
            return raw;
        }
    }

    public static String recommendedTreeRelativePath(VirtualAppInfo info, File selectedFile) {
        String name = selectedFile != null ? selectedFile.getName().toLowerCase(Locale.US) : "";
        String path = selectedFile != null ? selectedFile.getAbsolutePath().toLowerCase(Locale.US) : "";
        boolean isFreeFire = info != null && VirtualLauncher.isFreeFirePackage(info.packageName);
        if (isFreeFire || path.contains(REL_GARENA_MSDK) || name.contains("guest") || name.endsWith(".dat")) {
            return REL_GARENA_MSDK;
        }
        if (info != null && info.packageName != null && !info.packageName.isEmpty()) {
            return "";
        }
        return "";
    }

    /**
     * Builds a system ACTION_OPEN_DOCUMENT_TREE Intent targeting the requested relative folder
     * (such as "com.garena.msdk") so DocumentsUI opens directly inside that folder showing the
     * green "Use this folder / استخدام هذا المجلد" button.
     */
    public static Intent buildOpenDocumentTreeIntent(Context context, String relPath) {
        String cleanRel = cleanRelativePath(relPath);
        ensureRelativeDirExists(cleanRel);

        Intent intent = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && context != null) {
            try {
                StorageManager sm = (StorageManager) context.getSystemService(Context.STORAGE_SERVICE);
                if (sm != null) {
                    StorageVolume primary = sm.getPrimaryStorageVolume();
                    intent = primary.createOpenDocumentTreeIntent();
                }
            } catch (Throwable ignored) {
            }
        }
        if (intent == null) {
            intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !cleanRel.isEmpty()) {
            Uri initialUri = DocumentsContract.buildDocumentUri(
                    EXTERNAL_STORAGE_AUTHORITY, "primary:" + cleanRel);
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri);
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        return intent;
    }

    public static void ensureInitialUriDirExists(Context context, Intent intent, String clonePkg) {
        if (intent == null) return;
        try {
            if (Intent.ACTION_CHOOSER.equals(intent.getAction())) {
                Parcelable inner = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (inner instanceof Intent) {
                    ensureInitialUriDirExists(context, (Intent) inner, clonePkg);
                }
                return;
            }
            if (!Intent.ACTION_OPEN_DOCUMENT_TREE.equals(intent.getAction())) {
                return;
            }
            Uri initial = intent.getParcelableExtra("android.provider.extra.INITIAL_URI");
            if (initial == null) {
                Object rawExtra = intent.getExtras() != null ? intent.getExtras().get("EXTRA_INITIAL_URI") : null;
                if (rawExtra instanceof Uri) {
                    initial = (Uri) rawExtra;
                } else if (rawExtra instanceof String) {
                    initial = Uri.parse((String) rawExtra);
                }
            }
            if (initial != null) {
                String rel = extractPrimaryRelativePathFromUriString(initial.toString());
                if (!rel.isEmpty()) {
                    ensureRelativeDirExists(rel);
                }
            } else if (VirtualLauncher.isFreeFirePackage(clonePkg)) {
                ensureRelativeDirExists(REL_GARENA_MSDK);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                            DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "primary:" + REL_GARENA_MSDK));
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static boolean ensureRelativeDirExists(String relPath) {
        String cleanRel = cleanRelativePath(relPath);
        if (cleanRel.isEmpty()) return true;
        boolean createdAny = false;
        List<File> roots = new ArrayList<>();
        try {
            File ext = Environment.getExternalStorageDirectory();
            if (ext != null) roots.add(ext);
        } catch (Throwable ignored) {
        }
        File zero = new File("/storage/emulated/0");
        if (roots.isEmpty() || !zero.getAbsolutePath().equals(roots.get(0).getAbsolutePath())) {
            roots.add(zero);
        }
        for (File root : roots) {
            try {
                File target = new File(root, cleanRel);
                if (target.exists() || target.mkdirs()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.setReadable(true, false);
                    //noinspection ResultOfMethodCallIgnored
                    target.setWritable(true, false);
                    createdAny = true;
                }
            } catch (Throwable ignored) {
            }
        }
        return createdAny;
    }

    public static boolean takePersistableTreePermission(Context context, Uri uri, int preferredFlags) {
        if (context == null || uri == null || !"content".equalsIgnoreCase(uri.getScheme())) {
            return false;
        }
        ContentResolver cr = context.getContentResolver();
        int rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        int masked = preferredFlags & rwFlags;
        int[] attempts = masked == 0
                ? new int[]{rwFlags, Intent.FLAG_GRANT_READ_URI_PERMISSION}
                : new int[]{masked | rwFlags, masked, Intent.FLAG_GRANT_READ_URI_PERMISSION};
        for (int f : attempts) {
            try {
                cr.takePersistableUriPermission(uri, f);
                return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    public static void handleTreeResultIntent(
            Context context,
            Intent data,
            String cloneId,
            String clonePkg,
            int slot) {
        if (context == null || data == null) return;
        Uri uri = data.getData();
        if (uri == null || !"content".equalsIgnoreCase(uri.getScheme())) return;
        int rawFlags = data.getFlags();
        takePersistableTreePermission(context, uri, rawFlags);

        String uriStr = uri.toString();
        boolean isTree = uriStr.contains("/tree/");
        if (!isTree) return;

        SharedPreferences prefs = context.getSharedPreferences(PREFS_SAF, Context.MODE_PRIVATE);
        SharedPreferences.Editor ed = prefs.edit();
        if (clonePkg != null && !clonePkg.isEmpty()) {
            ed.putString(KEY_PKG_PREFIX + clonePkg, uriStr);
        }
        if (isGarenaUriString(uriStr)) {
            ed.putString(KEY_GARENA_TREE, uriStr);
        }
        ed.putString(KEY_GLOBAL_TREES + "_last", uriStr);
        ed.apply();

        VirtualAppRepository repo = VirtualAppRepository.getInstance(context);
        VirtualAppInfo targetInfo = null;
        if (cloneId != null && !cloneId.isEmpty()) {
            targetInfo = repo.getCloneById(cloneId);
        } else if (clonePkg != null && !clonePkg.isEmpty()) {
            for (VirtualAppInfo c : repo.getAllClones()) {
                if (clonePkg.equals(c.packageName) && (slot < 0 || c.processSlot == slot)) {
                    targetInfo = c;
                    break;
                }
            }
        }
        if (targetInfo != null) {
            if (targetInfo.grantedTreeUris == null) {
                targetInfo.grantedTreeUris = new ArrayList<>();
            }
            if (!targetInfo.grantedTreeUris.contains(uriStr)) {
                targetInfo.grantedTreeUris.add(uriStr);
            }
            repo.updateClone(targetInfo);
            if (isGarenaUriString(uriStr)) {
                syncGarenaTreeWithSandbox(context, targetInfo, uri);
            }
        }
        SandboxLog.i(TAG, "Recorded SAF tree grant uri=" + uriStr
                + " clone=" + clonePkg + " slot=:p" + slot);
    }

    public static Uri findPersistedTreeUri(Context context, String preferredRelPath) {
        if (context == null) return null;
        String cleanPref = cleanRelativePath(preferredRelPath);
        List<UriPermission> live = getLivePersistedPermissions(context);
        Uri anyWritable = null;
        for (UriPermission perm : live) {
            if (perm == null || perm.getUri() == null) continue;
            Uri u = perm.getUri();
            if (!u.toString().contains("/tree/")) continue;
            if (!cleanPref.isEmpty()) {
                String rel = extractPrimaryRelativePathFromUriString(u.toString());
                if (cleanPref.equalsIgnoreCase(rel)) {
                    return u;
                }
            }
            if (anyWritable == null && perm.isWritePermission()) {
                anyWritable = u;
            }
        }
        if (!cleanPref.isEmpty()) {
            SharedPreferences prefs = context.getSharedPreferences(PREFS_SAF, Context.MODE_PRIVATE);
            String saved = REL_GARENA_MSDK.equalsIgnoreCase(cleanPref)
                    ? prefs.getString(KEY_GARENA_TREE, null)
                    : null;
            if (saved != null) {
                for (UriPermission perm : live) {
                    if (perm != null && saved.equals(String.valueOf(perm.getUri()))) {
                        return perm.getUri();
                    }
                }
            }
            return null;
        }
        return anyWritable;
    }

    public static boolean hasPersistedGarenaTreeUri(Context context, VirtualAppInfo info) {
        if (context == null) return false;
        if (findPersistedTreeUri(context, REL_GARENA_MSDK) != null) {
            return true;
        }
        if (info != null && info.grantedTreeUris != null) {
            List<UriPermission> live = getLivePersistedPermissions(context);
            for (String saved : info.grantedTreeUris) {
                if (saved != null && isGarenaUriString(saved)) {
                    for (UriPermission perm : live) {
                        if (perm != null && saved.equals(String.valueOf(perm.getUri()))) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    public static List<UriPermission> getLivePersistedPermissions(Context context) {
        if (context == null) return Collections.emptyList();
        try {
            List<UriPermission> perms = context.getContentResolver().getPersistedUriPermissions();
            return perms != null ? perms : Collections.emptyList();
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    public static String describeTreeUri(Uri treeUri) {
        if (treeUri == null) return "";
        String rel = extractPrimaryRelativePathFromUriString(treeUri.toString());
        return rel.isEmpty() ? treeUri.toString() : rel;
    }

    public static List<SafDocItem> listTreeChildren(Context context, Uri treeUri) {
        List<SafDocItem> out = new ArrayList<>();
        if (context == null || treeUri == null) return out;
        try {
            String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
            Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId);
            String[] projection = new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED
            };
            try (Cursor c = context.getContentResolver().query(childrenUri, projection, null, null, null)) {
                if (c != null) {
                    int idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                    int nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                    int mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE);
                    int sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE);
                    int modIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED);
                    while (c.moveToNext()) {
                        String docId = idIdx >= 0 ? c.getString(idIdx) : null;
                        String name = nameIdx >= 0 ? c.getString(nameIdx) : null;
                        String mime = mimeIdx >= 0 ? c.getString(mimeIdx) : "";
                        long size = sizeIdx >= 0 ? c.getLong(sizeIdx) : 0L;
                        long mod = modIdx >= 0 ? c.getLong(modIdx) : 0L;
                        if (docId == null || name == null) continue;
                        boolean isDir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
                        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                        out.add(new SafDocItem(docId, docUri, name, mime, isDir, size, mod));
                    }
                }
            }
        } catch (Throwable t) {
            SandboxLog.w(TAG, "listTreeChildren failed: " + t.getMessage());
        }
        return out;
    }

    /**
     * Copies (or overwrites) srcFile into the folder represented by treeUri via DocumentsContract.
     * Returns the resulting relative label (e.g. "com.garena.msdk/guest100067.dat") on success, or null.
     */
    public static String writeFileToTree(Context context, Uri treeUri, File srcFile) {
        if (context == null || treeUri == null || srcFile == null || !srcFile.exists() || srcFile.isDirectory()) {
            return null;
        }
        ContentResolver cr = context.getContentResolver();
        String targetName = srcFile.getName();
        String mime = guessMimeType(targetName);
        try {
            String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
            Uri parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId);

            Uri existingDocUri = null;
            for (SafDocItem child : listTreeChildren(context, treeUri)) {
                if (!child.isDirectory && targetName.equals(child.displayName)) {
                    existingDocUri = child.uri;
                    break;
                }
            }

            Uri destUri = existingDocUri;
            if (destUri != null) {
                if (copyFileToContentUri(cr, srcFile, destUri)) {
                    return describeTreeUri(treeUri) + "/" + targetName;
                }
                // Some OEM providers disallow truncating an existing doc; recreate cleanly
                try {
                    DocumentsContract.deleteDocument(cr, destUri);
                } catch (Throwable ignored) {
                }
                destUri = null;
            }

            if (destUri == null) {
                destUri = DocumentsContract.createDocument(cr, parentDocUri, mime, targetName);
            }
            if (destUri == null) {
                return null;
            }
            if (copyFileToContentUri(cr, srcFile, destUri)) {
                return describeTreeUri(treeUri) + "/" + targetName;
            }
        } catch (Throwable t) {
            SandboxLog.w(TAG, "writeFileToTree failed (" + targetName + "): " + t.getMessage());
        }
        return null;
    }

    public static boolean copyDocumentToLocalDir(Context context, Uri docUri, String displayName, File destDir) {
        if (context == null || docUri == null || destDir == null || displayName == null || displayName.isEmpty()) {
            return false;
        }
        if (!destDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            destDir.mkdirs();
        }
        File dest = new File(destDir, new File(displayName).getName());
        try (InputStream is = context.getContentResolver().openInputStream(docUri);
             FileOutputStream fos = new FileOutputStream(dest, false)) {
            if (is == null) return false;
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) {
                fos.write(buf, 0, n);
            }
            fos.getFD().sync();
            //noinspection ResultOfMethodCallIgnored
            dest.setReadable(true, false);
            //noinspection ResultOfMethodCallIgnored
            dest.setWritable(true, false);
            return true;
        } catch (Throwable t) {
            SandboxLog.w(TAG, "copyDocumentToLocalDir failed: " + t.getMessage());
            return false;
        }
    }

    /**
     * Synchronizes guest files (e.g. guest100067.dat) between a granted SAF com.garena.msdk tree
     * and the clone's sandboxed sdcard/com.garena.msdk folder so guest account creation & replacement
     * both inside Free Fire and inside CloneSpace remain consistent.
     */
    public static void syncGarenaTreeWithSandbox(Context context, VirtualAppInfo info, Uri treeUriOpt) {
        if (context == null || info == null || info.dataDir == null || info.dataDir.isEmpty()) {
            return;
        }
        Uri treeUri = treeUriOpt != null ? treeUriOpt : findPersistedTreeUri(context, REL_GARENA_MSDK);
        if (treeUri == null) {
            return;
        }
        try {
            File sandboxGarena = new File(info.dataDir, "sdcard/com.garena.msdk");
            if (!sandboxGarena.exists()) {
                //noinspection ResultOfMethodCallIgnored
                sandboxGarena.mkdirs();
            }
            List<SafDocItem> phoneDocs = listTreeChildren(context, treeUri);
            Map<String, SafDocItem> phoneMap = new HashMap<>();
            for (SafDocItem item : phoneDocs) {
                if (!item.isDirectory && item.displayName != null) {
                    phoneMap.put(item.displayName, item);
                }
            }

            File[] localFiles = sandboxGarena.listFiles();
            Map<String, File> localMap = new HashMap<>();
            if (localFiles != null) {
                for (File f : localFiles) {
                    if (f != null && f.isFile()) {
                        localMap.put(f.getName(), f);
                    }
                }
            }

            // Copy newer or missing phone SAF files -> sandbox
            for (SafDocItem remote : phoneMap.values()) {
                if (remote.size <= 0) continue;
                File local = localMap.get(remote.displayName);
                if (local == null || !local.exists() || local.length() == 0
                        || remote.lastModified > local.lastModified() + 1500L) {
                    copyDocumentToLocalDir(context, remote.uri, remote.displayName, sandboxGarena);
                }
            }

            // Copy newer or missing sandbox files -> phone SAF
            for (File local : localMap.values()) {
                if (local.length() <= 0) continue;
                SafDocItem remote = phoneMap.get(local.getName());
                if (remote == null || remote.size == 0
                        || local.lastModified() > remote.lastModified + 1500L) {
                    writeFileToTree(context, treeUri, local);
                }
            }
        } catch (Throwable t) {
            SandboxLog.w(TAG, "syncGarenaTreeWithSandbox skipped: " + t.getMessage());
        }
    }

    private static boolean copyFileToContentUri(ContentResolver cr, File srcFile, Uri destUri) {
        String[] modes = new String[]{"wt", "w", "rw"};
        for (String mode : modes) {
            try (FileInputStream fis = new FileInputStream(srcFile);
                 OutputStream os = cr.openOutputStream(destUri, mode)) {
                if (os == null) continue;
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) != -1) {
                    os.write(buf, 0, n);
                }
                os.flush();
                return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static String cleanRelativePath(String relPath) {
        if (relPath == null) return "";
        String s = relPath.trim();
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static String guessMimeType(String fileName) {
        if (fileName != null) {
            int dot = fileName.lastIndexOf('.');
            if (dot >= 0 && dot < fileName.length() - 1) {
                String ext = fileName.substring(dot + 1).toLowerCase(Locale.US);
                String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                if (mime != null && !mime.isEmpty()) {
                    return mime;
                }
            }
        }
        return "application/octet-stream";
    }
}
