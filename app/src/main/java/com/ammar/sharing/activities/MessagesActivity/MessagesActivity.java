package com.ammar.sharing.activities.MessagesActivity;

import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.view.MenuItem;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.RecyclerView;

import com.ammar.sharing.R;
import com.ammar.sharing.activities.MainActivity.adaptersR.ShareAdapter.viewHolders.HeaderViewHolder;
import com.ammar.sharing.activities.MessagesActivity.adaptersR.MessageAdapter.MessagesAdapter;
import com.ammar.sharing.common.ChatHistoryStore;
import com.ammar.sharing.common.Data;
import com.ammar.sharing.custom.ui.AdaptiveActivity;
import com.ammar.sharing.models.Message;
import com.ammar.sharing.models.User;
import com.ammar.sharing.network.websocket.sessions.MessagesWSSession;

import org.json.JSONObject;

import java.util.List;

public class MessagesActivity extends AdaptiveActivity {

    private RecyclerView messagesRecyclerView;
    private MessagesAdapter messagesAdapter;
    private Button sendButton;
    private EditText messageInput;
    @Nullable private Message replyingTo = null;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_messages);
        loadPersistedHistoryIfEmpty();
        initItems();
        initObservers();
    }

    private void loadPersistedHistoryIfEmpty() {
        synchronized (MessagesAdapter.messages) {
            if (MessagesAdapter.messages.isEmpty()) {
                List<Message> saved = ChatHistoryStore.loadAll();
                MessagesAdapter.messages.addAll(saved);
            }
        }
    }

    private void initItems() {
        HeaderViewHolder.unseenMessagesCount = 0;
        Toolbar toolbar = findViewById(R.id.TB_Toolbar);
        toolbar.setNavigationIcon(R.drawable.ic_back);
        toolbar.setTitle(R.string.messages);
        toolbar.setNavigationOnClickListener((v) -> finish());

        MenuItem clipItem = toolbar.getMenu().add(0, 1001, 0, R.string.send_clipboard);
        clipItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
        toolbar.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1001) {
                sendClipboardText();
                return true;
            }
            return false;
        });

        messagesRecyclerView = findViewById(R.id.RV_MessagesRecyclerView);
        messagesAdapter = new MessagesAdapter();
        messagesAdapter.setActionListener(new MessagesAdapter.OnMessageActionListener() {
            @Override
            public void onReplyRequested(Message message) {
                replyingTo = message;
                messageInput.setHint(getString(R.string.reply_to, message.getAuthorName()));
                messageInput.requestFocus();
            }

            @Override
            public void onDeleteRequested(Message message, int position) {
                synchronized (MessagesAdapter.messages) {
                    if (position >= 0 && position < MessagesAdapter.messages.size()) {
                        MessagesAdapter.messages.remove(position);
                        ChatHistoryStore.saveAll(MessagesAdapter.messages);
                        messagesAdapter.notifyItemRemoved(position);
                    }
                }
            }
        });
        messagesRecyclerView.setAdapter(messagesAdapter);

        messageInput = findViewById(R.id.ET_MessageInput);
        sendButton = findViewById(R.id.B_MessageSend);
        sendButton.setOnClickListener((v) -> {
            String messageText = messageInput.getText().toString().trim();
            if (messageText.isEmpty()) return;
            sendMessage(messageText);
            messageInput.setText("");
            replyingTo = null;
            messageInput.setHint(R.string.enter_message);
        });

        scrollToBottom();
    }

    private void sendClipboardText() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip() || cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) {
            Toast.makeText(this, R.string.clipboard_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
        String text = cs == null ? "" : cs.toString().trim();
        if (text.isEmpty()) {
            Toast.makeText(this, R.string.clipboard_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        sendMessage(text);
        Toast.makeText(this, R.string.clipboard_sent, Toast.LENGTH_SHORT).show();
    }

    private void sendMessage(String text) {
        Message message = replyingTo != null
                ? new Message(text, replyingTo.getAuthorName(), replyingTo.getContent())
                : new Message(text);
        JSONObject payload = message.toJSON();
        if (payload != null) {
            String raw = payload.toString();
            for (User i : User.users) {
                if (i.isWebSocketConnected(MessagesWSSession.path)) {
                    i.getWebSocket(MessagesWSSession.path).sendText(raw);
                }
            }
        }
        synchronized (MessagesAdapter.messages) {
            MessagesAdapter.messages.add(message);
            ChatHistoryStore.saveAll(MessagesAdapter.messages);
            messagesAdapter.notifyItemInserted(MessagesAdapter.messages.size() - 1);
            scrollToBottom();
        }
    }

    private void initObservers() {
        Data.messagesNotifier.observe(this, (size) -> {
            messagesAdapter.notifyDataSetChanged();
            scrollToBottom();
        });
    }

    private void scrollToBottom() {
        int count = messagesAdapter.getItemCount();
        if (count > 0) {
            messagesRecyclerView.smoothScrollToPosition(count - 1);
        }
    }

    @Override
    protected void onPause() {
        HeaderViewHolder.unseenMessagesCount = 0;
        super.onPause();
    }
}
