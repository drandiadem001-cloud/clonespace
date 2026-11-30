package com.example.clonespace.stub;

import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.text.TextUtils;
import android.webkit.MimeTypeMap;

import com.example.R;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * Exposes all CloneSpace virtual app storage directories (including Garena/Guest, Android/data,
 * OBB, files, prefs, databases) through Android's Storage Access Framework (${applicationId}.documents),
 * so external file managers and Android's system Files app can open, inspect, import, and export files.
 */
public final class CloneDocumentsProvider extends DocumentsProvider {
    private static final String ROOT_ID = "clonespace_virtual_hub";
    private static final String DOC_HUB = "hub";
    private static final String PREFIX_PATH = "path:";

    private static final String[] DEFAULT_ROOT_PROJECTION = {
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_MIME_TYPES,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID
    };

    private static final String[] DEFAULT_DOCUMENT_PROJECTION = {
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE
    };

    private File virtualRootDir;

    @Override
    public boolean onCreate() {
        Context ctx = getContext();
        if (ctx != null) {
            virtualRootDir = VirtualAppRepository.getInstance(ctx).getVirtualRootDir();
        }
        return true;
    }

    private File getVirtualRoot() {
        if (virtualRootDir == null && getContext() != null) {
            virtualRootDir = VirtualAppRepository.getInstance(getContext()).getVirtualRootDir();
        }
        return virtualRootDir;
    }

    @Override
    public Cursor queryRoots(String[] projection) {
        MatrixCursor result = new MatrixCursor(
                projection != null ? projection : DEFAULT_ROOT_PROJECTION);
        MatrixCursor.RowBuilder row = result.newRow();
        row.add(Root.COLUMN_ROOT_ID, ROOT_ID);
        row.add(Root.COLUMN_DOCUMENT_ID, DOC_HUB);
        row.add(Root.COLUMN_SUMMARY, "Cloned Apps & Garena Guest Data");
        row.add(Root.COLUMN_FLAGS,
                Root.FLAG_SUPPORTS_CREATE | Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_IS_CHILD);
        row.add(Root.COLUMN_TITLE, "CloneSpace");
        row.add(Root.COLUMN_ICON, R.mipmap.ic_launcher);
        row.add(Root.COLUMN_MIME_TYPES, "*/*");
        return result;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(
                projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
        if (DOC_HUB.equals(documentId)) {
            MatrixCursor.RowBuilder row = result.newRow();
            row.add(Document.COLUMN_DOCUMENT_ID, DOC_HUB);
            row.add(Document.COLUMN_DISPLAY_NAME, "CloneSpace");
            row.add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR);
            row.add(Document.COLUMN_FLAGS, 0);
            row.add(Document.COLUMN_SIZE, 0L);
            row.add(Document.COLUMN_LAST_MODIFIED, System.currentTimeMillis());
            return result;
        }
        File file = getFileForDocId(documentId);
        includeFile(result, documentId, null, file);
        return result;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(
                projection != null ? projection : DEFAULT_DOCUMENT_PROJECTION);
        Context ctx = getContext();
        if (ctx == null) return result;

        if (DOC_HUB.equals(parentDocumentId)) {
            List<VirtualAppInfo> clones = VirtualAppRepository.getInstance(ctx).getAllClones();
            for (VirtualAppInfo info : clones) {
                File dir = !TextUtils.isEmpty(info.dataDir)
                        ? new File(info.dataDir)
                        : VirtualAppRepository.getInstance(ctx).getCloneRootDir(info.cloneId);
                if (!dir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                }
                String label = (!TextUtils.isEmpty(info.appName) ? info.appName : info.packageName)
                        + " (" + info.packageName + ")";
                includeFile(result, getDocIdForFile(dir), label, dir);

                File garenaDir = new File(dir, "sdcard/com.garena.msdk");
                if (garenaDir.exists() && garenaDir.isDirectory()) {
                    includeFile(result, getDocIdForFile(garenaDir),
                            info.appName + " — Garena/Guest", garenaDir);
                }
            }
            return result;
        }

        File parent = getFileForDocId(parentDocumentId);
        File[] children = parent.listFiles();
        if (children != null) {
            for (File child : children) {
                includeFile(result, getDocIdForFile(child), null, child);
            }
        }
        return result;
    }

