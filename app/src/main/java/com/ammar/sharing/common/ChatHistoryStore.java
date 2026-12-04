package com.ammar.sharing.common;

import android.content.Context;
import android.content.SharedPreferences;

import com.ammar.sharing.common.utils.Utils;
import com.ammar.sharing.models.Message;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Persistent local store for WebSocket chat messages (max 300 entries). */
public final class ChatHistoryStore {
    private static final String PREF_NAME = "ChatHistoryPref";
    private static final String KEY_MESSAGES = "messages_json";
    private static final int MAX_MESSAGES = 300;

    private ChatHistoryStore() {}

    private static SharedPreferences prefs() {
        Context ctx = Utils.getAppCtx();
        return ctx == null ? null : ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public static synchronized void saveAll(List<Message> messages) {
        SharedPreferences p = prefs();
        if (p == null) return;
        JSONArray arr = new JSONArray();
        int start = Math.max(0, messages.size() - MAX_MESSAGES);
        for (int i = start; i < messages.size(); i++) {
            JSONObject o = messages.get(i).toJSON();
            if (o != null) arr.put(o);
        }
        p.edit().putString(KEY_MESSAGES, arr.toString()).apply();
    }

    public static synchronized List<Message> loadAll() {
        List<Message> out = new ArrayList<>();
        SharedPreferences p = prefs();
        if (p == null) return out;
        try {
            JSONArray arr = new JSONArray(p.getString(KEY_MESSAGES, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                Message m = Message.fromStoredJSON(arr.getJSONObject(i));
                if (m != null) out.add(m);
            }
        } catch (JSONException ignored) {}
        return out;
    }

    public static synchronized void clear() {
        SharedPreferences p = prefs();
        if (p != null) p.edit().putString(KEY_MESSAGES, "[]").apply();
    }
}
