package xyz.zcraft.seira.command;

import xyz.zcraft.seira.bot.data.msg.PendingMessage;
import xyz.zcraft.seira.data.SendResult;

import java.util.ArrayList;
import java.util.List;

public class CapturingReplyChannel extends ReplyChannel {
    private final List<String> replies = new ArrayList<>();

    public CapturingReplyChannel() {
        super(null, "group-1", "msg-1", true, false, null);
    }

    @Override
    public synchronized SendResult sendReply(PendingMessage message) {
        replies.add(message.getRealContent());
        return new SendResult(true, null);
    }

    @Override
    public synchronized SendResult sendReply(PendingMessage message, boolean ref) {
        replies.add(message.getRealContent());
        return new SendResult(true, null);
    }

    public synchronized List<String> replies() {
        return List.copyOf(replies);
    }
}
