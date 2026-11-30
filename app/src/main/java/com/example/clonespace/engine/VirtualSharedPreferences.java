package com.example.clonespace.engine;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Xml;

import com.example.clonespace.log.SandboxLog;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlSerializer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Per-clone isolated SharedPreferences backed by atomic XML persistence inside
 * /data/data/<host>/virtual/<cloneId>/data/shared_prefs/<name>.xml.
 */
public final class VirtualSharedPreferences implements SharedPreferences {
    private static final String TAG = "VirtualSharedPrefs";
    private static final ExecutorService WRITE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CloneSpace-PrefsWriter");
        t.setDaemon(true);
        return t;
    });

    private final File file;
    private final File backupFile;
    private final Object lock = new Object();
    private final Object diskLock = new Object();
    private final Map<String, Object> map = new HashMap<>();
    private final WeakHashMap<OnSharedPreferenceChangeListener, Object> listeners = new WeakHashMap<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public VirtualSharedPreferences(File prefsDir, String name) {
        if (!prefsDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            prefsDir.mkdirs();
        }
        String safeName = name.replaceAll("[^a-zA-Z0-9._-]", "_");
        this.file = new File(prefsDir, safeName + ".xml");
        this.backupFile = new File(prefsDir, safeName + ".xml.bak");
        loadFromDisk();
    }

    private void loadFromDisk() {
        synchronized (lock) {
            File target = file.exists() ? file : (backupFile.exists() ? backupFile : null);
            if (target == null) return;
            try (FileInputStream fis = new FileInputStream(target)) {
                XmlPullParser parser = Xml.newPullParser();
                parser.setInput(fis, StandardCharsets.UTF_8.name());
                int event = parser.getEventType();
                Set<String> currentSet = null;
                String currentSetKey = null;
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        String tag = parser.getName();
                        String key = parser.getAttributeValue(null, "name");
                        String val = parser.getAttributeValue(null, "value");
                        String enc = parser.getAttributeValue(null, "encoding");
                        if ("string".equals(tag) && key != null) {
                            map.put(key, decodeXmlSafeValue(parser.nextText(), enc));
                        } else if ("int".equals(tag) && key != null && val != null) {
                            map.put(key, Integer.parseInt(val));
                        } else if ("long".equals(tag) && key != null && val != null) {
                            map.put(key, Long.parseLong(val));
                        } else if ("float".equals(tag) && key != null && val != null) {
                            map.put(key, Float.parseFloat(val));
                        } else if ("boolean".equals(tag) && key != null && val != null) {
                            map.put(key, Boolean.parseBoolean(val));
                        } else if ("set".equals(tag) && key != null) {
                            currentSetKey = key;
                            currentSet = new HashSet<>();
                        } else if ("item".equals(tag) && currentSet != null) {
                            currentSet.add(decodeXmlSafeValue(parser.nextText(), enc));
                        }
                    } else if (event == XmlPullParser.END_TAG) {
                        if ("set".equals(parser.getName()) && currentSetKey != null && currentSet != null) {
                            map.put(currentSetKey, currentSet);
                            currentSetKey = null;
                            currentSet = null;
                        }
                    }
                    event = parser.next();
                }
            } catch (Throwable t) {
                SandboxLog.w(TAG, "Error loading prefs " + file.getName() + ": " + t.getMessage());
            }
        }
    }

    private Map<String, Object> createSnapshotLocked() {
        Map<String, Object> copy = new HashMap<>(map.size());
        for (Map.Entry<String, Object> e : map.entrySet()) {
            Object v = e.getValue();
            if (v instanceof Set) {
                copy.put(e.getKey(), new HashSet<>((Set<?>) v));
            } else {
                copy.put(e.getKey(), v);
            }
        }
        return copy;
    }

    private boolean writeSnapshotToDisk(Map<String, Object> snapshot) {
        synchronized (diskLock) {
            try {
                if (file.exists()) {
                    if (!backupFile.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        file.renameTo(backupFile);
                    } else {
                        //noinspection ResultOfMethodCallIgnored
                        file.delete();
                    }
                }
                try (FileOutputStream fos = new FileOutputStream(file)) {
                    XmlSerializer xml = Xml.newSerializer();
                    xml.setOutput(fos, StandardCharsets.UTF_8.name());
                    xml.startDocument(StandardCharsets.UTF_8.name(), true);
                    xml.startTag(null, "map");
                    for (Map.Entry<String, Object> entry : snapshot.entrySet()) {
                        String key = entry.getKey();
                        Object v = entry.getValue();
                        if (v instanceof String) {
                            String rawStr = (String) v;
                            xml.startTag(null, "string");
                            xml.attribute(null, "name", key);
                            if (needsXmlBase64Encoding(rawStr)) {
                                xml.attribute(null, "encoding", "base64");
                                xml.text(encodeXmlSafeValue(rawStr));
                            } else {
                                xml.text(rawStr);
                            }
                            xml.endTag(null, "string");
                        } else if (v instanceof Integer) {
                            xml.startTag(null, "int");
                            xml.attribute(null, "name", key);
                            xml.attribute(null, "value", String.valueOf(v));
                            xml.endTag(null, "int");
                        } else if (v instanceof Long) {
                            xml.startTag(null, "long");
                            xml.attribute(null, "name", key);
                            xml.attribute(null, "value", String.valueOf(v));
                            xml.endTag(null, "long");
                        } else if (v instanceof Float) {
                            xml.startTag(null, "float");
                            xml.attribute(null, "name", key);
                            xml.attribute(null, "value", String.valueOf(v));
                            xml.endTag(null, "float");
                        } else if (v instanceof Boolean) {
                            xml.startTag(null, "boolean");
                            xml.attribute(null, "name", key);
                            xml.attribute(null, "value", String.valueOf(v));
                            xml.endTag(null, "boolean");
                        } else if (v instanceof Set) {
                            xml.startTag(null, "set");
                            xml.attribute(null, "name", key);
                            for (Object item : (Set<?>) v) {
                                String itemStr = String.valueOf(item);
                                xml.startTag(null, "item");
                                if (needsXmlBase64Encoding(itemStr)) {
                                    xml.attribute(null, "encoding", "base64");
                                    xml.text(encodeXmlSafeValue(itemStr));
                                } else {
                                    xml.text(itemStr);
                                }
                                xml.endTag(null, "item");
                            }
                            xml.endTag(null, "set");
                        }
                    }
                    xml.endTag(null, "map");
                    xml.endDocument();
                    fos.getFD().sync();
                }
                //noinspection ResultOfMethodCallIgnored
                backupFile.delete();
                return true;
            } catch (Throwable t) {
                SandboxLog.e(TAG, "Failed writing prefs " + file.getName(), t);
                return false;
            }
        }
    }

    public static void awaitPendingWritesForTest() {
        try {
            Future<?> f = WRITE_EXECUTOR.submit(() -> {});
            f.get();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public Map<String, ?> getAll() {
        synchronized (lock) {
            return new HashMap<>(map);
        }
    }

    @Override
    public String getString(String key, String defValue) {
        synchronized (lock) {
            Object v = map.get(key);
            return v instanceof String ? (String) v : defValue;
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public Set<String> getStringSet(String key, Set<String> defValues) {
        synchronized (lock) {
            Object v = map.get(key);
            return v instanceof Set ? new HashSet<>((Set<String>) v) : defValues;
        }
    }

    @Override
    public int getInt(String key, int defValue) {
        synchronized (lock) {
            Object v = map.get(key);
            return v instanceof Integer ? (Integer) v : defValue;
        }
    }

    @Override
    public long getLong(String key, long defValue) {
        synchronized (lock) {
            Object v = map.get(key);
            return v instanceof Long ? (Long) v : defValue;
        }
    }

    @Override
    public float getFloat(String key, float defValue) {
        synchronized (lock) {
            Object v = map.get(key);
            return v instanceof Float ? (Float) v : defValue;
        }
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        synchronized (lock) {
            Object v = map.get(key);
            return v instanceof Boolean ? (Boolean) v : defValue;
        }
    }

    @Override
    public boolean contains(String key) {
        synchronized (lock) {
            return map.containsKey(key);
        }
    }

    @Override
    public Editor edit() {
        return new EditorImpl();
    }

    @Override
    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        synchronized (lock) {
            listeners.put(listener, Boolean.TRUE);
        }
    }

    @Override
    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        synchronized (lock) {
            listeners.remove(listener);
        }
    }

    private final class EditorImpl implements Editor {
        private final Map<String, Object> modified = new HashMap<>();
        private boolean clear = false;

        @Override
        public Editor putString(String key, String value) {
            synchronized (this) {
                modified.put(key, value);
                return this;
            }
        }

        @Override
        public Editor putStringSet(String key, Set<String> values) {
            synchronized (this) {
                modified.put(key, values == null ? null : new HashSet<>(values));
                return this;
            }
        }

        @Override
        public Editor putInt(String key, int value) {
            synchronized (this) {
                modified.put(key, value);
                return this;
            }
        }

        @Override
        public Editor putLong(String key, long value) {
            synchronized (this) {
                modified.put(key, value);
                return this;
            }
        }

        @Override
        public Editor putFloat(String key, float value) {
            synchronized (this) {
                modified.put(key, value);
                return this;
            }
        }

        @Override
        public Editor putBoolean(String key, boolean value) {
            synchronized (this) {
                modified.put(key, value);
                return this;
            }
        }

        @Override
        public Editor remove(String key) {
            synchronized (this) {
                modified.put(key, this); // sentinel for removal
                return this;
            }
        }

        @Override
        public Editor clear() {
            synchronized (this) {
                clear = true;
                return this;
            }
        }

        private Map<String, Object> commitToMemoryLocked(
                Set<String> outChangedKeys,
                Set<OnSharedPreferenceChangeListener> outListeners) {
            if (clear) {
                map.clear();
            }
            for (Map.Entry<String, Object> e : modified.entrySet()) {
                String k = e.getKey();
                Object v = e.getValue();
                if (v == this || v == null) {
                    if (map.containsKey(k)) {
                        map.remove(k);
                        outChangedKeys.add(k);
                    }
                } else {
                    map.put(k, v);
                    outChangedKeys.add(k);
                }
            }
            outListeners.addAll(listeners.keySet());
            return createSnapshotLocked();
        }

        @Override
        public boolean commit() {
            Set<String> changedKeys = new HashSet<>();
            Set<OnSharedPreferenceChangeListener> snapshotListeners = new HashSet<>();
            Map<String, Object> snapshot;
            synchronized (this) {
                synchronized (lock) {
                    snapshot = commitToMemoryLocked(changedKeys, snapshotListeners);
                }
            }
            boolean ok = writeSnapshotToDisk(snapshot);
            notifyListeners(snapshotListeners, changedKeys);
            return ok;
        }

        @Override
        public void apply() {
            Set<String> changedKeys = new HashSet<>();
            Set<OnSharedPreferenceChangeListener> snapshotListeners = new HashSet<>();
            final Map<String, Object> snapshot;
            synchronized (this) {
                synchronized (lock) {
                    snapshot = commitToMemoryLocked(changedKeys, snapshotListeners);
                }
            }
            WRITE_EXECUTOR.execute(() -> writeSnapshotToDisk(snapshot));
            notifyListeners(snapshotListeners, changedKeys);
        }
    }

    private void notifyListeners(Set<OnSharedPreferenceChangeListener> snapshot, Set<String> keys) {
        if (snapshot.isEmpty() || keys.isEmpty()) return;
        Runnable r = () -> {
            for (String k : Collections.unmodifiableSet(keys)) {
                for (OnSharedPreferenceChangeListener l : snapshot) {
                    if (l != null) l.onSharedPreferenceChanged(VirtualSharedPreferences.this, k);
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    private static final char[] B64_ALPHA =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    public static boolean needsXmlBase64Encoding(String s) {
        if (s == null || s.isEmpty()) return false;
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if ((c < 0x20 && c != '\t' && c != '\n' && c != '\r') || c == 0xFFFE || c == 0xFFFF) {
                return true;
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(s.charAt(i + 1))) {
                    return true;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return true;
            }
        }
        return false;
    }

    public static String encodeXmlSafeValue(String s) {
        if (s == null) return "";
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(((bytes.length + 2) / 3) * 4);
        int i = 0;
        while (i < bytes.length) {
            int b0 = bytes[i++] & 0xFF;
            int hasB1 = i < bytes.length ? 1 : 0;
            int b1 = hasB1 != 0 ? (bytes[i++] & 0xFF) : 0;
            int hasB2 = i < bytes.length ? 1 : 0;
            int b2 = hasB2 != 0 ? (bytes[i++] & 0xFF) : 0;
            int triple = (b0 << 16) | (b1 << 8) | b2;
            out.append(B64_ALPHA[(triple >>> 18) & 0x3F]);
            out.append(B64_ALPHA[(triple >>> 12) & 0x3F]);
            out.append(hasB1 != 0 ? B64_ALPHA[(triple >>> 6) & 0x3F] : '=');
            out.append(hasB2 != 0 ? B64_ALPHA[triple & 0x3F] : '=');
        }
        return out.toString();
    }

    public static String decodeXmlSafeValue(String raw, String encoding) {
        if (raw == null) return null;
        if (!"base64".equalsIgnoreCase(encoding)) {
            return raw;
        }
        byte[] decoded = decodeBase64(raw);
        if (decoded == null) {
            return raw;
        }
        return new String(decoded, StandardCharsets.UTF_8);
    }

    private static byte[] decodeBase64(String s) {
        int len = s.length();
        byte[] tmp = new byte[(len * 3) / 4 + 3];
        int outLen = 0;
        int acc = 0;
        int bits = 0;
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c == '=' || Character.isWhitespace(c)) continue;
            int val;
            if (c >= 'A' && c <= 'Z') val = c - 'A';
            else if (c >= 'a' && c <= 'z') val = c - 'a' + 26;
            else if (c >= '0' && c <= '9') val = c - '0' + 52;
            else if (c == '+') val = 62;
            else if (c == '/') val = 63;
            else return null;
            acc = (acc << 6) | val;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                tmp[outLen++] = (byte) ((acc >>> bits) & 0xFF);
            }
        }
        byte[] res = new byte[outLen];
        System.arraycopy(tmp, 0, res, 0, outLen);
        return res;
    }
}