    @Override
    public ParcelFileDescriptor openDocument(
            String documentId, String mode, CancellationSignal signal) throws FileNotFoundException {
        File file = getFileForDocId(documentId);
        int accessMode = ParcelFileDescriptor.parseMode(mode != null ? mode : "r");
        return ParcelFileDescriptor.open(file, accessMode);
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName)
            throws FileNotFoundException {
        if (DOC_HUB.equals(parentDocumentId)) {
            throw new FileNotFoundException("Cannot create items directly in CloneSpace hub");
        }
        File parent = getFileForDocId(parentDocumentId);
        if (!parent.isDirectory()) {
            throw new FileNotFoundException("Parent is not a directory");
        }
        if (TextUtils.isEmpty(displayName) || displayName.contains("/") || "..".equals(displayName)) {
            throw new FileNotFoundException("Invalid display name: " + displayName);
        }
        File target = new File(parent, displayName);
        if (Document.MIME_TYPE_DIR.equals(mimeType)) {
            if (!target.exists() && !target.mkdirs()) {
                throw new FileNotFoundException("Failed to create folder: " + target);
            }
        } else {
            try {
                if (!target.exists() && !target.createNewFile()) {
                    throw new FileNotFoundException("Failed to create file: " + target);
                }
            } catch (IOException e) {
                throw new FileNotFoundException("Failed to create file: " + e.getMessage());
            }
        }
        //noinspection ResultOfMethodCallIgnored
        target.setReadable(true, false);
        //noinspection ResultOfMethodCallIgnored
        target.setWritable(true, false);
        return getDocIdForFile(target);
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        if (DOC_HUB.equals(documentId)) {
            throw new FileNotFoundException("Cannot delete hub");
        }
        File target = getFileForDocId(documentId);
        VirtualAppRepository.deleteRecursively(target);
    }

    @Override
    public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
        if (DOC_HUB.equals(documentId) || TextUtils.isEmpty(displayName) || displayName.contains("/")) {
            throw new FileNotFoundException("Invalid rename target");
        }
        File src = getFileForDocId(documentId);
        File parent = src.getParentFile();
        if (parent == null) throw new FileNotFoundException("No parent directory");
        File dst = new File(parent, displayName);
        if (!src.renameTo(dst)) {
            throw new FileNotFoundException("Rename failed");
        }
        return getDocIdForFile(dst);
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        if (DOC_HUB.equals(documentId)) return false;
        if (DOC_HUB.equals(parentDocumentId)) return true;
        try {
            File parent = getFileForDocId(parentDocumentId);
            File child = getFileForDocId(documentId);
            String pPath = parent.getCanonicalPath();
            String cPath = child.getCanonicalPath();
            return cPath.equals(pPath) || cPath.startsWith(pPath + "/");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private String getDocIdForFile(File file) {
        String path;
        try {
            path = file.getCanonicalPath();
        } catch (Throwable t) {
            path = file.getAbsolutePath();
        }
        return PREFIX_PATH + CloneFileProvider.encodePathToken(path);
    }

    private File getFileForDocId(String documentId) throws FileNotFoundException {
        if (documentId == null || !documentId.startsWith(PREFIX_PATH)) {
            throw new FileNotFoundException("Unknown documentId: " + documentId);
        }
        String decoded = CloneFileProvider.decodePathToken(documentId.substring(PREFIX_PATH.length()));
        if (TextUtils.isEmpty(decoded)) {
            throw new FileNotFoundException("Invalid documentId encoding");
        }
        File file = new File(decoded);
        File root = getVirtualRoot();
        try {
            String canFile = file.getCanonicalPath();
            String canRoot = root != null ? root.getCanonicalPath() : null;
            if (canRoot == null || (!canFile.equals(canRoot) && !canFile.startsWith(canRoot + "/"))) {
                throw new FileNotFoundException("Path outside virtual sandbox");
            }
            return new File(canFile);
        } catch (IOException e) {
            throw new FileNotFoundException("Failed resolving path");
        }
    }

    private void includeFile(MatrixCursor result, String docId, String customName, File file)
            throws FileNotFoundException {
        if (!file.exists()) {
            throw new FileNotFoundException("Missing file: " + file);
        }
        int flags = 0;
        String mimeType;
        if (file.isDirectory()) {
            mimeType = Document.MIME_TYPE_DIR;
            if (file.canWrite()) {
                flags |= Document.FLAG_DIR_SUPPORTS_CREATE | Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
            }
        } else {
            mimeType = getMimeType(file);
            if (file.canWrite()) {
                flags |= Document.FLAG_SUPPORTS_WRITE | Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
            }
        }
        MatrixCursor.RowBuilder row = result.newRow();
        row.add(Document.COLUMN_DOCUMENT_ID, docId);
        row.add(Document.COLUMN_DISPLAY_NAME, customName != null ? customName : file.getName());
        row.add(Document.COLUMN_MIME_TYPE, mimeType);
        row.add(Document.COLUMN_FLAGS, flags);
        row.add(Document.COLUMN_SIZE, file.isDirectory() ? 0L : file.length());
        row.add(Document.COLUMN_LAST_MODIFIED, file.lastModified());
    }

    private static String getMimeType(File file) {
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
}
