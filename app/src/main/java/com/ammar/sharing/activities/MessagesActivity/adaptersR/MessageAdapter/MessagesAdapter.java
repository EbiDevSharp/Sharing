package com.ammar.sharing.activities.MessagesActivity.adaptersR.MessageAdapter;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.text.util.Linkify;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;

import com.ammar.sharing.R;
import com.ammar.sharing.activities.MessagesActivity.adaptersR.MessageAdapter.viewHolders.MessageViewHolder;
import com.ammar.sharing.models.Message;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

public class MessagesAdapter extends RecyclerView.Adapter<MessageViewHolder> {

    public interface OnMessageActionListener {
        void onReplyRequested(Message message);
        void onDeleteRequested(Message message, int position);
    }

    public static final ArrayList<Message> messages = new ArrayList<>(10);
    private final SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm", Locale.getDefault());
    @Nullable private OnMessageActionListener actionListener;

    public MessagesAdapter() {}

    public void setActionListener(@Nullable OnMessageActionListener listener) {
        this.actionListener = listener;
    }

    public static final int VIEW_TYPE_NOT_REMOTE = 0;
    public static final int VIEW_TYPE_REMOTE = 1;

    @Override
    public int getItemViewType(int position) {
        return messages.get(position).isRemote() ? VIEW_TYPE_REMOTE : VIEW_TYPE_NOT_REMOTE;
    }

    @NonNull
    @Override
    public MessageViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return MessageViewHolder.Companion.constructNewMessageViewHolder(parent.getContext(), viewType == VIEW_TYPE_REMOTE);
    }

    @Override
    public void onBindViewHolder(@NonNull MessageViewHolder holder, int position) {
        Message message = messages.get(position);
        String body = message.getContent();
        if (message.getReplyToAuthor() != null && message.getReplyToContent() != null) {
            body = "↩ " + message.getReplyToAuthor() + ": " + message.getReplyToContent() + "\n" + body;
        }
        holder.getContentTV().setText(body);
        Linkify.addLinks(holder.getContentTV(), Linkify.WEB_URLS);

        String timeStr = timeFormat.format(new Date(message.getTimestamp()));
        if (holder.getAuthorTV() != null) {
            holder.getAuthorTV().setText(message.getAuthorName() + " · " + timeStr);
        }

        View.OnClickListener copyClick = v -> {
            ClipboardManager cm = (ClipboardManager) v.getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Message", message.getContent()));
                Toast.makeText(v.getContext(), R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show();
            }
        };
        holder.itemView.setOnClickListener(copyClick);
        holder.itemView.setOnLongClickListener(v -> {
            if (actionListener != null) {
                actionListener.onReplyRequested(message);
                return true;
            }
            return false;
        });
    }

    @Override
    public int getItemCount() {
        return messages.size();
    }
}
