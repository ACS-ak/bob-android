// SPDX-License-Identifier: Apache-2.0
// Storage abstraction: app storage (+ Downloads/Bob3D) or a user-chosen SAF folder holds
// chats.json, .pipe projects and exports. API keys and the MCP token never live here.
package dev.bobdroid.bob;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

final class Storage {
    static final String PREFS = "bob_prefs";
    static final String INTERNAL_CHATS = "chats.json";
    static final String INTERNAL_PIPE = "scene.pipe";
    static final String THUMB_DIR = "chat_thumbs/";
    static final String THUMB_DIR_NAME = "chat_thumbs";
    private static final String DOWNLOAD_REL = Environment.DIRECTORY_DOWNLOADS + "/Bob3D/";

    private final Context ctx;
    private final SharedPreferences prefs;
    private String lastFallback = "";

    Storage(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = this.ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    SharedPreferences prefs() { return prefs; }

    String mode() {
        return "saf".equals(prefs.getString("storageMode", "app")) ? "saf" : "app";
    }

    Uri treeUri() {
        String s = prefs.getString("storageTree", "");
        if (s.isEmpty()) return null;
        try { return Uri.parse(s); } catch (Exception e) { return null; }
    }

    String folderLabel() {
        String l = prefs.getString("storageLabel", "");
        return l == null || l.trim().isEmpty() ? "Chosen folder" : l.trim();
    }

    void setApp() {
        prefs.edit().putString("storageMode", "app").putBoolean("storageFirstDone", true).apply();
        lastFallback = "";
    }

    void setTree(Uri uri, String label) {
        prefs.edit()
                .putString("storageMode", "saf")
                .putString("storageTree", uri.toString())
                .putString("storageLabel", label == null || label.trim().isEmpty() ? "Chosen folder" : label.trim())
                .putBoolean("storageFirstDone", true)
                .apply();
        lastFallback = "";
    }

    private boolean hasPersistedPermission(Uri tree) {
        try {
            for (UriPermission p : ctx.getContentResolver().getPersistedUriPermissions()) {
                if (p.getUri().equals(tree) && p.isReadPermission() && p.isWritePermission()) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private String rootDocId(Uri tree) {
        try { return DocumentsContract.getTreeDocumentId(tree); } catch (Exception e) { return null; }
    }

    /** True when SAF mode is selected and the tree is still reachable (mounted + permission). */
    boolean safAvailable() {
        if (!"saf".equals(mode())) return false;
        Uri tree = treeUri();
        if (tree == null) { lastFallback = "No folder is selected"; return false; }
        if (!hasPersistedPermission(tree)) { lastFallback = "Folder permission was revoked"; return false; }
        String id = rootDocId(tree);
        if (id == null) { lastFallback = "Folder is no longer available"; return false; }
        Uri root = DocumentsContract.buildDocumentUriUsingTree(tree, id);
        try (Cursor c = ctx.getContentResolver().query(root, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID}, null, null, null)) {
            if (c != null && c.moveToFirst()) { lastFallback = ""; return true; }
            lastFallback = "Folder is unavailable (storage unmounted?)";
            return false;
        } catch (Exception e) {
            lastFallback = "Folder is unavailable (" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + ")";
            return false;
        }
    }

    /** "saf" if the active backend is the user folder, otherwise "app" (including fallback). */
    String activeMode() {
        return "saf".equals(mode()) && safAvailable() ? "saf" : "app";
    }

    JSONObject info() {
        JSONObject o = new JSONObject();
        try {
            String m = mode();
            boolean saf = "saf".equals(m);
            boolean ok = saf && safAvailable();
            boolean unavailable = saf && !ok;
            o.put("mode", m);
            o.put("active", ok ? "saf" : "app");
            o.put("unavailable", unavailable);
            o.put("reason", unavailable ? lastFallback : "");
            o.put("label", ok ? folderLabel() : "App storage");
            o.put("detail", ok ? "Folder · " + folderLabel() : "App storage · Downloads/Bob3D");
            o.put("needsChoice", !prefs.getBoolean("storageFirstDone", false));
            o.put("exportsWhere", ok ? folderLabel() : "Downloads/Bob3D");
        } catch (Exception ignored) { }
        return o;
    }

    String readText(String name) {
        if ("saf".equals(mode()) && safAvailable()) {
            try {
                String text = readSaf(name);
                if (text != null) return text;
            } catch (Exception e) {
                lastFallback = "Could not read from folder (" + e.getMessage() + ")";
            }
        }
        File f = new File(ctx.getFilesDir(), name);
        if (!f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    boolean writeText(String name, String text) {
        if ("saf".equals(mode())) {
            if (safAvailable()) {
                try {
                    writeSaf(name, "application/json", text.getBytes(StandardCharsets.UTF_8), true);
                    // Keep an app-storage copy as a safety net for fallback.
                    writeAppText(name, text);
                    return true;
                } catch (Exception e) {
                    lastFallback = "Folder became unavailable (" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + ")";
                }
            }
            writeAppText(name, text);
            return false;
        }
        return writeAppText(name, text);
    }

    private boolean writeAppText(String name, String text) {
        try (FileOutputStream out = new FileOutputStream(new File(ctx.getFilesDir(), name))) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Saves the current .pipe project snapshot into the active storage. */
    void savePipe(String script) {
        if (script == null) return;
        try {
            File dir = new File(ctx.getFilesDir(), "projects");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(new File(dir, INTERNAL_PIPE))) {
                out.write(script.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) { }
        if ("saf".equals(mode()) && safAvailable()) {
            try { writeSaf(INTERNAL_PIPE, "text/plain", script.getBytes(StandardCharsets.UTF_8), true); }
            catch (Exception ignored) { }
        }
    }

    private Uri rootDocument(Uri tree) {
        return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
    }

    private String findChild(Uri tree, String rootId, String name) {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId);
        String[] cols = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME};
        try (Cursor c = ctx.getContentResolver().query(children, cols, null, null, null)) {
            while (c != null && c.moveToNext()) {
                if (name.equals(c.getString(1))) return c.getString(0);
            }
        }
        return null;
    }

    private String uniqueName(Uri tree, String rootId, String name) {
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 100; i++) {
            String cand = base + " (" + i + ")" + ext;
            if (findChild(tree, rootId, cand) == null) return cand;
        }
        return base + " (" + System.currentTimeMillis() + ")" + ext;
    }

    private String readSaf(String name) throws IOException {
        Uri tree = treeUri();
        String rootId = rootDocId(tree);
        if (rootId == null) return null;
        String id = findChild(tree, rootId, name);
        if (id == null) return null;
        Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, id);
        try (InputStream in = ctx.getContentResolver().openInputStream(doc)) {
            if (in == null) throw new IOException("could not open " + name);
            return new String(readAll(in), StandardCharsets.UTF_8);
        }
    }

    /** Writes a document into the chosen tree; returns the resulting document Uri. */
    private Uri writeSaf(String name, String mime, byte[] data, boolean replace) throws IOException {
        Uri tree = treeUri();
        if (tree == null) throw new IOException("No folder selected");
        String rootId = rootDocId(tree);
        if (rootId == null) throw new IOException("Folder is not available");
        ContentResolver cr = ctx.getContentResolver();
        Uri rootDoc = rootDocument(tree);
        Uri doc = null;
        String id = findChild(tree, rootId, name);
        if (id != null) {
            Uri existing = DocumentsContract.buildDocumentUriUsingTree(tree, id);
            if (replace) {
                try (OutputStream os = cr.openOutputStream(existing, "wt")) {
                    if (os == null) throw new IOException("could not open " + name);
                    os.write(data);
                    os.flush();
                }
                doc = existing;
            } else {
                String uniq = uniqueName(tree, rootId, name);
                doc = DocumentsContract.createDocument(cr, rootDoc, mime, uniq);
            }
        } else {
            doc = DocumentsContract.createDocument(cr, rootDoc, mime, name);
        }
        if (doc == null) throw new IOException("could not create " + name + " in the chosen folder");
        if (id == null || !replace) {
            try (OutputStream os = cr.openOutputStream(doc, "w")) {
                if (os == null) throw new IOException("could not open " + name);
                os.write(data);
                os.flush();
            } catch (Exception e) {
                // Some providers only accept "wt" right after create.
                try (OutputStream os = cr.openOutputStream(doc, "wt")) {
                    if (os == null) throw e;
                    os.write(data);
                    os.flush();
                }
            }
        }
        return doc;
    }

    /** Writes a document into a sub-directory of the chosen tree (e.g. chat_thumbs/); returns the resulting Uri. */
    private Uri writeSafIn(Uri tree, String parentId, String name, String mime, byte[] data, boolean replace) throws IOException {
        if (tree == null) throw new IOException("No folder selected");
        ContentResolver cr = ctx.getContentResolver();
        Uri parentDoc = DocumentsContract.buildDocumentUriUsingTree(tree, parentId);
        Uri doc = null;
        String id = findChild(tree, parentId, name);
        if (id != null) {
            Uri existing = DocumentsContract.buildDocumentUriUsingTree(tree, id);
            if (replace) {
                try (OutputStream os = cr.openOutputStream(existing, "wt")) {
                    if (os == null) throw new IOException("could not open " + name);
                    os.write(data);
                    os.flush();
                }
                doc = existing;
            } else {
                String uniq = uniqueName(tree, parentId, name);
                doc = DocumentsContract.createDocument(cr, parentDoc, mime, uniq);
            }
        } else {
            doc = DocumentsContract.createDocument(cr, parentDoc, mime, name);
        }
        if (doc == null) throw new IOException("could not create " + name + " in the chosen folder");
        if (id == null || !replace) {
            try (OutputStream os = cr.openOutputStream(doc, "w")) {
                if (os == null) throw new IOException("could not open " + name);
                os.write(data);
                os.flush();
            } catch (Exception e) {
                try (OutputStream os = cr.openOutputStream(doc, "wt")) {
                    if (os == null) throw e;
                    os.write(data);
                    os.flush();
                }
            }
        }
        return doc;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        return b.toByteArray();
    }

    // ---- app storage exports (MediaStore Downloads/Bob3D) ----

    private static Uri appCollection() {
        return MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    }

    private Cursor appQuery(String selection, String[] args) {
        return ctx.getContentResolver().query(
                appCollection(),
                new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.MIME_TYPE},
                selection, args, MediaStore.MediaColumns.DATE_MODIFIED + " DESC");
    }

    boolean appFileExists(String clean) {
        try (Cursor c = appQuery(MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                new String[]{clean, DOWNLOAD_REL})) {
            return c != null && c.getCount() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    JSONObject saveExport(String name, String mime, boolean replace, File src) {
        JSONObject out = new JSONObject();
        String clean = name == null ? "bob-export.bin" : name;
        if ("saf".equals(mode()) && safAvailable()) {
            try {
                byte[] data;
                try (InputStream in = new FileInputStream(src)) { data = readAll(in); }
                String uniq = clean;
                Uri tree = treeUri();
                String rootId = rootDocId(tree);
                if (!replace && findChild(tree, rootId, clean) != null) uniq = uniqueName(tree, rootId, clean);
                Uri uri = writeSaf(uniq, mime, data, replace);
                // Read back the actual display name chosen by the provider.
                String actual = uniq;
                try (Cursor c = ctx.getContentResolver().query(uri, new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                    if (c != null && c.moveToFirst() && c.getString(0) != null) actual = c.getString(0);
                } catch (Exception ignored) { }
                //noinspection ResultOfMethodCallIgnored
                src.delete();
                out.put("ok", true);
                out.put("name", actual);
                out.put("size", (long) data.length);
                out.put("mime", mime);
                out.put("uri", uri.toString());
                return out;
            } catch (Exception e) {
                // Fall back to app storage rather than losing the export.
                lastFallback = "Folder became unavailable (" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + ")";
            }
        }
        return saveAppExport(clean, mime, replace, src);
    }

    private JSONObject saveAppExport(String clean, String mime, boolean replace, File src) {
        JSONObject out = new JSONObject();
        Uri uri = null;
        ContentResolver cr = ctx.getContentResolver();
        try {
            if (replace) {
                try {
                    cr.delete(appCollection(), MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                            new String[]{clean, DOWNLOAD_REL});
                } catch (RuntimeException ignored) { }
            }
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, clean);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Bob3D");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = cr.insert(appCollection(), values);
            if (uri == null) throw new IOException("could not create a Downloads entry");
            try (InputStream in = new FileInputStream(src); OutputStream os = cr.openOutputStream(uri)) {
                if (os == null) throw new IOException("could not open the Downloads entry");
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) os.write(buf, 0, n);
                os.flush();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, done, null, null);
            long size = src.length();
            //noinspection ResultOfMethodCallIgnored
            src.delete();
            String actual = clean;
            try (Cursor c = cr.query(uri, new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst() && c.getString(0) != null) actual = c.getString(0);
            } catch (RuntimeException ignored) { }
            out.put("ok", true);
            out.put("name", actual);
            out.put("size", size);
            out.put("mime", mime);
            out.put("uri", uri.toString());
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            src.delete();
            if (uri != null) {
                try { cr.delete(uri, null, null); } catch (RuntimeException ignored) { }
            }
            try { out.put("ok", false); out.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()); } catch (Exception ignored) { }
        }
        return out;
    }

    JSONObject listExports() {
        JSONObject out = new JSONObject();
        JSONArray files = new JSONArray();
        try {
            if ("saf".equals(mode()) && safAvailable()) {
                Uri tree = treeUri();
                String rootId = rootDocId(tree);
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId);
                String[] cols = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_MIME_TYPE};
                List<JSONObject> rows = new ArrayList<>();
                try (Cursor c = ctx.getContentResolver().query(children, cols, null, null, null)) {
                    while (c != null && c.moveToNext()) {
                        String name = c.getString(1);
                        String mime = c.getString(3);
                        if (name == null || INTERNAL_CHATS.equals(name) || INTERNAL_PIPE.equals(name)) continue;
                        if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) continue;
                        JSONObject f = new JSONObject();
                        f.put("name", name);
                        f.put("size", c.isNull(2) ? 0 : c.getLong(2));
                        f.put("mime", mime == null ? "" : mime);
                        rows.add(f);
                    }
                }
                for (int i = rows.size() - 1; i >= 0; i--) files.put(rows.get(i));
            } else {
                try (Cursor c = appQuery(MediaStore.MediaColumns.RELATIVE_PATH + "=?", new String[]{DOWNLOAD_REL})) {
                    while (c != null && c.moveToNext()) {
                        JSONObject f = new JSONObject();
                        f.put("name", c.getString(1));
                        f.put("size", c.getLong(2));
                        f.put("mime", c.isNull(3) ? "" : c.getString(3));
                        files.put(f);
                    }
                }
            }
            out.put("files", files);
        } catch (Exception e) {
            try { out.put("files", new JSONArray()); out.put("error", msg(e)); } catch (Exception ignored) { }
        }
        return out;
    }

    private static String msg(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    boolean fileExists(String clean) {
        if ("saf".equals(mode()) && safAvailable()) {
            try {
                Uri tree = treeUri();
                return findChild(tree, rootDocId(tree), clean) != null;
            } catch (Exception ignored) { }
        }
        return appFileExists(clean);
    }

    JSONObject deleteExport(String clean) {
        JSONObject out = new JSONObject();
        try {
            if ("saf".equals(mode()) && safAvailable()) {
                Uri tree = treeUri();
                String id = findChild(tree, rootDocId(tree), clean);
                if (id == null) { out.put("ok", false); out.put("error", "not found"); return out; }
                boolean ok = DocumentsContract.deleteDocument(ctx.getContentResolver(), DocumentsContract.buildDocumentUriUsingTree(tree, id));
                out.put("ok", ok);
                if (!ok) out.put("error", "could not delete");
                return out;
            }
            int gone = ctx.getContentResolver().delete(appCollection(), MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                    new String[]{clean, DOWNLOAD_REL});
            out.put("ok", gone > 0);
            if (gone <= 0) out.put("error", "not found");
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", msg(e)); } catch (Exception ignored) { }
        }
        return out;
    }

    JSONObject clearExports() {
        JSONObject out = new JSONObject();
        try {
            int gone = 0;
            if ("saf".equals(mode()) && safAvailable()) {
                Uri tree = treeUri();
                String rootId = rootDocId(tree);
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId);
                List<String> ids = new ArrayList<>();
                try (Cursor c = ctx.getContentResolver().query(children, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
                    while (c != null && c.moveToNext()) {
                        String name = c.getString(1);
                        if (name == null || INTERNAL_CHATS.equals(name) || INTERNAL_PIPE.equals(name)) continue;
                        if (DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2))) continue;
                        ids.add(c.getString(0));
                    }
                }
                for (String id : ids) {
                    try {
                        if (DocumentsContract.deleteDocument(ctx.getContentResolver(), DocumentsContract.buildDocumentUriUsingTree(tree, id))) gone++;
                    } catch (Exception ignored) { }
                }
            } else {
                gone = ctx.getContentResolver().delete(appCollection(), MediaStore.MediaColumns.RELATIVE_PATH + "=?", new String[]{DOWNLOAD_REL});
            }
            out.put("ok", true);
            out.put("deleted", gone);
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", msg(e)); } catch (Exception ignored) { }
        }
        return out;
    }

    /** Resolves a saved export by name (active storage first, then app storage). */
    JSONObject resolveExport(String clean) {
        JSONObject out = new JSONObject();
        try {
            if ("saf".equals(mode()) && safAvailable()) {
                Uri tree = treeUri();
                String id = findChild(tree, rootDocId(tree), clean);
                if (id != null) {
                    Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                    String mime = "application/octet-stream";
                    try (Cursor c = ctx.getContentResolver().query(uri, new String[]{DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
                        if (c != null && c.moveToFirst()) {
                            if (c.getString(0) != null) mime = c.getString(0);
                        }
                    } catch (Exception ignored) { }
                    out.put("ok", true);
                    out.put("uri", uri.toString());
                    out.put("name", clean);
                    out.put("mime", mime);
                    return out;
                }
                // Fallback to app storage copy if the folder no longer has it.
            }
            try (Cursor c = appQuery(MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                    new String[]{clean, DOWNLOAD_REL})) {
                if (c != null && c.moveToFirst()) {
                    long id = c.getLong(0);
                    String shown = c.getString(1) != null ? c.getString(1) : clean;
                    String mime = c.isNull(3) || c.getString(3) == null ? "application/octet-stream" : c.getString(3);
                    Uri uri = ContentUris.withAppendedId(appCollection(), id);
                    out.put("ok", true);
                    out.put("uri", uri.toString());
                    out.put("name", shown);
                    out.put("mime", mime);
                    return out;
                }
            }
            out.put("ok", false);
            out.put("error", "not found");
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", msg(e)); } catch (Exception ignored) { }
        }
        return out;
    }

    String where(String name) {
        return "saf".equals(activeMode()) ? folderLabel() + "/" + name : "Downloads/Bob3D/" + name;
    }

    /** Copies existing chats/project/exports from app storage into a newly chosen folder. */
    void copyExistingToSaf() {
        if (!safAvailable()) return;
        try {
            String chats = readAppText(INTERNAL_CHATS);
            if (chats != null) writeSaf(INTERNAL_CHATS, "application/json", chats.getBytes(StandardCharsets.UTF_8), false);
            String pipe = readAppText("projects/" + INTERNAL_PIPE);
            if (pipe == null) pipe = readAppText("workspace/" + INTERNAL_PIPE);
            if (pipe != null) writeSaf(INTERNAL_PIPE, "text/plain", pipe.getBytes(StandardCharsets.UTF_8), false);
            // Copy exported files (small number) from Downloads/Bob3D.
            try (Cursor c = appQuery(MediaStore.MediaColumns.RELATIVE_PATH + "=?", new String[]{DOWNLOAD_REL})) {
                while (c != null && c.moveToNext()) {
                    String name = c.getString(1);
                    String mime = c.isNull(3) ? "application/octet-stream" : c.getString(3);
                    Uri uri = ContentUris.withAppendedId(appCollection(), c.getLong(0));
                    try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
                        if (in == null) continue;
                        byte[] data = readAll(in);
                        if (findChild(treeUri(), rootDocId(treeUri()), name) == null) {
                            writeSaf(name, mime == null ? "application/octet-stream" : mime, data, false);
                        }
                    } catch (Exception ignored) { }
                }
            } catch (Exception ignored) { }
        } catch (Exception ignored) { }
    }

    String readAppText(String rel) {
        File f = new File(ctx.getFilesDir(), rel);
        if (!f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** Finds a child directory by display name under parentId (SAF). */
    private String findSafDir(Uri tree, String parentId, String name) {
        if (parentId == null) return null;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId);
        String[] cols = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE};
        try (Cursor c = ctx.getContentResolver().query(children, cols, null, null, null)) {
            while (c != null && c.moveToNext()) {
                if (name.equals(c.getString(1)) && DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2))) return c.getString(0);
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** Finds or creates the chat_thumbs directory inside the chosen SAF tree and returns its document id. */
    private String ensureSafDir(Uri tree, String rootId, String name) throws IOException {
        String id = findSafDir(tree, rootId, name);
        if (id != null) return id;
        Uri rootDoc = DocumentsContract.buildDocumentUriUsingTree(tree, rootId);
        Uri dir = DocumentsContract.createDocument(ctx.getContentResolver(), rootDoc, DocumentsContract.Document.MIME_TYPE_DIR, name);
        if (dir == null) throw new IOException("could not create folder " + name);
        String created = DocumentsContract.getDocumentId(dir);
        if (created == null || created.isEmpty()) throw new IOException("could not resolve folder " + name);
        return created;
    }

    /** Saves a chat thumbnail as JPEG (chat_thumbs/ in app storage or the chosen SAF folder). Returns the filename or null. */
    String saveChatThumb(String chatId, Bitmap bitmap) {
        if (bitmap == null) return null;
        String fileName = "chat_" + chatId + ".jpg";
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, 75, baos);
            byte[] data = baos.toByteArray();
            if ("saf".equals(mode()) && safAvailable()) {
                Uri tree = treeUri();
                String dirId = ensureSafDir(tree, rootDocId(tree), THUMB_DIR_NAME);
                writeSafIn(tree, dirId, fileName, "image/jpeg", data, true);
            } else {
                File dir = new File(ctx.getFilesDir(), THUMB_DIR);
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File f = new File(dir, fileName);
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(data);
                }
            }
            return fileName;
        } catch (Exception e) {
            return null;
        }
    }

    /** Loads a chat thumbnail as Bitmap. Returns null if not found. */
    Bitmap loadChatThumb(String fileName) {
        if (fileName == null || fileName.isEmpty()) return null;
        try {
            if ("saf".equals(mode()) && safAvailable()) {
                Uri tree = treeUri();
                String dirId = findSafDir(tree, rootDocId(tree), THUMB_DIR_NAME);
                String id = dirId == null ? null : findChild(tree, dirId, fileName);
                if (id != null) {
                    Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                    try (InputStream in = ctx.getContentResolver().openInputStream(doc)) {
                        if (in != null) return BitmapFactory.decodeStream(in);
                    }
                }
            } else {
                File f = new File(ctx.getFilesDir(), THUMB_DIR + fileName);
                if (f.isFile()) {
                    try (FileInputStream in = new FileInputStream(f)) {
                        return BitmapFactory.decodeStream(in);
                    }
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** Deletes a chat thumbnail. */
    void deleteChatThumb(String fileName) {
        if (fileName == null || fileName.isEmpty()) return;
        try {
            if ("saf".equals(mode()) && safAvailable()) {
                Uri tree = treeUri();
                String dirId = findSafDir(tree, rootDocId(tree), THUMB_DIR_NAME);
                String id = dirId == null ? null : findChild(tree, dirId, fileName);
                if (id != null) {
                    DocumentsContract.deleteDocument(ctx.getContentResolver(), DocumentsContract.buildDocumentUriUsingTree(tree, id));
                }
            } else {
                //noinspection ResultOfMethodCallIgnored
                new File(ctx.getFilesDir(), THUMB_DIR + fileName).delete();
            }
        } catch (Exception ignored) { }
    }

    /** Creates a downscaled thumbnail bitmap from a render preview data URL or file. */
    static Bitmap createThumbFromDataUrl(String dataUrl, int maxWidth) {
        try {
            String base64 = dataUrl.contains(",") ? dataUrl.substring(dataUrl.indexOf(",") + 1) : dataUrl;
            byte[] data = Base64.decode(base64, Base64.DEFAULT);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, opts);
            int sample = 1;
            while (opts.outWidth / sample > maxWidth || opts.outHeight / sample > maxWidth) sample *= 2;
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
        } catch (Exception e) {
            return null;
        }
    }
}
