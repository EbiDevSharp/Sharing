package com.ammar.sharing.common;

import android.content.Context;
import android.content.SharedPreferences;

import com.ammar.sharing.common.utils.Utils;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Persistent local history of completed file sends and receives (max 200 entries). */
public final class TransferHistoryStore {
    private static final String PREF_NAME = "TransferHistoryPref";
    private static final String KEY_ITEMS = "items_json";
    private static final int MAX_ITEMS = 200;

    public static final class Entry {
        public final String id;
        public final String fileName;
        public final String filePath;
        public final long size;
        public final String peerName;
        public final boolean isUpload; // true = received from remote, false = sent to remote
        public final long timestamp;

        public Entry(String id, String fileName, String filePath, long size, String peerName, boolean isUpload, long timestamp) {
            this.id = id;
            this.fileName = fileName;
            this.filePath = filePath;
            this.size = size;
            this.peerName = peerName;
            this.isUpload = isUpload;
            this.timestamp = timestamp;
        }
    }

    private TransferHistoryStore() {}

    private static SharedPreferences prefs() {
        Context ctx = Utils.getAppCtx();
        return ctx == null ? null : ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public static synchronized void record(String fileName, String filePath, long size, String peerName, boolean isUpload) {
        SharedPreferences p = prefs();
        if (p == null) return;
        try {
            JSONArray arr = new JSONArray(p.getString(KEY_ITEMS, "[]"));
            JSONObject obj = new JSONObject();
            obj.put("id", java.util.UUID.randomUUID().toString());
            obj.put("fileName", fileName == null ? "" : fileName);
            obj.put("filePath", filePath == null ? "" : filePath);
            obj.put("size", Math.max(0, size));
            obj.put("peerName", peerName == null ? "" : peerName);
            obj.put("isUpload", isUpload);
            obj.put("timestamp", System.currentTimeMillis());

            JSONArray next = new JSONArray();
            next.put(obj);
            for (int i = 0; i < arr.length() && next.length() < MAX_ITEMS; i++) {
                next.put(arr.get(i));
            }
            p.edit().putString(KEY_ITEMS, next.toString()).apply();
        } catch (JSONException ignored) {}
    }

    public static synchronized List<Entry> getAll() {
        List<Entry> result = new ArrayList<>();
        SharedPreferences p = prefs();
        if (p == null) return result;
        try {
            JSONArray arr = new JSONArray(p.getString(KEY_ITEMS, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                result.add(new Entry(
                        o.optString("id"),
                        o.optString("fileName"),
                        o.optString("filePath"),
                        o.optLong("size", 0),
                        o.optString("peerName"),
                        o.optBoolean("isUpload", false),
                        o.optLong("timestamp", 0)
                ));
            }
        } catch (JSONException ignored) {}
        return result;
    }

    public static synchronized void remove(String id) {
        SharedPreferences p = prefs();
        if (p == null || id == null) return;
        try {
            JSONArray arr = new JSONArray(p.getString(KEY_ITEMS, "[]"));
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (!id.equals(o.optString("id"))) next.put(o);
            }
            p.edit().putString(KEY_ITEMS, next.toString()).apply();
        } catch (JSONException ignored) {}
    }

    public static synchronized void clear() {
        SharedPreferences p = prefs();
        if (p != null) p.edit().putString(KEY_ITEMS, "[]").apply();
    }
}
