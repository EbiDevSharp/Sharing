package com.ammar.sharing.models;

import androidx.annotation.Nullable;

import com.ammar.sharing.common.utils.Utils;
import com.ammar.sharing.services.ServerService;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;
import java.util.UUID;

public class Message {
    private final String id;
    private final String text;
    private String authorName;
    private final int authorId;
    private final boolean isRemote;
    private final String ipAddress;
    private final long timestamp;
    @Nullable private final String replyToAuthor;
    @Nullable private final String replyToContent;

    public Message(String text, User user) {
        this(UUID.randomUUID().toString(), text, user.getName(), user.getId(), true, user.getIp(), System.currentTimeMillis(), null, null);
    }

    public Message(String text, User user, @Nullable String replyToAuthor, @Nullable String replyToContent) {
        this(UUID.randomUUID().toString(), text, user.getName(), user.getId(), true, user.getIp(), System.currentTimeMillis(), replyToAuthor, replyToContent);
    }

    public Message(String text) {
        this(UUID.randomUUID().toString(), text, User.getHostProfileName(), -1, false, ServerService.getIpAddress(), System.currentTimeMillis(), null, null);
    }

    public Message(String text, @Nullable String replyToAuthor, @Nullable String replyToContent) {
        this(UUID.randomUUID().toString(), text, User.getHostProfileName(), -1, false, ServerService.getIpAddress(), System.currentTimeMillis(), replyToAuthor, replyToContent);
    }

    public Message(String id, String text, String authorName, int authorId, boolean isRemote,
                   String ipAddress, long timestamp, @Nullable String replyToAuthor, @Nullable String replyToContent) {
        this.id = (id == null || id.isEmpty()) ? UUID.randomUUID().toString() : id;
        this.text = text == null ? "" : text;
        this.authorName = (authorName == null || authorName.isEmpty()) ? "User" : authorName;
        this.authorId = authorId;
        this.isRemote = isRemote;
        this.ipAddress = ipAddress == null ? "" : ipAddress;
        this.timestamp = timestamp > 0 ? timestamp : System.currentTimeMillis();
        this.replyToAuthor = replyToAuthor;
        this.replyToContent = replyToContent;
    }

    public String getId() { return id; }
    public String getContent() { return text; }
    public String getAuthorName() { return authorName; }
    public String getIp() { return ipAddress; }
    public boolean isRemote() { return isRemote; }
    public long getTimestamp() { return timestamp; }
    @Nullable public String getReplyToAuthor() { return replyToAuthor; }
    @Nullable public String getReplyToContent() { return replyToContent; }
    public void setAuthorName(String name) { this.authorName = name; }
    public int getAuthorID() { return authorId; }

    public static Message fromJSON(String json, User user) {
        try {
            JSONObject messageJSON = new JSONObject(json);
            if ("message".equals(messageJSON.optString("type"))) {
                String content = messageJSON.optString("content", "");
                if (content.trim().isEmpty()) return null;
                String author = messageJSON.optString("author", "").trim();
                if (!author.isEmpty() && !author.equals("browser user") && !author.equals(user.getName())) {
                    user.setName(author);
                }
                String replyAuthor = messageJSON.has("replyToAuthor") && !messageJSON.isNull("replyToAuthor")
                        ? messageJSON.optString("replyToAuthor", null) : null;
                String replyContent = messageJSON.has("replyToContent") && !messageJSON.isNull("replyToContent")
                        ? messageJSON.optString("replyToContent", null) : null;
                return new Message(content, user, replyAuthor, replyContent);
            }
            return null;
        } catch (JSONException e) {
            Utils.showErrorDialog("Message.fromJSON. JSONException", "Error: " + e.getMessage());
            return null;
        }
    }

    public static Message fromStoredJSON(JSONObject o) {
        if (o == null) return null;
        String content = o.optString("content", "");
        if (content.isEmpty()) return null;
        boolean remote = o.optInt("authorID", -1) != -1;
        return new Message(
                o.optString("id"),
                content,
                o.optString("author", "User"),
                o.optInt("authorID", -1),
                remote,
                o.optString("remoteIP", ""),
                o.optLong("timestamp", System.currentTimeMillis()),
                o.isNull("replyToAuthor") ? null : o.optString("replyToAuthor", null),
                o.isNull("replyToContent") ? null : o.optString("replyToContent", null)
        );
    }

    public JSONObject toJSON() {
        try {
            JSONObject messageJSON = new JSONObject();
            messageJSON.put("id", id);
            messageJSON.put("type", "message");
            messageJSON.put("author", getAuthorName());
            messageJSON.put("authorID", getAuthorID());
            messageJSON.put("remoteIP", getIp());
            messageJSON.put("content", getContent());
            messageJSON.put("timestamp", timestamp);
            if (replyToAuthor != null && replyToContent != null) {
                messageJSON.put("replyToAuthor", replyToAuthor);
                messageJSON.put("replyToContent", replyToContent);
            }
            return messageJSON;
        } catch (JSONException e) {
            return null;
        }
    }

    public static JSONArray toJSONArray(List<Message> messages) {
        JSONArray messagesJSON = new JSONArray();
        for (Message i : messages) {
            JSONObject o = i.toJSON();
            if (o != null) messagesJSON.put(o);
        }
        return messagesJSON;
    }
}
