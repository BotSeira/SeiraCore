package xyz.zcraft.seira.command;

import org.jetbrains.annotations.NotNull;
import xyz.zcraft.seira.bot.data.msg.PendingMessage;
import xyz.zcraft.seira.data.SendResult;

import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

public record Context(
        String senderGroupNickname, String senderNickname, String senderUserId,
        String groupId, String messageId, String command,
        String[] args, String query, String rawContent, ReplyChannel replies, Consumer<String> recorder,
        int permissionLevel, @NotNull Map<String, String> nicks
) {
    public Context(
            String senderGroupNickname, String senderNickname, String senderUserId,
            String groupId, String messageId, String command,
            String[] args, String rawContent, String query, int permissionLevel, Map<String, String> nicks
    ) {
        this(senderGroupNickname, senderNickname, senderUserId, groupId, messageId, command, args, query, rawContent, null, null, permissionLevel, nicks);
    }

    public Context {
        args = args == null ? new String[0] : args.clone();
        query = query == null ? "" : query;
    }

    public boolean hasAdmin() {
        return permissionLevel >= Permission.ADMIN;
    }

    public Context withReplies(ReplyChannel replyChannel) {
        return new Context(
                senderGroupNickname, senderNickname, senderUserId, groupId, messageId, command, args, query, rawContent,
                Objects.requireNonNull(replyChannel, "replyChannel"), recorder, permissionLevel,
                nicks
        );
    }

    @Override
    public String[] args() {
        return args.clone();
    }

    public int argumentCount() {
        return args.length;
    }

    public String argument(int index) {
        return args[index];
    }

    public boolean inGroup() {
        return groupId != null && !groupId.isBlank();
    }

    public Context asCommand(String nextCommand, String[] nextArgs, String nextQuery) {
        return new Context(
                senderGroupNickname, senderNickname, senderUserId, groupId,
                messageId, nextCommand, nextArgs, nextQuery, rawContent, replies, recorder, permissionLevel,
                nicks
        );
    }

    public Context withRecorder(Consumer<String> recorder) {
        return new Context(
                senderGroupNickname, senderNickname, senderUserId, groupId, messageId, command, args, query, rawContent,
                replies, Objects.requireNonNull(recorder, "recorder"), permissionLevel,
                nicks
        );
    }

    /**
     * Sends a passive reply associated with the message that invoked this command.
     */
    public SendResult sendReply(PendingMessage message) {
        return sendReply(message, false);
    }

    public SendResult sendReply(PendingMessage message, boolean ref) {
        return record(message, requireReplies().sendReply(Objects.requireNonNull(message, "message"), ref));
    }

    public SendResult sendReply(String message) {
        final PendingMessage msg = PendingMessage.ofMarkdownRaw(message);
        return record(msg, requireReplies().sendReply(msg));
    }

    public SendResult send(boolean replyFirst, PendingMessage message) {
        return send(replyFirst, message, false);
    }

    public SendResult send(boolean replyFirst, PendingMessage message, boolean ref) {
        SendResult sendResult;
        if (replyFirst) {
            sendResult = sendReply(message, ref);
            if (!sendResult.success()) {
                sendResult = sendMessage(message, ref);
            }
        } else {
            sendResult = sendMessage(message, ref);
            if (!sendResult.success()) {
                sendResult = sendReply(message, ref);
            }
        }
        return sendResult;
    }

    /**
     * Sends an active message to the same user or group, without an inbound message reference.
     */
    public SendResult sendMessage(PendingMessage message, boolean ref) {
        return record(message, requireReplies().sendProactive(Objects.requireNonNull(message, "message"), ref));
    }

    public SendResult sendMessage(PendingMessage message) {
        return record(message, requireReplies().sendProactive(Objects.requireNonNull(message, "message")));
    }

    public SendResult sendQueueNotice(PendingMessage message) {
        return requireReplies().sendQueueNotice(Objects.requireNonNull(message, "message"));
    }

    private ReplyChannel requireReplies() {
        if (replies == null) {
            throw new IllegalStateException("This command context is not bound to a reply channel");
        }
        return replies;
    }

    private SendResult record(PendingMessage message, SendResult result) {
        if (!result.success() || recorder == null) return result;
        String content = message.getRealContent();
        if (content != null) recorder.accept(content);
        return result;
    }

    public static class Permission {
        public static final int OWNER = 8;
        public static final int ADMIN = 4;
        public static final int MEMBER = 0;
    }
}
