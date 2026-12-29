package xyz.zcraft.seira.bot.data.msg;

import lombok.Data;
import lombok.Getter;
import xyz.zcraft.seira.bot.data.FileInfo;

import java.util.List;

@Data
public class PendingMessage {
    private String content;
    private MessageType msgType = null;
    private String fileUrl = null;
    private String fileBase64 = null;
    private FileInfo uploadedMedia = null;
    private FileType fileType = null;
    private boolean upload = true;
    private MessageReference messageReference = null;

    public static PendingMessage ofString(String content) {
        final PendingMessage message = new PendingMessage();
        message.content = content;
        message.msgType = MessageType.TEXT;
        return message;
    }

    public static PendingMessage ofMarkdownRaw(String content) {
        return MDMessage.ofMarkdown(content, null);
    }

    public static PendingMessage ofMarkdownRaw(String content, List<List<Button>> buttons) {
        return MDMessage.ofMarkdown(content, buttons);
    }

    public static PendingMessage ofImageBase64(String imageBase64) {
        final PendingMessage message = new PendingMessage();
        message.fileType = FileType.IMAGE;
        message.msgType = MessageType.MEDIA;
        message.fileBase64 = imageBase64;
        return message;
    }

    public static PendingMessage ofVideoUrl(String videoUrl) {
        final PendingMessage message = new PendingMessage();
        message.fileType = FileType.VIDEO;
        message.msgType = MessageType.MEDIA;
        message.fileUrl = videoUrl;
        return message;
    }

    public static PendingMessage ofUploadedFile(FileInfo fileInfo, String sourceUrl) {
        if (fileInfo == null || fileInfo.getFileInfo() == null || fileInfo.getFileInfo().isBlank()) {
            throw new IllegalArgumentException("Uploaded file's file info is required");
        }
        final PendingMessage message = new PendingMessage();
        message.fileType = FileType.VIDEO;
        message.msgType = MessageType.MEDIA;
        message.uploadedMedia = fileInfo;
        message.fileUrl = sourceUrl;
        return message;
    }

    public static PendingMessage ofVoiceUrl(String voiceUrl) {
        final PendingMessage message = new PendingMessage();
        message.fileType = FileType.VOICE;
        message.msgType = MessageType.MEDIA;
        message.fileUrl = voiceUrl;
        return message;
    }

    public static PendingMessage ofFileUrl(String fileUrl) {
        final PendingMessage message = new PendingMessage();
        message.fileType = FileType.FILE;
        message.msgType = MessageType.MEDIA;
        message.fileUrl = fileUrl;
        return message;
    }

    public PendingMessage doUpload(boolean upload) {
        this.upload = upload;
        return this;
    }

    public PendingMessage ref(MessageReference reference) {
        this.messageReference = reference;
        return this;
    }

    public String getRealContent() {
        return switch (msgType) {
            case TEXT -> getContent();
            case MEDIA -> switch (fileType) {
                case IMAGE -> "[图片]";
                case VIDEO -> "[视频]";
                case VOICE -> "[语音]";
                case FILE -> "[文件]";
            };
            case MARKDOWN, CARD -> null;
        };
    }

    public enum MessageType {
        TEXT(0), MEDIA(7), MARKDOWN(2), CARD(8);

        @Getter
        private final int value;

        MessageType(int value) {
            this.value = value;
        }
    }

    public enum FileType {
        IMAGE(1), VIDEO(2), VOICE(3), FILE(4);

        @Getter
        private final int value;

        FileType(int value) {
            this.value = value;
        }
    }
}
