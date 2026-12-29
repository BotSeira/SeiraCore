package xyz.zcraft.seira.bot;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import xyz.zcraft.seira.api.data.QqUploadRequest;
import xyz.zcraft.seira.bot.data.FileInfo;
import xyz.zcraft.seira.bot.data.msg.Message;
import xyz.zcraft.seira.bot.data.msg.PendingMessage;
import xyz.zcraft.seira.bot.data.msg.SentMessage;
import xyz.zcraft.seira.data.UploadedImage;
import xyz.zcraft.seira.services.CosService;
import xyz.zcraft.seira.util.TokenManager;

import java.util.function.Supplier;

public class MessageSender {
    private static final int MAX_UPLOAD_ATTEMPTS = 10;
    private final Logger LOG = LogManager.getLogger(MessageSender.class);
    private final TokenManager tokenManager;
    private final CosService cos;

    protected MessageSender(TokenManager tokenManager, CosService cos) {
        this.tokenManager = tokenManager;
        this.cos = cos;
    }

    public SentMessage sendPrivateMessage(String userId, Message message) {
        try {
            return QQApi.sendPrivateMessage(tokenManager.getToken(), userId, message);
        } catch (RuntimeException e) {
            LOG.error("Failed to send message to private {}", userId, e);
            return null;
        }
    }

    public SentMessage sendGroupMessage(String groupId, Message message) {
        try {
            return QQApi.sendGroupMessage(tokenManager.getToken(), groupId, message);
        } catch (RuntimeException e) {
            LOG.error("Failed to send message to group {}", groupId, e);
            return null;
        }
    }

    public UploadedImage uploadImageToCos(byte[] imageBytes) {
        return cos.uploadImage(imageBytes);
    }

    public UploadedImage uploadImageToCos(String imageUrl) {
        return cos.uploadImage(imageUrl);
    }

    public QqUploadRequest createVideoUploadRequest(String targetId, boolean groupMessage) {
        var token = tokenManager.getToken();
        if (token == null || token.token() == null || token.token().isBlank()) {
            return null;
        }
        return new QqUploadRequest(token.token(), groupMessage ? "groups" : "users", targetId);
    }

    public FileInfo uploadPrivateMedia(String userId, PendingMessage.FileType fileType, String url, boolean uploadCos) {
        LOG.info("Uploading private media for user {}, fileType {}, url {}", userId, fileType, url);

        if (uploadCos && fileType == PendingMessage.FileType.VIDEO) {
            try {
                return QQApi.uploadPrivateFileByParts(tokenManager.getToken(), userId, url);
            } catch (RuntimeException e) {
                LOG.error("Failed to upload private video directly to QQ {}", userId, e);
                return null;
            }
        }

        try {
            if (uploadCos) url = cos.uploadFromUrl(url, fileType);
        } catch (Exception e) {
            LOG.error("Failed to upload private media to COS", e);
            return null;
        }

        String uploadUrl = url;
        return retryUpload(
                () -> QQApi.uploadPrivateMedia(tokenManager.getToken(), userId, fileType, uploadUrl),
                1_000L,
                "private media for " + userId
        );
    }

    public FileInfo uploadGroupMedia(String groupId, PendingMessage.FileType fileType, String url, boolean uploadCos) {
        LOG.info("Uploading group media for group {}, fileType {}, url {}", groupId, fileType, url);

        if (uploadCos && fileType == PendingMessage.FileType.VIDEO) {
            try {
                return QQApi.uploadGroupFileByParts(tokenManager.getToken(), groupId, url);
            } catch (RuntimeException e) {
                LOG.error("Failed to upload group video directly to QQ {}", groupId, e);
                return null;
            }
        }

        try {
            if (uploadCos) url = cos.uploadFromUrl(url, fileType);
        } catch (Exception e) {
            LOG.error("Failed to upload group media to COS", e);
            return null;
        }

        String uploadUrl = url;
        return retryUpload(
                () -> QQApi.uploadGroupMedia(tokenManager.getToken(), groupId, fileType, uploadUrl),
                2_000L,
                "group media for " + groupId
        );
    }

    public FileInfo uploadGroupMediaByParts(String groupId, String url) {
        LOG.info("Uploading group media by parts for group {}, url {}", groupId, url);

        try {
            return QQApi.uploadGroupFileByParts(tokenManager.getToken(), groupId, url);
        } catch (RuntimeException e) {
            LOG.error("Failed to upload group video directly to QQ {}", groupId, e);
            return null;
        }
    }

    public FileInfo uploadPrivateMediaByParts(String userId, String url) {
        LOG.info("Uploading private media by parts for user {}, url {}", userId, url);

        try {
            return QQApi.uploadPrivateFileByParts(tokenManager.getToken(), userId, url);
        } catch (RuntimeException e) {
            LOG.error("Failed to upload private media directly to QQ {}", userId, e);
            return null;
        }
    }

    public FileInfo uploadPrivateMediaBase64(String userId, PendingMessage.FileType fileType, String base64Str) {
        try {
            return QQApi.uploadPrivateMediaBase64(tokenManager.getToken(), userId, fileType, base64Str);
        } catch (RuntimeException e) {
            LOG.error("Failed to upload private media {}", userId, e);
            return null;
        }
    }

    public FileInfo uploadGroupMediaBase64(String groupId, PendingMessage.FileType fileType, String base64Str) {
        try {
            return QQApi.uploadGroupMediaBase64(tokenManager.getToken(), groupId, fileType, base64Str);
        } catch (RuntimeException e) {
            LOG.error("Failed to upload group media {}", groupId, e);
            return null;
        }
    }

    public SentMessage sendPrivateText(String userId, String content) {
        Message message = new Message();
        message.setMsgType(PendingMessage.MessageType.TEXT.getValue());
        message.setContent(content);
        return sendPrivateMessage(userId, message);
    }

    public SentMessage sendGroupText(String groupId, String content) {
        Message message = new Message();
        message.setMsgType(PendingMessage.MessageType.TEXT.getValue());
        message.setContent(content);
        return sendGroupMessage(groupId, message);
    }

    public SentMessage sendGroupMarkdown(String groupId, String content) {
        Message message = new Message();
        message.setMsgType(PendingMessage.MessageType.MARKDOWN.getValue());
        message.setMarkdown(Message.MessageMarkdown.of(content));
        return sendGroupMessage(groupId, message);
    }

    public SentMessage sendPrivateMarkdown(String userId, String content) {
        Message message = new Message();
        message.setMsgType(PendingMessage.MessageType.MARKDOWN.getValue());
        message.setMarkdown(Message.MessageMarkdown.of(content));
        return sendPrivateMessage(userId, message);
    }

    private FileInfo retryUpload(Supplier<FileInfo> operation, long baseDelayMillis, String description) {
        for (int attempt = 1; attempt <= MAX_UPLOAD_ATTEMPTS; attempt++) {
            try {
                return operation.get();
            } catch (RuntimeException e) {
                LOG.error("Failed to upload {} ({}/{})", description, attempt, MAX_UPLOAD_ATTEMPTS, e);
            }

            if (attempt == MAX_UPLOAD_ATTEMPTS) {
                break;
            }
            try {
                Thread.sleep(Math.multiplyExact(baseDelayMillis, attempt));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOG.warn("Interrupted while retrying upload of {}", description);
                return null;
            }
        }
        return null;
    }
}
