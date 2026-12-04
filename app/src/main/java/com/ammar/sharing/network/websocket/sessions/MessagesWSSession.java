package com.ammar.sharing.network.websocket.sessions;

import com.ammar.sharing.activities.MainActivity.adaptersR.ShareAdapter.viewHolders.HeaderViewHolder;
import com.ammar.sharing.activities.MessagesActivity.adaptersR.MessageAdapter.MessagesAdapter;
import com.ammar.sharing.common.ChatHistoryStore;
import com.ammar.sharing.common.Data;
import com.ammar.sharing.models.Message;
import com.ammar.sharing.models.User;
import com.ammar.sharing.network.websocket.WebSocket;

import org.json.JSONException;
import org.json.JSONObject;

public class MessagesWSSession extends WebSocketSession {
    public MessagesWSSession(User user) {
        super(user);
    }

    @Override
    public void onMessage(WebSocket socket, String data) {
        super.onMessage(socket, data);
        try {
            JSONObject obj = new JSONObject(data);
            String type = obj.optString("type", "message");
            if ("typing".equals(type)) {
                JSONObject relay = new JSONObject();
                relay.put("type", "typing");
                relay.put("author", user.getName());
                relay.put("isTyping", obj.optBoolean("isTyping", false));
                broadcast(relay.toString(), this.user);
                return;
            }
            if ("delete".equals(type)) {
                String msgId = obj.optString("id", "");
                if (!msgId.isEmpty()) {
                    synchronized (MessagesAdapter.messages) {
                        for (int i = 0; i < MessagesAdapter.messages.size(); i++) {
                            if (msgId.equals(MessagesAdapter.messages.get(i).getId())) {
                                MessagesAdapter.messages.remove(i);
                                break;
                            }
                        }
                        ChatHistoryStore.saveAll(MessagesAdapter.messages);
                        Data.messagesNotifier.forcePostValue(MessagesAdapter.messages.size());
                    }
                    broadcast(data, this.user);
                }
                return;
            }
        } catch (JSONException ignored) {}

        Message message = Message.fromJSON(data, user);
        if (message != null) {
            synchronized (MessagesAdapter.messages) {
                MessagesAdapter.messages.add(message);
                ChatHistoryStore.saveAll(MessagesAdapter.messages);
                HeaderViewHolder.unseenMessagesCount++;
                Data.messagesNotifier.forcePostValue(MessagesAdapter.messages.size());
            }
            JSONObject payload = message.toJSON();
            if (payload != null) {
                broadcast(payload.toString(), this.user);
            }
        }
    }

    private void broadcast(String json, User exclude) {
        for (User i : User.users) {
            if (i != exclude && i.isWebSocketConnected(MessagesWSSession.path)) {
                i.getWebSocket(MessagesWSSession.path).sendText(json);
            }
        }
    }

    public static final String path = "/messages/ws";
}
