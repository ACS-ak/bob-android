package dev.bobdroid.bob;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Built-in chat agent: talks to Gemini or any OpenAI-compatible chat/completions endpoint with
 * HttpURLConnection + org.json, and runs Bob engine tools directly via the packaged native binary.
 * No third-party SDKs, no localhost HTTP, no MCP.
 */
final class ChatAgent {
    private static final String TAG = "BobAndroid";
    private static final String PREFS = "bob_chat";
    private static final int MAX_TOOL_TURNS = 6;
    private static final int MAX_RATE_RETRIES = 3;
    private static final long DEFAULT_RATE_WAIT_MS = 20_000L;
    private static final long MIN_RATE_WAIT_MS = 1_000L;
    private static final long MAX_RATE_WAIT_MS = 120_000L;
    private static final Pattern RETRY_DELAY_RE = Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)(ms|s)$");
    private static final String BASE_SYSTEM_PROMPT =
            "You are the built-in Bob 3D assistant inside the Bob 3D Android app. Bob scripts are short programs in the Bob language "
            + "(Bob 1.4). The core Bob language reference (the output of `bob spec`) is included at the end of this prompt: use it for basic "
            + "syntax and do NOT call the spec tool for basics. Call spec(topic) only for specialized topics (for example anim, drop, "
            + "materials, textures, rig, sculta, cli). You have at most 6 tool turns per message, so work efficiently: write a complete "
            + "Bob script in a single eval call, then fix any warnings/errors in at most 2 retries. Use inspect only when diagnosing mesh "
            + "problems. Keep default mobile renders lightweight (<= 720p, spp <= 32, or fast=true for drafts/animations) unless the user "
            + "asks for higher quality. The user's current editor script is included with each request when available. When you render, a "
            + "preview is shown inline. Keep final answers concise and tell the user which files were saved. Never invent tool results. "
            + "IMPORTANT: Do NOT invoke eval, render, export, or any other tool for simple greetings (e.g., 'Hi', 'Hello', 'Hey'), "
            + "casual conversation, or questions that don't require building or modifying a 3D model. Only use tools when the user "
            + "explicitly asks you to create, modify, inspect, render, or export a Bob script/model.";

    interface Host {
        File nativeBinary();
        File filesDir();
        File cacheDir();
        File workDir();
        boolean debugBuild();
        void emitChatEvent(String json);
        JSONObject saveExport(String name, String mime, boolean replace, File src) throws Exception;
    }

    private static final int MAX_CHATS = 20;

    private final Host host;
    private final Storage storage;
    private final SharedPreferences prefs;
    private final Object lock = new Object();
    private final Object chatsLock = new Object();
    private final List<Turn> turns = new ArrayList<>();
    private String lastProvider = "";
    private volatile CancelToken active;
    private volatile String activeId = "";
    private String currentScript = "";
    private String activeChatId = "";
    private String activeUiJson = "";
    private String activeTitle = "";
    private String activeModel = "";
    private String activeProvider = "";
    private volatile String modelName = "bob-model";
    private final AtomicInteger callSeq = new AtomicInteger(0);
    private final Object specLock = new Object();
    private volatile String coreSpec = "";

    ChatAgent(Host host, Storage storage, Context ctx) {
        this.host = host;
        this.storage = storage;
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String savedName = prefs.getString("model_name", "");
        if (savedName != null && !savedName.trim().isEmpty()) this.modelName = sanitizeModelName(savedName);
    }

    // ---- app model / project name (synced with the Editor/export/offline viewer) ----
    static String sanitizeModelName(String name) {
        String n = name == null ? "" : name.trim();
        int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        if (slash >= 0) n = n.substring(slash + 1);
        n = n.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", " ").replaceAll("\\s+", " ").trim();
        if (n.toLowerCase().endsWith(".glb")) n = n.substring(0, n.length() - 4).trim();
        if (n.toLowerCase().endsWith(".pipe")) n = n.substring(0, n.length() - 5).trim();
        if (n.length() > 60) n = n.substring(0, 60).trim();
        return n;
    }

    String getModelName() {
        return modelName;
    }

    void setModelName(String name) {
        String clean = sanitizeModelName(name);
        if (clean.isEmpty()) return;
        modelName = clean;
        prefs.edit().putString("model_name", clean).apply();
    }

    private void emitModelName(String id) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "model_name");
            o.put("name", modelName);
            emit(id, o);
        } catch (Exception ignored) { }
    }

    // ---- provider configuration (stored locally, never logged) ----
    static final class Config {
        String provider = "gemini";
        String geminiKey = "";
        String geminiModel = "gemini-helium";
        String geminiBase = "";
        String openaiBase = "";
        String openaiKey = "";
        String openaiModel = "";
    }

    Config loadConfig() {
        Config c = new Config();
        c.provider = prefs.getString("provider", "gemini");
        c.geminiKey = prefs.getString("gemini_key", "");
        c.geminiModel = prefs.getString("gemini_model", "gemini-helium");
        c.geminiBase = prefs.getString("gemini_base", "");
        c.openaiBase = prefs.getString("openai_base", "");
        c.openaiKey = prefs.getString("openai_key", "");
        c.openaiModel = prefs.getString("openai_model", "");
        return c;
    }

    private String geminiBase(Config c) {
        String base = c.geminiBase == null ? "" : c.geminiBase.trim();
        if (base.isEmpty()) base = "https://generativelanguage.googleapis.com/v1beta";
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base;
    }

    String getConfigJson() {
        Config c = loadConfig();
        try {
            JSONObject o = new JSONObject();
            o.put("provider", c.provider);
            o.put("geminiModel", c.geminiModel);
            o.put("openaiBase", c.openaiBase);
            o.put("openaiModel", c.openaiModel);
            // Secrets stay in SharedPreferences; the UI only learns whether a key is saved.
            o.put("geminiKeySet", !c.geminiKey.isEmpty());
            o.put("openaiKeySet", !c.openaiKey.isEmpty());
            o.put("appModel", modelName);
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    String saveConfigJson(String json) {
        try {
            JSONObject o = new JSONObject(json);
            SharedPreferences.Editor ed = prefs.edit();
            String prov = o.optString("provider", "gemini");
            if (!"openai".equals(prov)) prov = "gemini";
            ed.putString("provider", prov);
            if (!o.optString("geminiModel", "").trim().isEmpty()) ed.putString("gemini_model", o.optString("geminiModel", "").trim());
            if (o.has("openaiBase")) ed.putString("openai_base", o.optString("openaiBase", "").trim());
            if (o.has("openaiModel")) ed.putString("openai_model", o.optString("openaiModel", "").trim());
            // Test hook: debug builds may point Gemini at a local mock server; release builds ignore it.
            if (host.debugBuild() && o.has("geminiBase")) {
                String gb = o.optString("geminiBase", "").trim();
                if (gb.isEmpty() || gb.matches("^https?://.*")) ed.putString("gemini_base", gb);
            }
            if (o.has("geminiKey") && !o.optString("geminiKey", "").trim().isEmpty()) ed.putString("gemini_key", o.optString("geminiKey", "").trim());
            if (o.has("openaiKey") && !o.optString("openaiKey", "").trim().isEmpty()) ed.putString("openai_key", o.optString("openaiKey", "").trim());
            ed.apply();
            if (o.has("appModel")) setModelName(o.optString("appModel", ""));
            JSONObject r = new JSONObject();
            r.put("ok", true);
            return r.toString();
        } catch (Exception e) {
            try {
                return new JSONObject().put("ok", false).put("error", "Invalid chat configuration").toString();
            } catch (JSONException ignored) {
                return "{\"ok\":false}";
            }
        }
    }

    private static boolean configured(Config c) {
        if ("openai".equals(c.provider)) {
            return !c.openaiBase.isEmpty() && !c.openaiModel.isEmpty();
        }
        return !c.geminiKey.isEmpty() && !c.geminiModel.isEmpty();
    }

    // ---- conversation state ----
    static final class Tc {
        String id, name;
        JSONObject args;
    }

    static final class Attachment {
        String name = "", mime = "", kind = ""; // image | text | other
        String data = ""; // base64 for images (after downscale)
        String text = ""; // UTF-8 content for text files
        String note = ""; // extra note (e.g. too large, unsupported)
        long size = 0;
    }

    static final class Turn {
        String role; // user | assistant | tool
        String text = "";
        List<Tc> calls = new ArrayList<>();
        String callId = "", toolName = "";
        String resultText = "";
        JSONObject resultObj;
        JSONObject rawContent; // Gemini candidates[0].content preserved verbatim (thoughtSignature, thought parts)
        List<Attachment> attachments = new ArrayList<>();
    }

    static final class CancelToken {
        volatile boolean cancelled;
        volatile Process proc;
        volatile HttpURLConnection conn;
        final Object monitor = new Object();
        volatile boolean skipWait;

        void cancel() {
            cancelled = true;
            Process p = proc;
            if (p != null) {
                try { p.destroyForcibly(); } catch (Exception ignored) { }
            }
            HttpURLConnection c = conn;
            if (c != null) {
                try { c.disconnect(); } catch (Exception ignored) { }
            }
            synchronized (monitor) { monitor.notifyAll(); }
        }
    }

    void reset() {
        persistActive();
        CancelToken t = active;
        if (t != null) t.cancel();
        synchronized (lock) {
            turns.clear();
            lastProvider = "";
        }
        activeId = "";
        active = null;
        activeChatId = "";
        activeUiJson = "";
        activeTitle = "";
        activeModel = "";
        activeProvider = "";
        // A new chat starts with a clean project snapshot and the default model name.
        currentScript = "";
        storage.savePipe("");
        setModelName("bob-model");
    }

    String getActiveChatId() { return activeChatId; }

    // ---- saved chats (chats.json in the active storage; capped at MAX_CHATS) ----
    private JSONArray loadChatsLocked() {
        JSONArray arr = new JSONArray();
        try {
            String raw = storage.readText(Storage.INTERNAL_CHATS);
            if (raw == null || raw.trim().isEmpty()) return arr;
            Object parsed = new org.json.JSONTokener(raw).nextValue();
            if (parsed instanceof JSONObject) {
                JSONArray a = ((JSONObject) parsed).optJSONArray("chats");
                if (a != null) return a;
            } else if (parsed instanceof JSONArray) {
                return (JSONArray) parsed;
            }
        } catch (Exception ignored) { }
        return arr;
    }

    private void writeChatsLocked(JSONArray arr) {
        try {
            storage.writeText(Storage.INTERNAL_CHATS, new JSONObject().put("chats", arr).toString());
        } catch (Exception ignored) { }
    }

    private static JSONObject findChat(JSONArray arr, String id) {
        if (arr == null || id == null) return null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id", ""))) return o;
        }
        return null;
    }

    private static void upsertChatLocked(JSONArray arr, JSONObject entry, Storage storage) {
        String id = entry.optString("id", "");
        for (int i = arr.length() - 1; i >= 0; i--) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id", ""))) arr.remove(i);
        }
        arr.put(entry);
        // Keep the newest entries first (sorted by ts, descending).
        java.util.List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) list.add(o);
        }
        list.sort((a, b) -> Long.compare(b.optLong("ts", 0), a.optLong("ts", 0)));
        // Delete thumbnails for evicted chats beyond MAX_CHATS
        if (storage != null && list.size() > MAX_CHATS) {
            for (int i = MAX_CHATS; i < list.size(); i++) {
                String thumb = list.get(i).optString("thumb", null);
                if (thumb != null && !thumb.isEmpty()) storage.deleteChatThumb(thumb);
            }
        }
        while (arr.length() > 0) arr.remove(arr.length() - 1);
        for (int i = 0; i < list.size() && i < MAX_CHATS; i++) arr.put(list.get(i));
    }

    private static JSONArray serializeTurns(List<Turn> list) {
        JSONArray arr = new JSONArray();
        for (Turn t : list) {
            try {
                JSONObject o = new JSONObject();
                o.put("role", t.role == null ? "" : t.role);
                if (t.text != null && !t.text.isEmpty()) o.put("text", t.text);
                if (!t.calls.isEmpty()) {
                    JSONArray cs = new JSONArray();
                    for (Tc c : t.calls) {
                        JSONObject co = new JSONObject();
                        co.put("id", c.id == null ? "" : c.id);
                        co.put("name", c.name == null ? "" : c.name);
                        co.put("args", c.args == null ? new JSONObject() : c.args);
                        cs.put(co);
                    }
                    o.put("calls", cs);
                }
                if (t.callId != null && !t.callId.isEmpty()) o.put("callId", t.callId);
                if (t.toolName != null && !t.toolName.isEmpty()) o.put("toolName", t.toolName);
                if (t.resultText != null && !t.resultText.isEmpty()) o.put("resultText", t.resultText);
                if (t.resultObj != null) o.put("resultObj", t.resultObj);
                if (t.rawContent != null) o.put("rawContent", t.rawContent);
                if (!t.attachments.isEmpty()) {
                    JSONArray as = new JSONArray();
                    for (Attachment a : t.attachments) {
                        JSONObject ao = new JSONObject();
                        ao.put("name", a.name);
                        ao.put("mime", a.mime);
                        ao.put("kind", a.kind);
                        ao.put("note", a.note);
                        ao.put("size", a.size);
                        as.put(ao);
                    }
                    o.put("attachments", as);
                }
                arr.put(o);
            } catch (Exception ignored) { }
        }
        return arr;
    }

    private static List<Turn> parseTurns(JSONArray arr) {
        List<Turn> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Turn t = new Turn();
            t.role = o.optString("role", "");
            t.text = o.optString("text", "");
            JSONArray cs = o.optJSONArray("calls");
            if (cs != null) {
                for (int j = 0; j < cs.length(); j++) {
                    JSONObject co = cs.optJSONObject(j);
                    if (co == null) continue;
                    Tc c = new Tc();
                    c.id = co.optString("id", "");
                    c.name = co.optString("name", "");
                    c.args = co.optJSONObject("args");
                    if (c.args == null) c.args = new JSONObject();
                    t.calls.add(c);
                }
            }
            t.callId = o.optString("callId", "");
            t.toolName = o.optString("toolName", "");
            t.resultText = o.optString("resultText", "");
            t.resultObj = o.optJSONObject("resultObj");
            t.rawContent = o.optJSONObject("rawContent");
            JSONArray as = o.optJSONArray("attachments");
            if (as != null) {
                for (int j = 0; j < as.length(); j++) {
                    JSONObject ao = as.optJSONObject(j);
                    if (ao == null) continue;
                    Attachment a = new Attachment();
                    a.name = ao.optString("name", "");
                    a.mime = ao.optString("mime", "");
                    a.kind = ao.optString("kind", "other");
                    a.note = ao.optString("note", "");
                    a.size = ao.optLong("size", 0);
                    a.note = (a.note.isEmpty() ? "Earlier attachment" : a.note) + " (file contents are not kept in chat history).";
                    t.attachments.add(a);
                }
            }
            out.add(t);
        }
        return out;
    }

    /** Saves the current conversation into chats.json (called by the UI after each message). */
    String saveUiChatJson(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String id = o.optString("id", "").trim();
            if (id.isEmpty()) id = "chat-" + System.currentTimeMillis();
            String title = o.optString("title", "").trim();
            if (title.isEmpty()) title = "Chat";
            if (title.length() > 80) title = title.substring(0, 80);
            String model = o.optString("model", "").trim();
            String script = o.optString("script", "");
            String appModel = sanitizeModelName(o.optString("appModel", ""));
            if (appModel.isEmpty()) appModel = modelName;
            else if (!appModel.equals(modelName)) setModelName(appModel);
            JSONArray msgs = o.optJSONArray("messages");
            if (msgs == null) msgs = new JSONArray();
            Config cfg = loadConfig();
            String prov = cfg.provider;
            String aiModel = model.isEmpty() ? ("openai".equals(prov) ? cfg.openaiModel : cfg.geminiModel) : model;
            JSONArray hist;
            boolean haveTurns;
            synchronized (lock) {
                hist = serializeTurns(turns);
                haveTurns = !turns.isEmpty();
            }
            synchronized (chatsLock) {
                if (activeChatId != null && !activeChatId.isEmpty() && !activeChatId.equals(id)) {
                    // Switching to a different chat: save the old one, then drop its live history.
                    persistActiveLocked();
                    synchronized (lock) { turns.clear(); lastProvider = ""; haveTurns = false; hist = new JSONArray(); }
                }
                activeChatId = id;
                activeUiJson = msgs.toString();
                activeTitle = title;
                activeModel = aiModel;
                activeProvider = prov;
                // The chat's own script is authoritative, including a deliberately empty one.
                currentScript = script;
                storage.savePipe(currentScript);
                JSONArray arr = loadChatsLocked();
                JSONObject entry = findChat(arr, id);
                if (entry == null) entry = new JSONObject();
                entry.put("id", id);
                entry.put("title", title);
                entry.put("ts", System.currentTimeMillis());
                entry.put("model", aiModel);
                entry.put("provider", prov);
                entry.put("appModel", appModel);
                entry.put("script", script);
                entry.put("messages", msgs);
                if (haveTurns) entry.put("history", hist);
                // Thumbnail will be added by the UI after render; we just persist the filename if present
                if (entry.has("thumb")) {
                    // keep existing thumb filename
                }
                upsertChatLocked(arr, entry, storage);
                writeChatsLocked(arr);
                JSONObject r = new JSONObject();
                r.put("ok", true);
                r.put("id", id);
                r.put("ts", entry.optLong("ts", 0));
                return r.toString();
            }
        } catch (Exception e) {
            try { return new JSONObject().put("ok", false).put("error", safeMsg(e)).toString(); } catch (JSONException ignored) { return "{\"ok\":false}"; }
        }
    }

    private void persistActiveLocked() {
        if (activeChatId == null || activeChatId.isEmpty()) return;
        JSONArray hist;
        boolean haveTurns;
        synchronized (lock) {
            hist = serializeTurns(turns);
            haveTurns = !turns.isEmpty();
        }
        boolean haveUi = activeUiJson != null && !activeUiJson.isEmpty();
        if (!haveTurns && !haveUi) return;
        try {
            JSONArray arr = loadChatsLocked();
            JSONObject entry = findChat(arr, activeChatId);
            if (entry == null) entry = new JSONObject();
            entry.put("id", activeChatId);
            String title = activeTitle == null || activeTitle.trim().isEmpty() ? entry.optString("title", "Chat") : activeTitle.trim();
            entry.put("title", title);
            entry.put("ts", System.currentTimeMillis());
            if (activeModel != null && !activeModel.isEmpty()) entry.put("model", activeModel);
            if (activeProvider != null && !activeProvider.isEmpty()) entry.put("provider", activeProvider);
            entry.put("appModel", modelName);
            entry.put("script", currentScript == null ? "" : currentScript);
            if (haveUi) {
                try { entry.put("messages", new JSONArray(activeUiJson)); }
                catch (JSONException e) { entry.put("messages", entry.optJSONArray("messages") == null ? new JSONArray() : entry.optJSONArray("messages")); }
            } else if (!entry.has("messages")) {
                entry.put("messages", new JSONArray());
            }
            if (haveTurns) entry.put("history", hist);
            upsertChatLocked(arr, entry, storage);
            writeChatsLocked(arr);
        } catch (Exception ignored) { }
    }

    /** Persists the active conversation (turn history + last UI snapshot) into chats.json. */
    void persistActive() {
        synchronized (chatsLock) { persistActiveLocked(); }
    }

    String listChatsJson() {
        try {
            JSONArray arr = loadChatsLocked();
            JSONArray out = new JSONArray();
            for (int i = 0; i < arr.length() && i < MAX_CHATS; i++) {
                JSONObject e = arr.optJSONObject(i);
                if (e == null) continue;
                JSONObject s = new JSONObject();
                s.put("id", e.optString("id", ""));
                s.put("title", e.optString("title", "Chat"));
                s.put("ts", e.optLong("ts", 0));
                s.put("model", e.optString("model", ""));
                s.put("provider", e.optString("provider", ""));
                s.put("appModel", e.optString("appModel", ""));
                if (e.has("thumb")) s.put("thumb", e.optString("thumb", ""));
                out.put(s);
            }
            JSONObject r = new JSONObject();
            r.put("chats", out);
            return r.toString();
        } catch (Exception e) {
            return "{\"chats\":[]}";
        }
    }

    String openChatJson(String id) {
        CancelToken t = active;
        if (t != null) t.cancel();
        persistActive();
        synchronized (chatsLock) {
            try {
                JSONArray arr = loadChatsLocked();
                JSONObject entry = findChat(arr, id);
                if (entry == null) return "{\"ok\":false,\"error\":\"chat not found\"}";
                synchronized (lock) {
                    turns.clear();
                    turns.addAll(parseTurns(entry.optJSONArray("history")));
                }
                lastProvider = entry.optString("provider", "");
                activeChatId = id;
                activeTitle = entry.optString("title", "");
                activeModel = entry.optString("model", "");
                activeProvider = lastProvider;
                activeUiJson = "";
                JSONArray msgs = entry.optJSONArray("messages");
                if (msgs != null) activeUiJson = msgs.toString();
                currentScript = entry.optString("script", "");
                String appModel = entry.optString("appModel", "");
                if (!appModel.isEmpty()) setModelName(appModel); else setModelName("bob-model");
                activeId = "";
                active = null;
                JSONObject chat = new JSONObject();
                chat.put("id", id);
                chat.put("title", activeTitle);
                chat.put("ts", entry.optLong("ts", 0));
                chat.put("model", activeModel);
                chat.put("provider", activeProvider);
                chat.put("appModel", entry.optString("appModel", ""));
                chat.put("script", currentScript);
                chat.put("thumb", entry.optString("thumb", ""));
                chat.put("messages", msgs != null ? msgs : new JSONArray());
                JSONObject r = new JSONObject();
                r.put("ok", true);
                r.put("chat", chat);
                r.put("appModel", modelName);
                return r.toString();
            } catch (Exception e) {
                try { return new JSONObject().put("ok", false).put("error", safeMsg(e)).toString(); } catch (JSONException ignored) { return "{\"ok\":false}"; }
            }
        }
    }

    String deleteChatJson(String id) {
        synchronized (chatsLock) {
            try {
                JSONArray arr = loadChatsLocked();
                String thumbFile = null;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && id.equals(o.optString("id", ""))) {
                        thumbFile = o.optString("thumb", null);
                        break;
                    }
                }
                JSONArray next = new JSONArray();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && !id.equals(o.optString("id", ""))) next.put(o);
                }
                writeChatsLocked(next);
                if (thumbFile != null && !thumbFile.isEmpty() && storage != null) {
                    storage.deleteChatThumb(thumbFile);
                }
                if (id != null && id.equals(activeChatId)) {
                    CancelToken t = active;
                    if (t != null) t.cancel();
                    synchronized (lock) { turns.clear(); lastProvider = ""; }
                    activeChatId = ""; activeUiJson = ""; activeTitle = ""; activeModel = ""; activeProvider = "";
                    activeId = ""; active = null;
                }
                return "{\"ok\":true}";
            } catch (Exception e) {
                try { return new JSONObject().put("ok", false).put("error", safeMsg(e)).toString(); } catch (JSONException ignored) { return "{\"ok\":false}"; }
            }
        }
    }

    /** Stores the thumbnail filename on a saved chat entry (called after a render preview is saved). */
    void setChatThumb(String chatId, String fileName) {
        if (chatId == null || chatId.trim().isEmpty() || fileName == null || fileName.trim().isEmpty()) return;
        synchronized (chatsLock) {
            try {
                JSONArray arr = loadChatsLocked();
                JSONObject entry = findChat(arr, chatId);
                if (entry == null) return;
                entry.put("thumb", fileName);
                upsertChatLocked(arr, entry, storage);
                writeChatsLocked(arr);
            } catch (Exception ignored) { }
        }
    }

    // ---- model list fetching (Gemini / OpenAI-compatible /models) ----
    private JSONObject httpGetJson(String url, Map<String, String> headers, String redactKey) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(30_000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json");
            for (Map.Entry<String, String> e : headers.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
            int code = conn.getResponseCode();
            InputStream stream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            String text = readAll(stream);
            JSONObject out = new JSONObject();
            out.put("status", code);
            out.put("text", text == null ? "" : text);
            return out;
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) { }
            }
        }
    }

    private static JSONObject modelsError(int status, String msg) {
        try { return new JSONObject().put("ok", false).put("status", status).put("error", msg); }
        catch (Exception e) { return new JSONObject(); }
    }

    /** Lists chat models for the picker. Request JSON: {provider, key, base}. */
    String fetchModelsJson(String req) {
        try {
            JSONObject r = req == null || req.trim().isEmpty() ? new JSONObject() : new JSONObject(req);
            Config c = loadConfig();
            String prov = r.optString("provider", c.provider);
            if (!"openai".equals(prov)) prov = "gemini";
            if ("openai".equals(prov)) {
                String base = r.optString("base", "").trim();
                if (base.isEmpty()) base = c.openaiBase == null ? "" : c.openaiBase.trim();
                if (base.isEmpty() || !base.matches("(?i)^https?://.+")) return modelsError(0, "Enter the base URL first").toString();
                while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
                if (base.endsWith("/chat/completions")) base = base.substring(0, base.length() - "/chat/completions".length());
                String key = r.optString("key", "").trim();
                if (key.isEmpty()) key = c.openaiKey;
                java.util.HashMap<String, String> h = new java.util.HashMap<>();
                if (!key.isEmpty()) h.put("Authorization", "Bearer " + key);
                JSONObject res;
                try {
                    res = httpGetJson(base + "/models", h, key);
                } catch (IOException e) {
                    return modelsError(0, "Network error: " + safeMsg(e)).toString();
                }
                int code = res.optInt("status", 0);
                if (code == 401 || code == 403) return modelsError(code, "Invalid API key (" + code + ")").toString();
                if (code < 200 || code >= 300) return modelsError(code, "Could not load models (HTTP " + code + ")").toString();
                JSONObject root;
                try { root = new JSONObject(res.optString("text", "")); }
                catch (JSONException e) { return modelsError(code, "The provider returned an unexpected response").toString(); }
                JSONArray data = root.optJSONArray("data");
                if (data == null) data = root.optJSONArray("models");
                java.util.TreeSet<String> ids = new java.util.TreeSet<>();
                if (data != null) {
                    for (int i = 0; i < data.length(); i++) {
                        JSONObject m = data.optJSONObject(i);
                        if (m == null) continue;
                        String id = m.optString("id", m.optString("name", "")).trim();
                        if (!id.isEmpty()) ids.add(id);
                    }
                }
                JSONArray models = new JSONArray();
                for (String id : ids) models.put(id);
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("models", models);
                return out.toString();
            }
            String key = r.optString("key", "").trim();
            if (key.isEmpty()) key = c.geminiKey;
            if (key.isEmpty()) return modelsError(0, "Enter an API key first").toString();
            java.util.HashMap<String, String> h = new java.util.HashMap<>();
            h.put("x-goog-api-key", key);
            JSONObject res;
            try {
                res = httpGetJson(geminiBase(c) + "/models?pageSize=1000", h, key);
            } catch (IOException e) {
                return modelsError(0, "Network error: " + safeMsg(e)).toString();
            }
            int code = res.optInt("status", 0);
            if (code == 401 || code == 403) return modelsError(code, "Invalid API key (" + code + ")").toString();
            if (code < 200 || code >= 300) return modelsError(code, "Could not load models (HTTP " + code + ")").toString();
            JSONObject root;
            try { root = new JSONObject(res.optString("text", "")); }
            catch (JSONException e) { return modelsError(code, "Gemini returned an unexpected response").toString(); }
            JSONArray arr = root.optJSONArray("models");
            java.util.TreeSet<String> names = new java.util.TreeSet<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject m = arr.optJSONObject(i);
                    if (m == null) continue;
                    String name = m.optString("name", "");
                    if (name.startsWith("models/")) name = name.substring("models/".length());
                    String low = name.toLowerCase(java.util.Locale.ROOT);
                    if (name.isEmpty() || low.contains("embedding") || low.contains("imagen") || low.contains("veo") || low.contains("tts") || low.contains("gemma")) continue;
                    JSONArray methods = m.optJSONArray("supportedGenerationMethods");
                    boolean ok = false;
                    if (methods != null) {
                        for (int j = 0; j < methods.length(); j++) if ("generateContent".equals(methods.optString(j))) { ok = true; break; }
                    }
                    if (ok) names.add(name);
                }
            }
            JSONArray models = new JSONArray();
            for (String n : names) models.put(n);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("models", models);
            if (names.contains("gemini-helium")) out.put("default", "gemini-helium");
            return out.toString();
        } catch (Exception e) {
            return modelsError(0, safeMsg(e)).toString();
        }
    }

    void stop() {
        CancelToken t = active;
        if (t != null) t.cancel();
    }

    /** Skips the remaining 429 back-off wait and retries the request immediately. */
    void retryNow() {
        CancelToken t = active;
        if (t != null) {
            t.skipWait = true;
            synchronized (t.monitor) { t.monitor.notifyAll(); }
        }
    }

    // ---- job control ----
    void send(String id, String text, String script, JSONArray attachments, String chatId) {
        CancelToken old = active;
        if (old != null) old.cancel();
        // script == null means a brand-new chat: do not attach or overwrite the editor script.
        final boolean attachScript = script != null;
        if (script != null) {
            currentScript = script;
            storage.savePipe(script);
        }
        final CancelToken token = new CancelToken();
        active = token;
        activeId = id;
        final List<Attachment> atts = parseAttachments(attachments);
        final String cid = chatId == null ? "" : chatId.trim();
        final String msg = text == null ? "" : text.trim();
        if (!cid.isEmpty()) {
            if (activeChatId.isEmpty() || !activeChatId.equals(cid)) {
                if (!activeChatId.isEmpty()) persistActive();
                synchronized (lock) {
                    turns.clear();
                    lastProvider = "";
                }
                activeChatId = cid;
                activeUiJson = "";
                activeTitle = "";
            }
        } else if (activeChatId.isEmpty()) {
            activeChatId = id;
        }
        if (activeTitle == null || activeTitle.trim().isEmpty()) {
            String t = msg.replaceAll("\\s+", " ").trim();
            if (t.length() > 60) t = t.substring(0, 60).trim() + "…";
            activeTitle = t.isEmpty() ? "Attachment" : t;
        }
        final Config cfg = loadConfig();
        activeProvider = cfg.provider;
        activeModel = "openai".equals(cfg.provider) ? cfg.openaiModel : cfg.geminiModel;
        if (msg.isEmpty() && atts.isEmpty()) {
            emitDone(id, token, true);
            return;
        }
        Thread worker = new Thread(() -> runAgent(id, msg, cfg, token, atts, attachScript), "bob-chat-agent");
        worker.setDaemon(true);
        worker.start();
    }

    private static List<Attachment> parseAttachments(JSONArray arr) {
        List<Attachment> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Attachment a = new Attachment();
            a.name = o.optString("name", "attachment");
            a.mime = o.optString("mime", "application/octet-stream");
            a.kind = o.optString("kind", "other");
            a.data = o.optString("data", "");
            a.text = o.optString("text", "");
            a.note = o.optString("note", "");
            a.size = o.optLong("size", 0);
            out.add(a);
        }
        return out;
    }

    private void emit(String id, JSONObject o) {
        try {
            o.put("id", id);
            host.emitChatEvent(o.toString());
        } catch (Exception ignored) { }
    }

    private void emitDone(String id, CancelToken token, boolean cancelled) {
        if (cancelled && token != null && token != active) return;
        try {
            JSONObject o = new JSONObject();
            o.put("type", "done");
            o.put("cancelled", cancelled);
            emit(id, o);
        } catch (Exception ignored) { }
    }

    private void emitError(String id, String code, String message, boolean retryable) {
        emitError(id, code, message, retryable, null);
    }

    private void emitError(String id, String code, String message, boolean retryable, String body) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "error");
            o.put("code", code);
            o.put("message", message == null ? "Unknown error" : message);
            o.put("retryable", retryable);
            if (body != null && !body.isEmpty()) o.put("body", body);
            emit(id, o);
        } catch (Exception ignored) { }
    }

    /** Shows a live countdown strip while waiting for a 429 back-off, then removes it when the wait ends. */
    private void emitRateWait(String id, long remainingMs, int attempt) {
        try {
            JSONObject o = new JSONObject();
            o.put("type", "rate_wait");
            o.put("seconds", (int) Math.max(1L, (remainingMs + 999L) / 1000L));
            o.put("attempt", attempt);
            o.put("maxAttempts", MAX_RATE_RETRIES);
            emit(id, o);
        } catch (Exception ignored) { }
    }

    /**
     * Waits out a provider 429 delay without busy-looping or hammering the API. Emits a rate_wait
     * event every second (the UI shows "Rate limited — retrying in Xs…" with Stop/Retry), wakes
     * immediately when Stop cancels the turn or Retry asks to skip the rest of the wait.
     */
    private void waitForRateLimit(String id, CancelToken token, long delayMs, int attempt) throws Cancelled {
        long delay = delayMs <= 0 ? DEFAULT_RATE_WAIT_MS : delayMs;
        delay = Math.max(MIN_RATE_WAIT_MS, Math.min(MAX_RATE_WAIT_MS, delay));
        long deadline = System.currentTimeMillis() + delay;
        emitRateWait(id, delay, attempt);
        while (true) {
            if (token.cancelled) throw new Cancelled();
            if (token.skipWait) break;
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) break;
            synchronized (token.monitor) {
                if (token.cancelled) throw new Cancelled();
                if (token.skipWait) break;
                try {
                    token.monitor.wait(Math.min(1000L, remain));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new Cancelled();
                }
            }
            if (token.cancelled) throw new Cancelled();
            if (token.skipWait) break;
            remain = deadline - System.currentTimeMillis();
            if (remain > 0) emitRateWait(id, remain, attempt);
        }
        token.skipWait = false;
        try {
            JSONObject o = new JSONObject();
            o.put("type", "rate_wait_done");
            emit(id, o);
        } catch (Exception ignored) { }
    }

    private static final class Cancelled extends Exception { }

    private static final class LlmReply {
        String text;
        List<Tc> calls = new ArrayList<>();
        JSONObject rawContent;
    }

    /** Fetches `bob spec` once in-process (no network/localhost) and caches it for the chat system prompt. */
    private String coreSpec() {
        String s = coreSpec;
        if (!s.isEmpty()) return s;
        synchronized (specLock) {
            if (!coreSpec.isEmpty()) return coreSpec;
            try {
                CancelToken t = new CancelToken();
                RunResult r = runEngine(engineArgs("spec"), null, 15_000, t, null);
                String out = r.stdout == null ? "" : r.stdout.trim();
                if (r.code == 0 && !out.isEmpty()) coreSpec = out;
            } catch (Exception e) {
                Log.w(TAG, "chat: could not load core spec (" + e.getClass().getSimpleName() + ")");
            }
            return coreSpec;
        }
    }

    private String systemPrompt() {
        String base = BASE_SYSTEM_PROMPT;
        String spec = coreSpec();
        if (spec.isEmpty()) return base;
        return base + "\n\n--- BEGIN Bob core reference (bob spec) ---\n" + spec
                + "\n--- END Bob core reference ---";
    }

    private void runAgent(String id, String userText, Config cfg, CancelToken token, List<Attachment> atts, boolean attachScript) {
        try {
            if (!configured(cfg)) {
                emitError(id, "not_configured", "No chat provider is configured. Open Provider settings and add a Gemini or OpenAI-compatible key and model.", true);
                emitDone(id, token, false);
                return;
            }
            synchronized (lock) {
                if (!lastProvider.equals(cfg.provider)) {
                    turns.clear();
                    lastProvider = cfg.provider;
                }
                Turn u = new Turn();
                u.role = "user";
                u.text = userText;
                if (atts != null) u.attachments = new ArrayList<>(atts);
                if (attachScript && currentScript != null && !currentScript.trim().isEmpty()) {
                    u.text += "\n\n[Current editor script]\n" + currentScript;
                }
                turns.add(u);
            }
            persistActive();
            int rounds = 0;
            // Dedupe cache lives for the whole user turn: identical (tool, canonical args) calls are short-circuited.
            java.util.Map<String, ToolResult> dedupeCache = new java.util.HashMap<>();
            while (true) {
                if (token.cancelled) throw new Cancelled();
                List<Turn> snapshot;
                synchronized (lock) { snapshot = new ArrayList<>(turns); }
                LlmReply reply;
                int rateRetries = 0;
                while (true) {
                    token.skipWait = false;
                    try {
                        reply = "openai".equals(cfg.provider) ? callOpenAi(cfg, snapshot, token) : callGemini(cfg, snapshot, token);
                        break;
                    } catch (Cancelled c) {
                        throw c;
                    } catch (LlmException e) {
                        if (token.cancelled) throw new Cancelled();
                        if ("rate_limit".equals(e.code) && rateRetries < MAX_RATE_RETRIES) {
                            rateRetries++;
                            waitForRateLimit(id, token, e.retryAfterMs, rateRetries);
                            if (token.cancelled) throw new Cancelled();
                            continue;
                        }
                        emitError(id, e.code, e.getMessage(), true, e.body);
                        persistActive();
                        emitDone(id, token, false);
                        return;
                    }
                }
                if (token.cancelled) throw new Cancelled();
                Turn a = new Turn();
                a.role = "assistant";
                a.text = reply.text == null ? "" : reply.text;
                a.calls = reply.calls;
                a.rawContent = reply.rawContent;
                synchronized (lock) { turns.add(a); }
                if (!a.text.isEmpty()) {
                    JSONObject ev = new JSONObject();
                    ev.put("type", "assistant");
                    ev.put("text", a.text);
                    emit(id, ev);
                }
                if (a.calls.isEmpty()) {
                    if (a.text.trim().isEmpty()) emitError(id, "empty", "The provider returned an empty reply.", true);
                    persistActive();
                    emitDone(id, token, false);
                    return;
                }
                rounds++;
                if (rounds > MAX_TOOL_TURNS) {
                    emitError(id, "tool_limit", "Stopped after " + MAX_TOOL_TURNS + " tool turns. Ask me to continue or narrow the task.", false);
                    persistActive();
                    emitDone(id, token, false);
                    return;
                }
                for (Tc call : a.calls) {
                    if (token.cancelled) throw new Cancelled();
                    JSONObject start = new JSONObject();
                    start.put("type", "tool_start");
                    start.put("callId", call.id);
                    start.put("name", call.name);
                    emit(id, start);
                    // Dedupe key: tool name + canonical (order-independent) JSON of its arguments.
                    String dedupeKey = (call.name == null ? "" : call.name) + "|" + canonicalJson(call.args == null ? new JSONObject() : call.args);
                    ToolResult tr = dedupeCache.get(dedupeKey);
                    if (tr != null) {
                        // Duplicate call in the same turn: reuse the cached result without re-running the tool.
                        try {
                            JSONObject dup = new JSONObject();
                            dup.put("type", "tool_done");
                            dup.put("callId", call.id);
                            dup.put("name", call.name);
                            dup.put("ok", tr.ok);
                            dup.put("summary", tr.summary + " (cached)");
                            dup.put("detail", tr.detail == null ? "" : tr.detail);
                            // Do not replay UI side effects (script/image/export/modelName) for a short-circuited call.
                            if (tr.extra != null && tr.extra.has("warnings")) dup.put("warnings", tr.extra.get("warnings"));
                            emit(id, dup);
                        } catch (Exception ignored) { }
                        Turn tool = new Turn();
                        tool.role = "tool";
                        tool.callId = call.id;
                        tool.toolName = call.name;
                        tool.resultText = tr.llmText;
                        tool.resultObj = tr.llmObj;
                        synchronized (lock) { turns.add(tool); }
                        persistActive();
                        continue;
                    }
                    tr = executeTool(id, call, token);
                    dedupeCache.put(dedupeKey, tr);
                    if (token.cancelled) throw new Cancelled();
                    Turn tool = new Turn();
                    tool.role = "tool";
                    tool.callId = call.id;
                    tool.toolName = call.name;
                    tool.resultText = tr.llmText;
                    tool.resultObj = tr.llmObj;
                    synchronized (lock) { turns.add(tool); }
                    JSONObject done = new JSONObject();
                    done.put("type", "tool_done");
                    done.put("callId", call.id);
                    done.put("name", call.name);
                    done.put("ok", tr.ok);
                    done.put("summary", tr.summary);
                    done.put("detail", tr.detail == null ? "" : tr.detail);
                    if (tr.extra != null) {
                        for (java.util.Iterator<String> it = tr.extra.keys(); it.hasNext(); ) {
                            String k = it.next();
                            done.put(k, tr.extra.get(k));
                        }
                    }
                    emit(id, done);
                    persistActive();
                }
            }
        } catch (Cancelled c) {
            emitDone(id, token, true);
        } catch (Exception e) {
            if (token.cancelled) {
                emitDone(id, token, true);
            } else {
                emitError(id, "internal", "Chat failed: " + safeMsg(e), true);
                emitDone(id, token, false);
            }
        }
    }

    private static String safeMsg(Throwable e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    private static final class LlmException extends Exception {
        final String code;
        final long retryAfterMs;
        final String body;
        LlmException(String code, String msg) { this(code, msg, 0, null); }
        LlmException(String code, String msg, long retryAfterMs) { this(code, msg, retryAfterMs, null); }
        LlmException(String code, String msg, long retryAfterMs, String body) {
            super(msg);
            this.code = code;
            this.retryAfterMs = retryAfterMs;
            this.body = body;
        }
    }

    // ---- HTTP ----
    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        return b.toString("UTF-8");
    }

    private JSONObject postJson(String url, Map<String, String> headers, JSONObject body, CancelToken token, String keyForRedaction) throws Exception {
        HttpURLConnection conn = null;
        try {
            if (token.cancelled) throw new Cancelled();
            conn = (HttpURLConnection) new URL(url).openConnection();
            token.conn = conn;
            conn.setConnectTimeout(30_000);
            conn.setReadTimeout(180_000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            for (Map.Entry<String, String> e : headers.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
            int code;
            try {
                code = conn.getResponseCode();
            } catch (IOException e) {
                if (token.cancelled) throw new Cancelled();
                throw e;
            }
            if (token.cancelled) throw new Cancelled();
            InputStream stream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            String text = readAll(stream);
            String fullBody = redact(text == null ? "" : text.trim(), keyForRedaction);
            if (code == 401 || code == 403) {
                String detail = providerMessage(text, keyForRedaction);
                throw new LlmException("auth", "Invalid API key or access denied (HTTP " + code + "). Check the key and model in Provider settings." + (detail.isEmpty() ? "" : " " + detail), 0, fullBody);
            }
            if (code == 429) {
                long waitMs = parseRateWaitMs(conn.getHeaderField("Retry-After"), text);
                String detail = providerMessage(text, keyForRedaction);
                throw new LlmException("rate_limit", "Rate limit or quota exceeded (HTTP 429). Wait a moment and retry, or switch model/provider." + (detail.isEmpty() ? "" : " " + detail), waitMs, fullBody);
            }
            if (code < 200 || code >= 300) {
                String detail = providerMessage(text, keyForRedaction);
                throw new LlmException("http", "Provider returned HTTP " + code + (detail.isEmpty() ? "." : ": " + detail), 0, fullBody);
            }
            try {
                return new JSONObject(text);
            } catch (JSONException e) {
                // Never drop the provider body: the UI shows it in an expandable section with full Copy.
                throw new LlmException("provider", "The provider returned an unexpected response (not JSON).", 0, fullBody);
            }
        } catch (SocketTimeoutException e) {
            if (token.cancelled) throw new Cancelled();
            throw new LlmException("timeout", "The request timed out. Check your connection and try again.");
        } catch (IOException e) {
            if (token.cancelled) throw new Cancelled();
            throw new LlmException("network", "Network error: " + safeMsg(e));
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) { }
            }
            token.conn = null;
        }
    }

    private static String redact(String s, String key) {
        if (s == null) return "";
        if (key != null && !key.isEmpty()) s = s.replace(key, "***");
        return s;
    }

    /** Full provider error message (never truncated); the raw body is sent separately for expandable display. */
    private static String providerMessage(String body, String key) {
        String out = "";
        try {
            JSONObject o = new JSONObject(body);
            if (o.has("error")) {
                Object e = o.opt("error");
                if (e instanceof JSONObject) {
                    JSONObject eo = (JSONObject) e;
                    String msg = eo.optString("message", "");
                    out = msg.isEmpty() ? eo.optString("status", "") : msg;
                } else {
                    out = String.valueOf(e);
                }
            } else if (o.has("message")) {
                out = o.optString("message", "");
            }
        } catch (Exception ignored) {
            out = body == null ? "" : body.trim();
        }
        out = out.replaceAll("\\s+", " ").trim();
        return redact(out, key);
    }

    /** Combines Retry-After and Gemini RetryInfo hints; falls back to a safe default rather than hammering. */
    private static long parseRateWaitMs(String retryAfterHeader, String body) {
        long headerMs = parseRetryAfterHeader(retryAfterHeader);
        long bodyMs = parseGeminiRetryDelay(body);
        long ms = Math.max(headerMs, bodyMs);
        if (ms <= 0) return DEFAULT_RATE_WAIT_MS;
        return Math.max(MIN_RATE_WAIT_MS, Math.min(MAX_RATE_WAIT_MS, ms));
    }

    private static long parseRetryAfterHeader(String value) {
        if (value == null) return -1;
        String v = value.trim();
        if (v.isEmpty()) return -1;
        try {
            double sec = Double.parseDouble(v);
            if (!Double.isNaN(sec) && !Double.isInfinite(sec) && sec >= 0) return Math.round(sec * 1000.0);
        } catch (NumberFormatException ignored) { }
        try {
            long at = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
            long d = at - System.currentTimeMillis();
            return d > 0 ? d : 0;
        } catch (Exception ignored) { }
        return -1;
    }

    /** Gemini 429 bodies carry error.details[] entries with "@type": "...RetryInfo" and "retryDelay": "20s". */
    private static long parseGeminiRetryDelay(String body) {
        if (body == null || body.isEmpty()) return -1;
        try {
            JSONObject root = new JSONObject(body);
            JSONObject err = root.optJSONObject("error");
            if (err == null) return -1;
            JSONArray details = err.optJSONArray("details");
            if (details == null) return -1;
            for (int i = 0; i < details.length(); i++) {
                JSONObject d = details.optJSONObject(i);
                if (d == null) continue;
                String type = d.optString("@type", "");
                if (!type.endsWith("RetryInfo")) continue;
                Object raw = d.opt("retryDelay");
                long ms;
                if (raw instanceof Number) {
                    double sec = ((Number) raw).doubleValue();
                    ms = Double.isNaN(sec) || sec < 0 ? -1 : Math.round(sec * 1000.0);
                } else {
                    ms = parseDurationMs(raw == null ? "" : String.valueOf(raw));
                }
                if (ms >= 0) return ms;
            }
        } catch (Exception ignored) { }
        return -1;
    }

    private static long parseDurationMs(String s) {
        if (s == null) return -1;
        Matcher m = RETRY_DELAY_RE.matcher(s.trim());
        if (!m.matches()) return -1;
        try {
            double n = Double.parseDouble(m.group(1));
            if (Double.isNaN(n) || Double.isInfinite(n) || n < 0) return -1;
            return Math.round("ms".equals(m.group(2)) ? n : n * 1000.0);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String clip(String s, int n) {
        if (s == null) return "";
        s = s.trim();
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    private static String str(JSONObject o, String key) {
        if (o == null || !o.has(key) || o.isNull(key)) return "";
        return o.optString(key, "");
    }

    // ---- Gemini generateContent ----
    private static JSONObject deepCopy(JSONObject o) {
        if (o == null) return null;
        try { return new JSONObject(o.toString()); } catch (JSONException e) { return null; }
    }

    private static String attachmentNote(Attachment a) {
        if (a.note != null && !a.note.trim().isEmpty()) return a.note.trim();
        return "This file type (" + (a.mime == null || a.mime.isEmpty() ? "unknown" : a.mime) + ") cannot be sent inline to the model.";
    }

    private static JSONArray geminiPartsForUser(Turn t) throws JSONException {
        JSONArray parts = new JSONArray();
        if (t.text != null && !t.text.isEmpty()) parts.put(new JSONObject().put("text", t.text));
        for (Attachment a : t.attachments) {
            if ("image".equals(a.kind) && a.data != null && !a.data.isEmpty()) {
                JSONObject inline = new JSONObject();
                inline.put("mimeType", a.mime == null || a.mime.isEmpty() ? "image/jpeg" : a.mime);
                inline.put("data", a.data);
                parts.put(new JSONObject().put("inlineData", inline));
            } else if ("video".equals(a.kind) && a.data != null && !a.data.isEmpty()) {
                JSONObject inline = new JSONObject();
                inline.put("mimeType", a.mime == null || a.mime.isEmpty() ? "video/mp4" : a.mime);
                inline.put("data", a.data);
                parts.put(new JSONObject().put("inlineData", inline));
            } else if ("text".equals(a.kind)) {
                parts.put(new JSONObject().put("text", "[Attached file: " + a.name + " (" + a.mime + ")]\n" + (a.text == null ? "" : a.text)));
            } else {
                parts.put(new JSONObject().put("text", "[Attachment \"" + a.name + "\" (" + a.mime + ") was not attached: " + attachmentNote(a) + "]"));
            }
        }
        if (parts.length() == 0) parts.put(new JSONObject().put("text", ""));
        return parts;
    }

    private LlmReply callGemini(Config cfg, List<Turn> history, CancelToken token) throws Exception {
        JSONObject body = new JSONObject();
        String sp = systemPrompt();
        JSONObject sys = new JSONObject();
        sys.put("parts", new JSONArray().put(new JSONObject().put("text", sp)));
        body.put("systemInstruction", sys);
        JSONArray contents = new JSONArray();
        for (int i = 0; i < history.size(); i++) {
            Turn t = history.get(i);
            if ("user".equals(t.role)) {
                JSONObject c = new JSONObject();
                c.put("role", "user");
                c.put("parts", geminiPartsForUser(t));
                contents.put(c);
            } else if ("assistant".equals(t.role)) {
                // Replay the provider's own content verbatim so thoughtSignature / thought parts stay intact.
                if (t.rawContent != null) {
                    JSONObject raw = deepCopy(t.rawContent);
                    raw.put("role", "model");
                    contents.put(raw);
                    continue;
                }
                JSONObject c = new JSONObject();
                c.put("role", "model");
                JSONArray parts = new JSONArray();
                if (t.text != null && !t.text.isEmpty()) parts.put(new JSONObject().put("text", t.text));
                for (Tc call : t.calls) {
                    JSONObject fc = new JSONObject();
                    fc.put("name", call.name);
                    fc.put("args", call.args == null ? new JSONObject() : call.args);
                    parts.put(new JSONObject().put("functionCall", fc));
                }
                if (parts.length() > 0) {
                    c.put("parts", parts);
                    contents.put(c);
                }
            } else if ("tool".equals(t.role)) {
                JSONObject part = new JSONObject();
                JSONObject fr = new JSONObject();
                fr.put("name", t.toolName);
                fr.put("response", t.resultObj != null ? t.resultObj : new JSONObject().put("result", t.resultText));
                part.put("functionResponse", fr);
                JSONObject prev = contents.length() > 0 ? contents.optJSONObject(contents.length() - 1) : null;
                Turn prevTurn = i > 0 ? history.get(i - 1) : null;
                if (prev != null && prevTurn != null && "tool".equals(prevTurn.role)) {
                    prev.getJSONArray("parts").put(part);
                } else {
                    JSONObject c = new JSONObject();
                    c.put("role", "user");
                    c.put("parts", new JSONArray().put(part));
                    contents.put(c);
                }
            }
        }
        body.put("contents", contents);
        body.put("tools", new JSONArray().put(new JSONObject().put("functionDeclarations", geminiTools())));
        String model = cfg.geminiModel.isEmpty() ? "gemini-helium" : cfg.geminiModel;
        if (model.startsWith("models/")) model = model.substring("models/".length());
        String url = geminiBase(cfg) + "/models/" + model + ":generateContent";
        java.util.HashMap<String, String> headers = new java.util.HashMap<>();
        headers.put("x-goog-api-key", cfg.geminiKey);
        JSONObject root = postJson(url, headers, body, token, cfg.geminiKey);
        JSONArray cands = root.optJSONArray("candidates");
        if (cands == null || cands.length() == 0) {
            String why = "";
            JSONObject pf = root.optJSONObject("promptFeedback");
            if (pf != null) why = pf.optString("blockReason", "");
            throw new LlmException("provider", "Gemini returned no reply" + (why.isEmpty() ? "." : " (blocked: " + why + ")"), 0, redact(root.toString(), cfg.geminiKey));
        }
        JSONObject content = cands.optJSONObject(0) != null ? cands.optJSONObject(0).optJSONObject("content") : null;
        JSONArray parts = content != null ? content.optJSONArray("parts") : null;
        LlmReply reply = new LlmReply();
        reply.rawContent = deepCopy(content);
        StringBuilder text = new StringBuilder();
        if (parts != null) {
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.optJSONObject(i);
                if (p == null) continue;
                // Thought summaries (thought: true) stay in rawContent but are not shown as the answer.
                if (p.has("text") && !p.isNull("text") && !p.optBoolean("thought", false)) text.append(p.optString("text", ""));
                JSONObject fc = p.optJSONObject("functionCall");
                if (fc != null) {
                    Tc call = new Tc();
                    call.id = "g" + callSeq.incrementAndGet();
                    call.name = fc.optString("name", "");
                    call.args = fc.optJSONObject("args");
                    if (call.args == null) call.args = new JSONObject();
                    reply.calls.add(call);
                }
            }
        }
        reply.text = text.toString();
        return reply;
    }

    // ---- OpenAI-compatible /chat/completions ----
    private LlmReply callOpenAi(Config cfg, List<Turn> history, CancelToken token) throws Exception {
        JSONArray messages = new JSONArray();
        String sp = systemPrompt();
        messages.put(new JSONObject().put("role", "system").put("content", sp));
        for (Turn t : history) {
            if ("user".equals(t.role)) {
                boolean hasImage = false;
                for (Attachment a : t.attachments) {
                    if ("image".equals(a.kind) && a.data != null && !a.data.isEmpty()) { hasImage = true; break; }
                }
                if (!hasImage) {
                    StringBuilder sb = new StringBuilder(t.text == null ? "" : t.text);
                    for (Attachment a : t.attachments) {
                        if ("text".equals(a.kind)) {
                            sb.append("\n\n[Attached file: ").append(a.name).append(" (").append(a.mime).append(")]\n").append(a.text == null ? "" : a.text);
                        } else if ("video".equals(a.kind)) {
                            sb.append("\n\n[Video attachment: ").append(a.name).append(" (").append(a.mime).append(") — video files are not supported by OpenAI-compatible providers; use Gemini for video.]");
                        } else if (!"image".equals(a.kind)) {
                            sb.append("\n\n[Attachment \"").append(a.name).append("\" (").append(a.mime).append(") was not attached: ").append(attachmentNote(a)).append("]");
                        }
                    }
                    messages.put(new JSONObject().put("role", "user").put("content", sb.toString()));
                } else {
                    JSONArray parts = new JSONArray();
                    StringBuilder sb = new StringBuilder(t.text == null ? "" : t.text);
                    for (Attachment a : t.attachments) {
                        if ("text".equals(a.kind)) {
                            sb.append("\n\n[Attached file: ").append(a.name).append(" (").append(a.mime).append(")]\n").append(a.text == null ? "" : a.text);
                        } else if ("video".equals(a.kind)) {
                            sb.append("\n\n[Video attachment: ").append(a.name).append(" (").append(a.mime).append(") — video files are not supported by OpenAI-compatible providers; use Gemini for video.]");
                        } else if (!"image".equals(a.kind) || a.data == null || a.data.isEmpty()) {
                            sb.append("\n\n[Attachment \"").append(a.name).append("\" (").append(a.mime).append(") was not attached: ").append(attachmentNote(a)).append("]");
                        }
                    }
                    parts.put(new JSONObject().put("type", "text").put("text", sb.toString()));
                    for (Attachment a : t.attachments) {
                        if ("image".equals(a.kind) && a.data != null && !a.data.isEmpty()) {
                            JSONObject url = new JSONObject().put("url", "data:" + (a.mime == null || a.mime.isEmpty() ? "image/jpeg" : a.mime) + ";base64," + a.data);
                            parts.put(new JSONObject().put("type", "image_url").put("image_url", url));
                        }
                    }
                    messages.put(new JSONObject().put("role", "user").put("content", parts));
                }
            } else if ("assistant".equals(t.role)) {
                JSONObject m = new JSONObject();
                m.put("role", "assistant");
                m.put("content", t.text == null ? "" : t.text);
                if (!t.calls.isEmpty()) {
                    JSONArray tcs = new JSONArray();
                    for (Tc call : t.calls) {
                        JSONObject fn = new JSONObject();
                        fn.put("name", call.name);
                        fn.put("arguments", call.args == null ? "{}" : call.args.toString());
                        JSONObject tc = new JSONObject();
                        tc.put("id", call.id);
                        tc.put("type", "function");
                        tc.put("function", fn);
                        tcs.put(tc);
                    }
                    m.put("tool_calls", tcs);
                }
                messages.put(m);
            } else if ("tool".equals(t.role)) {
                // Some compatible servers expect only the tool result content; keep id + name too.
                JSONObject m = new JSONObject();
                m.put("role", "tool");
                m.put("tool_call_id", t.callId);
                m.put("name", t.toolName);
                m.put("content", t.resultText == null ? "" : t.resultText);
                messages.put(m);
            }
        }
        JSONObject body = new JSONObject();
        body.put("model", cfg.openaiModel);
        body.put("messages", messages);
        body.put("tools", openAiTools());
        body.put("tool_choice", "auto");
        body.put("stream", false);
        String base = cfg.openaiBase.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (!base.endsWith("/chat/completions")) base += "/chat/completions";
        java.util.HashMap<String, String> headers = new java.util.HashMap<>();
        if (!cfg.openaiKey.isEmpty()) headers.put("Authorization", "Bearer " + cfg.openaiKey);
        JSONObject root = postJson(base, headers, body, token, cfg.openaiKey);
        JSONArray choices = root.optJSONArray("choices");
        if (choices == null || choices.length() == 0) {
            throw new LlmException("provider", "The provider returned no choices" + (root.has("error") ? ": " + providerMessage(root.toString(), cfg.openaiKey) : "."), 0, redact(root.toString(), cfg.openaiKey));
        }
        JSONObject choice = choices.optJSONObject(0);
        JSONObject msg = choice != null ? choice.optJSONObject("message") : null;
        if (msg == null) throw new LlmException("provider", "The provider returned an empty message.", 0, redact(root.toString(), cfg.openaiKey));
        LlmReply reply = new LlmReply();
        reply.text = str(msg, "content");
        JSONArray calls = msg.optJSONArray("tool_calls");
        if (calls != null) {
            for (int i = 0; i < calls.length(); i++) {
                JSONObject tc = calls.optJSONObject(i);
                if (tc == null) continue;
                JSONObject fn = tc.optJSONObject("function");
                if (fn == null) continue;
                Tc call = new Tc();
                call.id = str(tc, "id");
                if (call.id.isEmpty()) call.id = "o" + callSeq.incrementAndGet();
                call.name = str(fn, "name");
                JSONObject args = new JSONObject();
                Object raw = fn.opt("arguments");
                if (raw instanceof JSONObject) {
                    args = (JSONObject) raw;
                } else if (raw instanceof String && !((String) raw).trim().isEmpty()) {
                    try { args = new JSONObject((String) raw); } catch (JSONException ignored) { args = new JSONObject(); }
                }
                call.args = args;
                reply.calls.add(call);
            }
        }
        return reply;
    }

    // ---- tool schemas ----
    private static JSONObject prop(String type, String desc, JSONArray en) throws JSONException {
        JSONObject p = new JSONObject();
        p.put("type", type);
        p.put("description", desc);
        if (en != null) p.put("enum", en);
        return p;
    }

    private static JSONObject schema(boolean gemini, String[][] ps, JSONArray req) throws JSONException {
        JSONObject props = new JSONObject();
        for (String[] p : ps) {
            JSONArray en = null;
            if (p.length > 2 && p[2] != null) {
                en = new JSONArray();
                for (String v : p[2].split("\\|")) en.put(v);
            }
            props.put(p[0], prop(gemini ? p[1].toUpperCase() : p[1], p[3], en));
        }
        JSONObject s = new JSONObject();
        s.put("type", gemini ? "OBJECT" : "object");
        s.put("properties", props);
        if (req != null && req.length() > 0) s.put("required", req);
        return s;
    }

    private static JSONArray geminiTools() throws JSONException {
        JSONArray a = new JSONArray();
        JSONArray req;
        a.put(geminiFn("spec", "Read a SPECIALIZED Bob language reference topic (anim, drop, materials, geometry, textures, rig, sculta, cli, all). The core `bob spec` reference is already in the system prompt: do NOT call spec for basic syntax.",
                schema(true, new String[][]{{"topic", "string", null, "Specialized spec topic"}}, null)));
        req = new JSONArray().put("script");
        a.put(geminiFn("eval", "Build and check a Bob script. Updates the Editor buffer and refreshes the 3D view automatically. Optionally pass name to rename the model/project.",
                schema(true, new String[][]{{"script", "string", null, "Complete Bob script"}, {"name", "string", null, "Optional model/project name (used for exports)"}}, req)));
        a.put(geminiFn("set_model_name", "Set the app's model/project name. It is used for the offline viewer badge and export file names.",
                schema(true, new String[][]{{"name", "string", null, "New model/project name"}}, new JSONArray().put("name"))));
        a.put(geminiFn("inspect", "Run mesh diagnostics (watertight, stray pieces, warnings) on the current model.",
                schema(true, new String[][]{}, null)));
        a.put(geminiFn("render", "Path-trace a preview of the current script. Shows the image inline in chat and in the 3D Render pane.",
                schema(true, new String[][]{{"format", "string", "png|gif", "Image format"}, {"size", "string", null, "WxH, default 720x520"},
                        {"spp", "integer", null, "Samples per pixel, default 16"}, {"frames", "integer", null, "Frames for gif"}, {"fps", "integer", null, "FPS for gif"},
                        {"fast", "boolean", null, "Draw without ray tracing"}}, null)));
        req = new JSONArray().put("format");
        a.put(geminiFn("export", "Export the current script to Downloads/Bob3D and return an inline Share action.",
                schema(true, new String[][]{{"format", "string", "glb|stl|obj|3mf|png|gif|mp4|y4m", "File format"}, {"name", "string", null, "Filename without extension"},
                        {"size", "string", null, "WxH for images/video"}, {"spp", "integer", null, "Samples per pixel"}, {"frames", "integer", null, "Frames for video"},
                        {"fps", "integer", null, "FPS for video"}, {"fast", "boolean", null, "Fast draw"}}, req)));
        return a;
    }

    private static JSONObject geminiFn(String name, String desc, JSONObject params) throws JSONException {
        JSONObject f = new JSONObject();
        f.put("name", name);
        f.put("description", desc);
        f.put("parameters", params);
        return f;
    }

    private static JSONArray openAiTools() throws JSONException {
        JSONArray a = new JSONArray();
        JSONArray req;
        a.put(openAiFn("spec", "Read a SPECIALIZED Bob language reference topic (anim, drop, materials, geometry, textures, rig, sculta, cli, all). The core `bob spec` reference is already in the system prompt: do NOT call spec for basic syntax.",
                schema(false, new String[][]{{"topic", "string", null, "Specialized spec topic"}}, null)));
        req = new JSONArray().put("script");
        a.put(openAiFn("eval", "Build and check a Bob script. Updates the Editor buffer and refreshes the 3D view automatically. Optionally pass name to rename the model/project.",
                schema(false, new String[][]{{"script", "string", null, "Complete Bob script"}, {"name", "string", null, "Optional model/project name (used for exports)"}}, req)));
        a.put(openAiFn("set_model_name", "Set the app's model/project name. It is used for the offline viewer badge and export file names.",
                schema(false, new String[][]{{"name", "string", null, "New model/project name"}}, new JSONArray().put("name"))));
        a.put(openAiFn("inspect", "Run mesh diagnostics (watertight, stray pieces, warnings) on the current model.",
                schema(false, new String[][]{}, null)));
        a.put(openAiFn("render", "Path-trace a preview of the current script. Shows the image inline in chat and in the 3D Render pane.",
                schema(false, new String[][]{{"format", "string", "png|gif", "Image format"}, {"size", "string", null, "WxH, default 720x520"},
                        {"spp", "integer", null, "Samples per pixel, default 16"}, {"frames", "integer", null, "Frames for gif"}, {"fps", "integer", null, "FPS for gif"},
                        {"fast", "boolean", null, "Draw without ray tracing"}}, null)));
        req = new JSONArray().put("format");
        a.put(openAiFn("export", "Export the current script to Downloads/Bob3D and return an inline Share action.",
                schema(false, new String[][]{{"format", "string", "glb|stl|obj|3mf|png|gif|mp4|y4m", "File format"}, {"name", "string", null, "Filename without extension"},
                        {"size", "string", null, "WxH for images/video"}, {"spp", "integer", null, "Samples per pixel"}, {"frames", "integer", null, "Frames for video"},
                        {"fps", "integer", null, "FPS for video"}, {"fast", "boolean", null, "Fast draw"}}, req)));
        return a;
    }

    private static JSONObject openAiFn(String name, String desc, JSONObject params) throws JSONException {
        JSONObject fn = new JSONObject();
        fn.put("name", name);
        fn.put("description", desc);
        fn.put("parameters", params);
        return new JSONObject().put("type", "function").put("function", fn);
    }

    // ---- engine execution ----
    private static final class RunResult {
        int code;
        String stdout = "";
        String stderr = "";
        boolean cancelled;
    }

    private interface LineCb {
        void line(String s);
    }

    private RunResult runEngine(List<String> args, String stdin, long timeoutMs, CancelToken token, LineCb cb) throws Exception {
        if (token.cancelled) throw new Cancelled();
        RunResult r = new RunResult();
        ProcessBuilder pb = new ProcessBuilder();
        pb.command(args);
        pb.directory(host.workDir());
        Map<String, String> env = pb.environment();
        env.put("HOME", host.filesDir().getPath());
        env.put("TMPDIR", host.cacheDir().getPath());
        env.put("BOB_WORK_DIR", host.workDir().getPath());
        pb.redirectErrorStream(false);
        Process p = pb.start();
        token.proc = p;
        try {
            if (stdin != null) {
                try (OutputStream os = p.getOutputStream()) {
                    os.write(stdin.getBytes(StandardCharsets.UTF_8));
                } catch (IOException ignored) { }
            } else {
                try { p.getOutputStream().close(); } catch (IOException ignored) { }
            }
            final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            final StringBuilder errBuf = new StringBuilder();
            Thread outT = new Thread(() -> {
                try (InputStream in = p.getInputStream()) {
                    byte[] buf = new byte[8192];
                    for (int n; (n = in.read(buf)) > 0; ) outBuf.write(buf, 0, n);
                } catch (IOException ignored) { }
            }, "bob-chat-stdout");
            Thread errT = new Thread(() -> {
                try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                    for (String line; (line = br.readLine()) != null; ) {
                        errBuf.append(line).append('\n');
                        if (cb != null && !line.trim().isEmpty()) cb.line(line.trim());
                    }
                } catch (IOException ignored) { }
            }, "bob-chat-stderr");
            outT.start(); errT.start();
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                if (token.cancelled) {
                    try { p.destroyForcibly(); } catch (Exception ignored) { }
                    r.cancelled = true;
                    break;
                }
                try {
                    if (p.waitFor(80, java.util.concurrent.TimeUnit.MILLISECONDS)) break;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    try { p.destroyForcibly(); } catch (Exception ignored) { }
                    r.cancelled = true;
                    break;
                }
                if (System.currentTimeMillis() > deadline) {
                    try { p.destroyForcibly(); } catch (Exception ignored) { }
                    r.stderr = "the engine timed out";
                    break;
                }
            }
            try { outT.join(2000); } catch (InterruptedException ignored) { }
            try { errT.join(2000); } catch (InterruptedException ignored) { }
            r.stdout = outBuf.toString("UTF-8");
            r.stderr = r.stderr.isEmpty() ? errBuf.toString() : r.stderr;
            if (!r.cancelled) {
                try { r.code = p.exitValue(); } catch (IllegalThreadStateException e) { r.code = -1; }
            }
            return r;
        } finally {
            token.proc = null;
            try { p.destroy(); } catch (Exception ignored) { }
        }
    }

    private List<String> engineArgs(String... rest) {
        List<String> a = new ArrayList<>();
        a.add(host.nativeBinary().getPath());
        for (String s : rest) a.add(s);
        return a;
    }

    private static String optStr(JSONObject o, String key, String def) {
        if (o == null || !o.has(key) || o.isNull(key)) return def;
        String s = o.optString(key, def);
        return s == null || s.trim().isEmpty() ? def : s.trim();
    }

    private static int optInt(JSONObject o, String key, int def, int min, int max) {
        if (o == null || !o.has(key) || o.isNull(key)) return def;
        Object v = o.opt(key);
        int n = def;
        if (v instanceof Number) n = ((Number) v).intValue();
        else {
            try { n = Integer.parseInt(String.valueOf(v).trim()); } catch (Exception ignored) { }
        }
        return Math.max(min, Math.min(max, n));
    }

    private static boolean optBool(JSONObject o, String key, boolean def) {
        if (o == null || !o.has(key) || o.isNull(key)) return def;
        Object v = o.opt(key);
        if (v instanceof Boolean) return (Boolean) v;
        return "true".equalsIgnoreCase(String.valueOf(v));
    }

    private static String cleanSize(String s, String def) {
        if (s != null && s.matches("\\d{1,5}x\\d{1,5}")) return s;
        return def;
    }

    private static String fmtBytes(long n) {
        if (n < 1024) return n + " B";
        if (n < 1048576) return String.format(java.util.Locale.US, "%.1f KB", n / 1024.0);
        return String.format(java.util.Locale.US, "%.2f MB", n / 1048576.0);
    }

    private static final class ToolResult {
        boolean ok;
        String summary = "";
        String detail = "";
        String llmText = "{}";
        JSONObject llmObj;
        JSONObject extra;
    }

    private void addPictureArgs(List<String> args, JSONObject a, String outPath, boolean forceOneFrame) {
        String size = cleanSize(optStr(a, "size", null), "720x520");
        int spp = optInt(a, "spp", 16, 1, 4096);
        args.add("--render"); args.add(outPath);
        args.add("--size"); args.add(size);
        args.add("--spp"); args.add(String.valueOf(spp));
        int frames = optInt(a, "frames", 12, 1, 10000);
        int fps = optInt(a, "fps", 12, 1, 1000);
        if (forceOneFrame) {
            args.add("--frames"); args.add("1");
        } else {
            args.add("--frames"); args.add(String.valueOf(frames));
            args.add("--fps"); args.add(String.valueOf(fps));
        }
        if (optBool(a, "fast", false)) args.add("--fast");
        args.add("-");
    }

    private ToolResult executeTool(String jobId, Tc call, CancelToken token) throws Exception {
        ToolResult tr = new ToolResult();
        JSONObject a = call.args == null ? new JSONObject() : call.args;
        String name = call.name == null ? "" : call.name;
        File cache = host.cacheDir();
        try {
            if ("spec".equals(name)) {
                String topic = optStr(a, "topic", "");
                List<String> args = engineArgs("spec");
                if (!topic.isEmpty()) args.add(topic);
                RunResult r = runEngine(args, null, 30_000, token, null);
                if (r.cancelled || token.cancelled) throw new Cancelled();
                String out = r.stdout.trim();
                boolean ok = r.code == 0 && !out.isEmpty();
                tr.ok = ok;
                tr.summary = "spec · " + (topic.isEmpty() ? "reference" : topic) + " · " + out.length() + " chars";
                tr.detail = out.isEmpty() ? r.stderr.trim() : out;
                JSONObject llm = new JSONObject();
                llm.put("ok", ok);
                if (ok) llm.put("spec", clipForLlm(out, 24000));
                else llm.put("error", clip(r.stderr.isEmpty() ? "spec failed" : r.stderr, 400));
                tr.llmObj = llm;
                tr.llmText = llm.toString();
                return tr;
            }
            if ("set_model_name".equals(name)) {
                String wanted = optStr(a, "name", "");
                if (wanted.isEmpty()) return toolError("set_model_name", "name is required", "Provide a model name in the name argument.");
                String clean = sanitizeModelName(wanted);
                if (clean.isEmpty()) return toolError("set_model_name", "invalid name", "Use letters, digits, spaces, - or _ for the model name.");
                setModelName(clean);
                emitModelName(jobId);
                tr.ok = true;
                tr.summary = "set_model_name · " + clean;
                tr.detail = "model name set to " + clean;
                JSONObject llm = new JSONObject();
                llm.put("ok", true);
                llm.put("name", clean);
                tr.llmObj = llm;
                tr.llmText = llm.toString();
                JSONObject extra = new JSONObject();
                extra.put("modelName", clean);
                tr.extra = extra;
                return tr;
            }
            if ("eval".equals(name)) {
                String script = optStr(a, "script", "");
                if (script.isEmpty()) return toolError("eval", "script is required", "Provide a complete Bob script in the script argument.");
                currentScript = script;
                storage.savePipe(script);
                String wantedName = optStr(a, "name", "");
                String cleanName = wantedName.isEmpty() ? "" : sanitizeModelName(wantedName);
                if (!cleanName.isEmpty()) {
                    setModelName(cleanName);
                    emitModelName(jobId);
                }
                File tmp = new File(cache, "chat-eval-" + callSeq.incrementAndGet() + ".glb");
                try {
                    List<String> args = engineArgs("eval", "--json", "--scene", "--out", tmp.getPath(), "-");
                    RunResult r = runEngine(args, script, 120_000, token, null);
                    if (r.cancelled || token.cancelled) throw new Cancelled();
                    String out = r.stdout.trim();
                    JSONObject rep = null;
                    try { rep = new JSONObject(out); } catch (JSONException ignored) { }
                    JSONObject llm = new JSONObject();
                    boolean ok = r.code == 0 && rep != null && rep.optBoolean("ok", false);
                    JSONObject extra = new JSONObject();
                    String parsedError = "";
                    if (rep != null && rep.has("error") && !rep.isNull("error")) parsedError = rep.optString("error", "");
                    if (parsedError.isEmpty() && !ok) parsedError = clip(r.stderr.trim().isEmpty() ? out : r.stderr.trim(), 500);
                    if (ok) {
                        JSONObject parts = rep.optJSONObject("parts");
                        JSONObject sumParts = new JSONObject();
                        int count = 0, faces = 0;
                        boolean wt = true;
                        if (parts != null) {
                            java.util.Iterator<String> it = parts.keys();
                            while (it.hasNext()) {
                                String k = it.next();
                                JSONObject p = parts.optJSONObject(k);
                                if (p == null) continue;
                                count++;
                                int f = p.optInt("faces", 0);
                                boolean w = p.optBoolean("watertight", true);
                                faces += f;
                                if (!w) wt = false;
                                if (count <= 120) {
                                    JSONObject sp = new JSONObject();
                                    sp.put("faces", f);
                                    sp.put("watertight", w);
                                    sumParts.put(k, sp);
                                }
                            }
                        }
                        JSONArray warns = rep.optJSONArray("warnings");
                        int warnCount = warns != null ? warns.length() : 0;
                        tr.ok = true;
                        tr.summary = "eval · F=" + faces + " WT=" + (wt ? "ok" : "NO") + (warnCount > 0 ? " · " + warnCount + " warn" : "");
                        StringBuilder warnLines = new StringBuilder();
                        if (warns != null) {
                            for (int wi = 0; wi < warns.length(); wi++) {
                                String wtxt = warns.optString(wi, "");
                                if (!wtxt.trim().isEmpty()) warnLines.append("warning: ").append(wtxt.trim()).append("\n");
                            }
                        }
                        tr.detail = "script:\n" + script + "\n\n" + (warnLines.length() > 0 ? warnLines.toString() + "\n" : "") + "result:\n" + prettyJson(rep);
                        llm.put("ok", true);
                        llm.put("parts_count", count);
                        llm.put("total_faces", faces);
                        llm.put("all_watertight", wt);
                        llm.put("parts", sumParts);
                        if (rep.has("warnings")) llm.put("warnings", rep.opt("warnings"));
                        if (rep.has("log")) llm.put("log", rep.opt("log"));
                        extra.put("script", script);
                        extra.put("warnings", warnCount);
                        if (!cleanName.isEmpty()) extra.put("modelName", cleanName);
                    } else {
                        JSONArray warns = rep != null ? rep.optJSONArray("warnings") : null;
                        int warnCount = warns != null ? warns.length() : 0;
                        tr.ok = false;
                        tr.summary = "eval · error";
                        tr.detail = "script:\n" + script + "\n\nerror:\n" + parsedError;
                        llm.put("ok", false);
                        llm.put("error", parsedError);
                        extra.put("script", script);
                        extra.put("warnings", warnCount);
                        if (!cleanName.isEmpty()) extra.put("modelName", cleanName);
                    }
                    llm.put("note", "The script is now in the Editor and the 3D view is refreshing.");
                    tr.llmObj = llm;
                    tr.llmText = llm.toString();
                    tr.extra = extra;
                    return tr;
                } finally {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
            if ("inspect".equals(name)) {
                if (currentScript == null || currentScript.trim().isEmpty()) return toolError("inspect", "no script", "There is no script to inspect yet. Use eval first.");
                File tmp = new File(cache, "chat-inspect-" + callSeq.incrementAndGet() + ".glb");
                try {
                    RunResult build = runEngine(engineArgs("eval", "--json", "--scene", "--out", tmp.getPath(), "-"), currentScript, 120_000, token, null);
                    if (build.cancelled || token.cancelled) throw new Cancelled();
                    JSONObject rep = null;
                    try { rep = new JSONObject(build.stdout.trim()); } catch (JSONException ignored) { }
                    if (build.code != 0 || rep == null || !rep.optBoolean("ok", false)) {
                        String e = rep != null && rep.has("error") ? rep.optString("error", "") : clip(build.stderr, 500);
                        return toolError("inspect", "build failed", e);
                    }
                    RunResult r = runEngine(engineArgs("inspect", tmp.getPath()), null, 60_000, token, null);
                    if (r.cancelled || token.cancelled) throw new Cancelled();
                    String out = r.stdout.trim();
                    boolean ok = r.code == 0 && !out.isEmpty();
                    int count = 0, warnCount = 0;
                    for (String line : out.split("\n")) {
                        String lt = line.trim();
                        if (lt.startsWith("- ")) count++;
                        String ll = lt.toLowerCase(java.util.Locale.ROOT);
                        if (ll.startsWith("warning") || ll.startsWith("warn") || ll.contains(" warning")) warnCount++;
                    }
                    tr.ok = ok;
                    tr.summary = (ok ? "inspect · " + count + " part" + (count == 1 ? "" : "s") + " checked" : "inspect · error") + (warnCount > 0 ? " · " + warnCount + " warn" : "");
                    tr.detail = out.isEmpty() ? r.stderr.trim() : out;
                    JSONObject iextra = new JSONObject();
                    iextra.put("warnings", warnCount);
                    tr.extra = iextra;
                    JSONObject llm = new JSONObject();
                    llm.put("ok", ok);
                    if (ok) llm.put("report", clipForLlm(out, 12000));
                    else llm.put("error", clip(r.stderr.isEmpty() ? "inspect failed" : r.stderr, 400));
                    tr.llmObj = llm;
                    tr.llmText = llm.toString();
                    return tr;
                } finally {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
            if ("render".equals(name) || "export".equals(name)) {
                if (currentScript == null || currentScript.trim().isEmpty()) return toolError(name, "no script", "There is no script yet. Use eval first.");
                if ("render".equals(name)) return doRender(call, a, cache, token);
                return doExport(jobId, call, a, cache, token);
            }
            return toolError(name.isEmpty() ? "unknown" : name, "unknown tool", "Unknown tool '" + name + "'. Available tools: spec, eval, inspect, render, export.");
        } catch (Cancelled c) {
            throw c;
        } catch (Exception e) {
            if (token.cancelled) throw new Cancelled();
            return toolError(name, clip(safeMsg(e), 120), safeMsg(e));
        }
    }

    private ToolResult toolError(String name, String summary, String detail) throws JSONException {
        ToolResult tr = new ToolResult();
        tr.ok = false;
        tr.summary = (name.isEmpty() ? "tool" : name) + " · " + summary;
        tr.detail = detail == null ? "" : detail;
        JSONObject llm = new JSONObject();
        llm.put("ok", false);
        llm.put("error", tr.detail);
        tr.llmObj = llm;
        tr.llmText = llm.toString();
        return tr;
    }

    private static String clipForLlm(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n) + "\n… (truncated)";
    }

    private static String prettyJson(JSONObject o) {
        try { return o.toString(2); } catch (JSONException e) { return o.toString(); }
    }

    /** Order-independent JSON serialization used for tool-call deduplication within a turn. */
    private static String canonicalJson(Object v) {
        if (v == null || v == JSONObject.NULL) return "null";
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            java.util.TreeSet<String> keys = new java.util.TreeSet<>();
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) keys.add(it.next());
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (String k : keys) {
                if (!first) sb.append(',');
                first = false;
                sb.append(JSONObject.quote(k)).append(':').append(canonicalJson(o.opt(k)));
            }
            return sb.append('}').toString();
        }
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < a.length(); i++) {
                if (i > 0) sb.append(',');
                sb.append(canonicalJson(a.opt(i)));
            }
            return sb.append(']').toString();
        }
        if (v instanceof String) return JSONObject.quote((String) v);
        if (v instanceof Number || v instanceof Boolean) return v.toString();
        return JSONObject.quote(v.toString());
    }

    private ToolResult doRender(Tc call, JSONObject a, File cache, CancelToken token) throws Exception {
        String fmt = optStr(a, "format", "png").toLowerCase();
        if (!"png".equals(fmt) && !"gif".equals(fmt)) fmt = "png";
        String size = cleanSize(optStr(a, "size", null), "720x520");
        String[] wh = size.split("x");
        File tmp = new File(cache, "chat-render-" + callSeq.incrementAndGet() + "." + fmt);
        long t0 = System.currentTimeMillis();
        try {
            List<String> args = engineArgs("eval");
            addPictureArgs(args, a, tmp.getPath(), "png".equals(fmt));
            RunResult r = runEngine(args, currentScript, 300_000, token, null);
            if (r.cancelled || token.cancelled) throw new Cancelled();
            if (r.code != 0 || !tmp.isFile() || tmp.length() == 0) {
                String err = clip(r.stderr.trim().isEmpty() ? r.stdout.trim() : r.stderr.trim(), 600);
                return toolError("render", "error", err);
            }
            long ms = System.currentTimeMillis() - t0;
            byte[] bytes = readFile(tmp);
            String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
            String mime = "png".equals(fmt) ? "image/png" : "image/gif";
            String dataUrl = "data:" + mime + ";base64," + b64;
            ToolResult tr = new ToolResult();
            tr.ok = true;
            tr.summary = "render · " + size.replace("x", "×") + " · " + String.format(java.util.Locale.US, "%.1fs", ms / 1000.0);
            tr.detail = "format: " + fmt + "\nfile: " + tmp.getName() + " (" + fmtBytes(bytes.length) + ")\nsize: " + size + "\n"
                    + "elapsed_ms: " + ms + "\nspp: " + optInt(a, "spp", 16, 1, 4096) + "\nfast: " + optBool(a, "fast", false);
            JSONObject llm = new JSONObject();
            llm.put("ok", true);
            llm.put("format", fmt);
            llm.put("width", Integer.parseInt(wh[0]));
            llm.put("height", Integer.parseInt(wh[1]));
            llm.put("ms", ms);
            llm.put("note", "Preview shown inline in chat and in the 3D Render pane.");
            tr.llmObj = llm;
            tr.llmText = llm.toString();
            JSONObject extra = new JSONObject();
            extra.put("image", dataUrl);
            extra.put("imageFormat", fmt);
            tr.extra = extra;
            return tr;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static String[] mimeFor(String ext) {
        if ("glb".equals(ext)) return new String[]{"model/gltf-binary", "bob-model.glb"};
        if ("stl".equals(ext)) return new String[]{"model/stl", "bob-model.stl"};
        if ("obj".equals(ext)) return new String[]{"model/obj", "bob-model.obj"};
        if ("3mf".equals(ext)) return new String[]{"model/3mf", "bob-model.3mf"};
        if ("png".equals(ext)) return new String[]{"image/png", "bob-render.png"};
        if ("gif".equals(ext)) return new String[]{"image/gif", "bob-clip.gif"};
        if ("mp4".equals(ext)) return new String[]{"video/mp4", "bob-clip.mp4"};
        return new String[]{"video/x-y4m", "bob-clip.y4m"};
    }

    private static byte[] readFile(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            return b.toByteArray();
        }
    }

    private ToolResult doExport(String jobId, Tc call, JSONObject a, File cache, CancelToken token) throws Exception {
        String fmt = optStr(a, "format", "").toLowerCase();
        if (!java.util.Arrays.asList("glb", "stl", "obj", "3mf", "png", "gif", "mp4", "y4m").contains(fmt)) {
            return toolError("export", "bad format", "format must be one of glb, stl, obj, 3mf, png, gif, mp4, y4m");
        }
        String[] mf = mimeFor(fmt);
        String mime = mf[0], defaultName = mf[1];
        String base = sanitizeModelName(optStr(a, "name", ""));
        if (base.length() > 80) base = base.substring(0, 80).trim();
        if (base.isEmpty()) {
            String m = sanitizeModelName(modelName);
            base = m.isEmpty() ? defaultName.substring(0, defaultName.lastIndexOf('.')) : m;
        }
        String finalName = base + "." + fmt;
        boolean isPic = "png".equals(fmt) || "gif".equals(fmt) || "mp4".equals(fmt) || "y4m".equals(fmt);
        String engExt = "mp4".equals(fmt) ? "y4m" : fmt;
        int seq = callSeq.incrementAndGet();
        File tmp = new File(cache, "chat-export-" + seq + "." + engExt);
        File encoded = "mp4".equals(fmt) ? new File(cache, "chat-export-" + seq + ".mp4") : tmp;
        long t0 = System.currentTimeMillis();
        try {
            List<String> args = engineArgs("eval");
            if (isPic) {
                addPictureArgs(args, a, tmp.getPath(), "png".equals(fmt));
            } else {
                args.add("--json"); args.add("--out"); args.add(tmp.getPath()); args.add("-");
            }
            RunResult r = runEngine(args, currentScript, 900_000, token, null);
            if (r.cancelled || token.cancelled) throw new Cancelled();
            if (r.code != 0 || !tmp.isFile() || tmp.length() == 0) {
                String err = clip(r.stderr.trim().isEmpty() ? r.stdout.trim() : r.stderr.trim(), 600);
                return toolError("export", "failed", err.isEmpty() ? "Bob wrote no file." : err);
            }
            if ("mp4".equals(fmt)) {
                // Phase 2: hardened MediaCodec/MediaMuxer transcode with progress + cancel.
                final int callIdSeq = seq;
                MainActivity.transcodeY4mToMp4(tmp, encoded, (done, total) -> {
                    try {
                        JSONObject p = new JSONObject();
                        p.put("type", "tool_progress");
                        p.put("callId", call.id);
                        p.put("summary", "export · encoding MP4… " + done + "/" + total);
                        p.put("pct", total > 0 ? (int) Math.round(100.0 * done / total) : 0);
                        emit(jobId, p);
                    } catch (Exception ignored) { }
                }, () -> token.cancelled);
                if (token.cancelled) throw new Cancelled();
            }
            JSONObject saved = host.saveExport(finalName, mime, false, encoded);
            if (!saved.optBoolean("ok", false)) {
                return toolError("export", "save failed", saved.optString("error", "Could not save to Downloads/Bob3D"));
            }
            String actual = saved.optString("name", finalName);
            String where = saved.optString("where", "Downloads/Bob3D/" + actual);
            long size = saved.optLong("size", encoded.length());
            long ms = System.currentTimeMillis() - t0;
            ToolResult tr = new ToolResult();
            tr.ok = true;
            tr.summary = "export · " + fmt.toUpperCase() + " · " + fmtBytes(size) + " · " + actual;
            tr.detail = "saved: " + where + "\nformat: " + fmt + "\nmime: " + mime + "\nsize: " + size + " bytes\nelapsed_ms: " + ms;
            JSONObject llm = new JSONObject();
            llm.put("ok", true);
            llm.put("format", fmt);
            llm.put("saved_path", where);
            llm.put("bytes", size);
            llm.put("elapsed_ms", ms);
            tr.llmObj = llm;
            tr.llmText = llm.toString();
            JSONObject extra = new JSONObject();
            JSONObject exp = new JSONObject();
            exp.put("name", actual);
            exp.put("size", size);
            exp.put("mime", mime);
            exp.put("format", fmt);
            exp.put("where", where);
            extra.put("export", exp);
            tr.extra = extra;
            return tr;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            if (encoded != tmp) {
                //noinspection ResultOfMethodCallIgnored
                encoded.delete();
            }
        }
    }
}
