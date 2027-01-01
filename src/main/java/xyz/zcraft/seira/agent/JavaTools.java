package xyz.zcraft.seira.agent;

import com.google.gson.*;
import xyz.zcraft.seira.bot.QQApi;
import xyz.zcraft.seira.bot.data.FileInfo;
import xyz.zcraft.seira.bot.data.SetMemberMuteState;
import xyz.zcraft.seira.bot.data.msg.CardMessage;
import xyz.zcraft.seira.bot.data.msg.PendingMessage;
import xyz.zcraft.seira.config.AgentConfig;
import xyz.zcraft.seira.db.McRconStore;
import xyz.zcraft.seira.db.UserDataStore;
import xyz.zcraft.seira.util.RconClient;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

class JavaTools {
    private static final Gson GSON = new Gson();

    private static String optionalString(JsonObject args, String key, String defaultValue) {
        if (!args.has(key) || args.get(key).isJsonNull()) {
            return defaultValue;
        }
        String value = args.get(key).getAsString();
        return value.isBlank() ? defaultValue : value;
    }

    private static int optionalInt(JsonObject args, String key, int defaultValue) {
        if (!args.has(key) || args.get(key).isJsonNull()) {
            return defaultValue;
        }
        return args.get(key).getAsInt();
    }

    static void register(ToolRegistry registry, AgentConfig config, SkillRegistry skills,
                         Supplier<ChatCompletionsClient.ModelSelection> selection) {
        registerSkillTools(registry, skills);
        registerImageTools(registry, config, selection);
        registerGroupTools(registry);
        registerUserTools(registry);
        registerFileTools(registry);
        registerMessageCardTool(registry);
        registerBalanceTool(registry, config);
        registerImageReadTool(registry);
        registerMinecraftTools(registry, config);
    }

    private static void registerSkillTools(ToolRegistry registry, SkillRegistry skills) {
        registry.register(new ToolRegistry.Tool(
                "read_skill",
                "读取指定 Skill 的完整 SKILL.md 指令。",
                ToolSchema.object()
                        .property("name", ToolSchema.string().description("Skill 目录名"))
                        .required("name").additionalProperties(false).toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (args, context) -> new JsonPrimitive(skills.read(args.get("name").getAsString(), "SKILL.md"))
        ));
        registry.register(new ToolRegistry.Tool(
                "read_skill_file",
                "读取指定 Skill 目录内的 UTF-8 文本文件。",
                ToolSchema.object()
                        .property("name", ToolSchema.string().description("Skill 目录名"))
                        .property("path", ToolSchema.string().description("相对 Skill 目录的文件路径，如 references/format.md"))
                        .required("name", "path").additionalProperties(false).toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (args, context) -> new JsonPrimitive(skills.read(args.get("name").getAsString(), args.get("path").getAsString()))
        ));
    }

    private static void registerMessageCardTool(ToolRegistry registry) {
        registry.register(new ToolRegistry.Tool(
                "send_card_message",
                "发送卡片消息到当前对话中。客户端会显示结构化卡片，点击可以打开指定URL。",
                ToolSchema.object()
                        .property("title", ToolSchema.string().description("卡片标题"))
                        .property("description", ToolSchema.string().description("卡片小文字描述"))
                        .property("url", ToolSchema.string().description("点击打开的URL"))
                        .property("picUrl", ToolSchema.string().description("卡片配图的图片URL"))
                        .required("title", "description", "url", "picUrl")
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (args, context) -> {
                    String groupId = context.conversationId();
                    if (groupId == null || groupId.isBlank()) {
                        throw new IllegalArgumentException("Group context is required");
                    }

                    final String title = args.get("title").getAsString();
                    final String description = args.get("description").getAsString();
                    final String url = args.get("url").getAsString();
                    final String picUrl = args.get("picUrl").getAsString();

                    context.notice().accept(CardMessage.ofCard(title, description, url, picUrl));

                    return GSON.toJsonTree(Map.of("sent", true));
                })
        );
    }

    private static void registerImageReadTool(ToolRegistry registry) {
        registry.register(new ToolRegistry.Tool(
                "read_image",
                "将指定 URL 的图片加入到对话上下文中供读取。",
                ToolSchema.object()
                        .property("url", ToolSchema.string().description("可访问的图片 HTTP(S) URL"))
                        .required("url")
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (args, context) -> {
                    String groupId = context.conversationId();
                    if (groupId == null || groupId.isBlank()) {
                        throw new IllegalArgumentException("Group context is required");
                    }

                    var uri = URI.create(args.get("url").getAsString());
                    if (uri.getHost() == null || uri.getUserInfo() != null
                            || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                        throw new IllegalArgumentException("An HTTP(S) image URL is required");
                    }
                    context.imageOutput().accept(uri.toString());
                    return GSON.toJsonTree(Map.of("status", "image_attached_in_following_message"));
                })
        );
    }

    private static void registerFileTools(ToolRegistry registry) {
        registry.register(new ToolRegistry.Tool(
                "upload_attachment",
                "异步从文件URL上传附件到当前对话中。",
                ToolSchema.object()
                        .property("url", ToolSchema.string().description("指向附件文件的URL。"))
                        .property("filename", ToolSchema.string().description("附件文件的名称。若为空则会尝试从URL推断。"))
                        .required("url")
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (args, context) -> {
                    String groupId = context.conversationId();
                    if (groupId == null || groupId.isBlank()) {
                        throw new IllegalArgumentException("Group context is required");
                    }

                    final String url = args.get("url").getAsString();
                    final String filename = optionalString(args, "filename", null);

                    registry.getExecutor().submit(() -> {
                        context.notice().accept(PendingMessage.ofMarkdownRaw("> 正在上传附件..."));
                        final FileInfo uploadedFile = registry.getFileUploader().upload(context.conversationId(), url, filename);
                        context.notice().accept(PendingMessage.ofUploadedFile(uploadedFile, url));
                    });

                    return GSON.toJsonTree(Map.of("enqueued", true));
                })
        );

        registry.register(new ToolRegistry.Tool(
                "upload_attachment_multi",
                "异步从多个文件URL上传附件到当前对话中。",
                ToolSchema.object()
                        .property("files", ToolSchema.array(ToolSchema.object().description("要上传的文件列表。")
                                .property("url", ToolSchema.string().description("指向附件文件的URL。"))
                                .property("filename", ToolSchema.string().description("附件文件的名称。若为空则会尝试从URL推断。"))
                                .required("url")
                                .additionalProperties(false))
                        )
                        .required("files")
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (args, context) -> {
                    String groupId = context.conversationId();
                    if (groupId == null || groupId.isBlank()) {
                        throw new IllegalArgumentException("Group context is required");
                    }
                    final JsonArray files = args.get("files").getAsJsonArray();

                    context.notice().accept(PendingMessage.ofMarkdownRaw("> 正在上传 %d 个附件...".formatted(files.size())));

                    registry.getExecutor().submit(() -> {
                        for (JsonElement file : files) {
                            final JsonObject fileObj = file.getAsJsonObject();
                            final String url = fileObj.get("url").getAsString();
                            final String filename = optionalString(fileObj, "filename", null);
                            final FileInfo uploadedFile = registry.getFileUploader().upload(context.conversationId(), url, filename);
                            context.notice().accept(PendingMessage.ofUploadedFile(uploadedFile, url));
                        }
                    });

                    return GSON.toJsonTree(Map.of("enqueued", true));
                })
        );
    }

    private static void registerGroupTools(ToolRegistry registry) {
        registry.register(new ToolRegistry.Tool(
                "get_osu_binding",
                "查询本群会话参与者绑定的 osu! UID；未绑定时返回 null。",
                ToolSchema.object()
                        .property("user", ToolSchema.string().description("群内发送者标识，例如 u1"))
                        .property("users", ToolSchema.array(ToolSchema.string()).description("群内发送者标识列表，例如 [u3, u4, u8]"))
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (arguments, context) -> {
                    Set<String> aliases = new HashSet<>();
                    if (arguments.has("users") && arguments.get("users").isJsonArray()) {
                        JsonArray users = arguments.get("users").getAsJsonArray();
                        users.forEach(e -> aliases.add(e.getAsString()));
                    }
                    if (arguments.has("user") && arguments.get("user").isJsonPrimitive()) {
                        String alias = arguments.get("user").getAsString();
                        aliases.add(alias);
                    }

                    JsonObject result = new JsonObject();

                    aliases.forEach(alias -> {
                        String openId = context.aliases().entrySet().stream()
                                .filter(e -> e.getValue().equals(alias))
                                .map(Map.Entry::getKey)
                                .findFirst()
                                .orElseThrow(IllegalArgumentException::new);

                        if (!UserDataStore.isGroupMember(context.conversationId(), openId)) {
                            throw new IllegalArgumentException("Not a group member");
                        }

                        final Long osuUid = UserDataStore.findBoundUid(openId);
                        final Optional<String> osuName = Optional.ofNullable(osuUid).flatMap(UserDataStore::findUsername);

                        JsonObject user = new JsonObject();
                        user.addProperty("osu_uid", osuUid);
                        osuName.ifPresent(name -> user.addProperty("osu_username", name));

                        result.add(alias, user);
                    });

                    return result;
                })
        );

        registry.register(new ToolRegistry.Tool(
                "get_group_osu_bindings",
                "获取当前群组中 Seira 已记录的所有绑定玩家，返回去重且按 UID 升序排列的 osu_uids 和 count。"
                        + "无绑定时返回空列表；不代表 QQ 实时完整群成员名单。可将 UID 列表用于批量查询玩家资料或成绩。",
                ToolSchema.object()
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (_, context) -> {
                    String groupId = context.conversationId();
                    if (groupId == null || groupId.isBlank()) {
                        throw new IllegalArgumentException("Group context is required");
                    }

                    JsonArray uids = new JsonArray();
                    UserDataStore.findBoundUidsByGroup(groupId).forEach(uids::add);

                    JsonObject result = new JsonObject();
                    result.add("osu_uids", uids);
                    result.addProperty("count", uids.size());
                    return result;
                })
        );

        registry.register(new ToolRegistry.Tool(
                "get_group_info",
                "获取当前群组的基本信息，包括群名称，描述，成员人数等。",
                ToolSchema.object()
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (_, context) -> {
                    String groupId = context.conversationId();
                    if (groupId == null || groupId.isBlank()) {
                        throw new IllegalArgumentException("Group context is required");
                    }

                    return GSON.toJsonTree(QQApi.getGroupInfo(registry.getTokenManager().getToken(), groupId));
                })
        );

        registry.register(new ToolRegistry.Tool(
                "restrict_group_member_chat_setting",
                "设置群成员禁言。需要管理员权限。",
                ToolSchema.object()
                        .property("op", ToolSchema.string().description("操作类型：`add` 增加禁言，`update` 更新禁言到期时间，`del` 解除禁言"))
                        .property("user", ToolSchema.string().description("群内发送者标识，例如 u1"))
                        .property("mute_expire_at", ToolSchema.string().description("禁言到期时间（RFC3339 格式，例如 `2026-11-17T01:40:00Z` ）；op=del 时可传空串表示立即解除禁言"))
                        .required("op", "user")
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (args, context) -> {
                    String groupId = context.conversationId();
                    if (groupId == null || groupId.isBlank()) {
                        throw new IllegalArgumentException("Group context is required");
                    }

                    final String op = args.get("op").getAsString();
                    final String user = args.get("user").getAsString();
                    String openId = context.aliases().entrySet().stream()
                            .filter(e -> e.getValue().equals(user))
                            .map(Map.Entry::getKey)
                            .findFirst()
                            .orElseThrow(IllegalArgumentException::new);
                    final String muteExpireAt = optionalString(args, "mute_expire_at", "");
                    if (!"del".equals(op) && muteExpireAt.isEmpty()) {
                        throw new IllegalArgumentException("mute_expire_at is required when op is " + op);
                    }

                    QQApi.setGroupMute(registry.getTokenManager().getToken(), groupId, List.of(new SetMemberMuteState(op, openId, muteExpireAt)));

                    return GSON.toJsonTree(Map.of("success", true));
                })
        );

        registry.register(new ToolRegistry.Tool(
                "remove_group_member",
                "移除群成员。需要群主为机器人开启该操作权限。",
                ToolSchema.object()
                        .property("users", ToolSchema.array(ToolSchema.string()).description("群内发送者标识列表，例如 [u3, u4, u8]"))
                        .required("users")
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (args, context) -> {
                    String groupId = context.conversationId();
                    if (groupId == null || groupId.isBlank()) {
                        throw new IllegalArgumentException("Group context is required");
                    }

                    List<String> openIds = new LinkedList<>();
                    final JsonArray users = args.get("users").getAsJsonArray();
                    for (JsonElement user : users) {
                        String openId = context.aliases().entrySet().stream()
                                .filter(e -> e.getValue().equals(user.getAsString()))
                                .map(Map.Entry::getKey)
                                .findFirst()
                                .orElseThrow(IllegalArgumentException::new);
                        openIds.add(openId);
                    }

                    var result = QQApi.removeGroupMember(registry.getTokenManager().getToken(), groupId, openIds);

                    return GSON.toJsonTree(Map.of("remove_members_result", result));
                })
        );

        registry.register(new ToolRegistry.Tool(
                "get_group_announcement",
                "获取当前群的群公告。",
                ToolSchema.object()
                        .property("cursor", ToolSchema.string().description("分页游标，首页传空"))
                        .property("limit", ToolSchema.integer().description("单页数量，默认 10，最大 50"))
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (args, context) -> {
                    String groupId = context.conversationId();
                    if (groupId == null || groupId.isBlank()) {
                        throw new IllegalArgumentException("Group context is required");
                    }

                    final String cursor = optionalString(args, "cursor", "");
                    final int limit = optionalInt(args, "limit", 10);

                    return QQApi.getGroupAnnouncements(registry.getTokenManager().getToken(), groupId, cursor, limit);
                })
        );
    }

    private static void registerUserTools(ToolRegistry registry) {
        registry.register(new ToolRegistry.Tool(
                "get_user_avatar_url",
                "获取单个或多个用户的头像URL。",
                ToolSchema.object()
                        .property("user", ToolSchema.string().description("群内发送者标识，例如 u1"))
                        .property("users", ToolSchema.array(ToolSchema.string()).description("群内发送者标识列表，例如 [u3, u4, u8]"))
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (arguments, context) -> {
                    Set<String> aliases = new HashSet<>();
                    if (arguments.has("users") && arguments.get("users").isJsonArray()) {
                        JsonArray users = arguments.get("users").getAsJsonArray();
                        users.forEach(e -> aliases.add(e.getAsString()));
                    }
                    if (arguments.has("user") && arguments.get("user").isJsonPrimitive()) {
                        String alias = arguments.get("user").getAsString();
                        aliases.add(alias);
                    }

                    JsonObject result = new JsonObject();

                    aliases.forEach(alias -> {
                        String openId = context.aliases().entrySet().stream()
                                .filter(e -> e.getValue().equals(alias))
                                .map(Map.Entry::getKey)
                                .findFirst()
                                .orElseThrow(IllegalArgumentException::new);

                        result.addProperty(alias, registry.getAvatarProvider().apply(openId));
                    });

                    return result;
                })
        );

        registry.register(new ToolRegistry.Tool(
                "parse_openid",
                "将单个或多个用户的OpenID转化为用户标识。",
                ToolSchema.object()
                        .property("openId", ToolSchema.string().description("用户OpenID"))
                        .property("openIds", ToolSchema.array(ToolSchema.string()).description("用户OpenID列表"))
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(5),
                (arguments, context) -> {
                    Set<String> openIds = new HashSet<>();
                    if (arguments.has("openIds") && arguments.get("openIds").isJsonArray()) {
                        JsonArray users = arguments.get("openIds").getAsJsonArray();
                        users.forEach(e -> openIds.add(e.getAsString()));
                    }
                    if (arguments.has("openId") && arguments.get("openId").isJsonPrimitive()) {
                        String openId = arguments.get("openId").getAsString();
                        openIds.add(openId);
                    }

                    JsonObject result = new JsonObject();

                    openIds.forEach(openId -> {
                        String alias = context.aliases().computeIfAbsent(openId, ignored -> "u" + (context.aliases().size() + 1));
                        result.addProperty(openId, alias);
                    });

                    return result;
                })
        );
    }

    private static void registerImageTools(ToolRegistry registry, AgentConfig config,
                                           Supplier<ChatCompletionsClient.ModelSelection> selection) {
        var imageUrls = ToolSchema.array(ToolSchema.string()).minItems(1)
                .description("按提示词顺序传入一张或多张图片的 HTTP(S) URL，可直接使用消息中 attachments 的 url。");
        var imageUrl = ToolSchema.string().description("单张图片的 HTTP(S) URL，与 image_urls 二选一。");
        registry.register(new ToolRegistry.Tool(
                "generate_image",
                "根据提示词（和参考图）生成一张图片并发送到当前会话。",
                ToolSchema.object()
                        .property("prompt", ToolSchema.string().description("要生成的图片的详细描述"))
                        .property("image_urls", imageUrls)
                        .property("image_url", imageUrl)
                        .required("prompt")
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(config.timeoutSeconds()).plusSeconds(5),
                (args, context) -> ImageTool.execute(config, selection.get(), false, args, context,
                        bytes -> registry.getCosService().upload(bytes, PendingMessage.FileType.IMAGE)))
        );

        registry.register(new ToolRegistry.Tool(
                "edit_image",
                "根据提示词编辑图片并发送到当前会话。必须用 image_urls 或 image_url 提供至少一张图片，第一张为待编辑图片，其余为参考图。",
                ToolSchema.object()
                        .property("prompt", ToolSchema.string().description("图片修改要求"))
                        .property("image_urls", imageUrls)
                        .property("image_url", imageUrl)
                        .required("prompt")
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(config.timeoutSeconds()).plusSeconds(5),
                (args, context) -> ImageTool.execute(config, selection.get(), true, args, context,
                        bytes -> registry.getCosService().upload(bytes, PendingMessage.FileType.IMAGE)))
        );

        registry.register(new ToolRegistry.Tool(
                "image_convert",
                "将指定URL的图片转换为特定格式。",
                ToolSchema.object()
                        .property("format_name", ToolSchema.string().description("目标格式，png/jpeg/webp"))
                        .property("image_url", ToolSchema.string().description("要修改的图片的URL"))
                        .required("format_name", "image_url")
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(config.timeoutSeconds()).plusSeconds(5),
                (args, context) -> {
                    var url = args.get("image_url").getAsString();
                    var formatName = args.get("format_name").getAsString().toLowerCase(Locale.ROOT);
                    if ("jpg".equals(formatName)) {
                        formatName = "jpeg";
                    }

                    BufferedImage src;
                    try (var in = (URI.create(url).toURL().openStream())) {
                        src = ImageIO.read(in);
                    }
                    if (src == null) {
                        return GSON.toJsonTree(Map.of("success", false, "error", "无法解码源图片"));
                    }

                    BufferedImage target = src;
                    if ("jpeg".equals(formatName) && src.getColorModel().hasAlpha()) {
                        target = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
                        var g = target.createGraphics();
                        g.setColor(Color.WHITE);
                        g.fillRect(0, 0, src.getWidth(), src.getHeight());
                        g.drawImage(src, 0, 0, null);
                        g.dispose();
                    }

                    var out = new ByteArrayOutputStream();
                    if (!ImageIO.write(target, formatName, out)) {
                        return GSON.toJsonTree(Map.of("success", false, "error", "不支持的目标格式: " + formatName));
                    }

                    var uploadedImage = registry.getCosService().uploadImage(out.toByteArray());
                    return GSON.toJsonTree(Map.of("success", true, "result", uploadedImage));
                })
        );

        registry.register(new ToolRegistry.Tool(
                "inspect_image_size",
                "获取指定 HTTP(S) 图片的真实像素尺寸（宽、高、格式），并返回适配 QQ Markdown（最大宽 350px）的建议插图尺寸，避免插图比例变形或发送失败。",
                ToolSchema.object()
                        .property("url", ToolSchema.string().description("可访问的图片 HTTP(S) URL"))
                        .required("url")
                        .additionalProperties(false)
                        .toJson(),
                Set.of(),
                Duration.ofSeconds(15),
                (args, context) -> {
                    String rawUrl = args.get("url").getAsString();
                    URI uri = URI.create(rawUrl);
                    if (uri.getHost() == null || uri.getUserInfo() != null
                            || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                        throw new IllegalArgumentException("An HTTP(S) image URL is required");
                    }

                    Duration timeout = Duration.ofSeconds(12);
                    HttpRequest request = HttpRequest.newBuilder(uri).timeout(timeout).GET().build();
                    try (HttpClient client = HttpClient.newBuilder()
                            .followRedirects(HttpClient.Redirect.NORMAL)
                            .connectTimeout(timeout)
                            .build()) {
                        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                        if (response.statusCode() / 100 != 2) {
                            response.body().close();
                            return GSON.toJsonTree(Map.of("success", false, "error", "HTTP status " + response.statusCode()));
                        }
                        try (InputStream body = response.body();
                             ImageInputStream input = ImageIO.createImageInputStream(body)) {
                            if (input == null) {
                                return GSON.toJsonTree(Map.of("success", false, "error", "无法读取图片流"));
                            }
                            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
                            if (!readers.hasNext()) {
                                return GSON.toJsonTree(Map.of("success", false, "error", "不支持的图片格式"));
                            }
                            ImageReader reader = readers.next();
                            try {
                                reader.setInput(input, true, true);
                                int width = reader.getWidth(0);
                                int height = reader.getHeight(0);
                                String format = reader.getFormatName();
                                int displayWidth = Math.min(width, 350);
                                int displayHeight = width > 350
                                        ? Math.max(1, (int) Math.round(height * 350.0 / width))
                                        : height;
                                String markdown = "![image #" + displayWidth + "px #" + displayHeight + "px](" + uri + ")";
                                return GSON.toJsonTree(Map.of(
                                        "success", true,
                                        "url", uri.toString(),
                                        "width", width,
                                        "height", height,
                                        "format", format,
                                        "display_width", displayWidth,
                                        "display_height", displayHeight,
                                        "markdown", markdown
                                ));
                            } finally {
                                reader.dispose();
                            }
                        }
                    }
                })
        );
    }

    private static void registerBalanceTool(ToolRegistry registry, AgentConfig config) {
        registry.register(new ToolRegistry.Tool(
                "check_balance",
                "检查当前 API 账户的余额。",
                ToolSchema.object().additionalProperties(false).toJson(),
                Set.of(),
                Duration.ofSeconds(config.timeoutSeconds()).plusSeconds(5),
                (_, _) -> {
                    if (!config.usages().enabled()) {
                        return GSON.toJsonTree(Map.of("error", "Balance checking is not enabled"));
                    }

                    Duration timeout = Duration.ofSeconds(config.timeoutSeconds());
                    ProxySelector proxy = config.proxy().enabled()
                            ? ProxySelector.of(new InetSocketAddress(config.proxy().host(), config.proxy().port()))
                            : ProxySelector.getDefault();
                    final Matcher matcher = Pattern.compile("^(https?://.*?)(/.+)?$").matcher(config.endpoint());
                    if (!matcher.matches()) {
                        return GSON.toJsonTree(Map.of("error", "Balance checking config url is invalid"));
                    }
                    final String baseUrl = matcher.group(1);
                    URI endpoint = URI.create(baseUrl + config.usages().endpoint());
                    HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(timeout)
                            .header("Authorization", "Bearer " + config.apiKey())
                            .header("Content-Type", "application/json")
                            .GET().build();
                    try (HttpClient client = HttpClient.newBuilder()
                            .followRedirects(HttpClient.Redirect.NORMAL)
                            .connectTimeout(timeout)
                            .proxy(proxy)
                            .build()) {
                        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                        if (response.statusCode() / 100 != 2) {
                            throw new IllegalStateException("Balance checking HTTP status " + response.statusCode());
                        }

                        JsonElement elem = JsonParser.parseString(response.body());

                        for (String s : config.usages().path().split("\\.")) {
                            elem = elem.getAsJsonObject().get(s);
                        }

                        final double value = elem.getAsDouble();
                        final double unitValue = value / config.usages().rate();

                        return GSON.toJsonTree(Map.of(
                                "units", unitValue,
                                "unitName", config.usages().unit(),
                                "tokensPerUnit", config.usages().rate(),
                                "tokens", value
                        ));
                    }
                })
        );
    }

    private static void registerMinecraftTools(ToolRegistry registry, AgentConfig config) {
        registry.register(new ToolRegistry.Tool(
                        "rcon_minecraft_server",
                        "使用当前群组绑定的 Minecraft 服务器 RCON 远程执行控制台指令。",
                        ToolSchema.object()
                                .property("command", ToolSchema.string().description("要执行的指令"))
                                .additionalProperties(false)
                                .required("command").toJson(),
                        Set.of(),
                        Duration.ofSeconds(config.timeoutSeconds()).plusSeconds(5),
                        (data, context) -> {
                            String groupId = context.conversationId();
                            if (groupId == null || groupId.isBlank()) {
                                throw new IllegalArgumentException("Group context is required");
                            }

                            final String cmd = data.get("command").getAsString();

                            final McRconStore.GroupRconConfig rcon = McRconStore.getGroupBoundServer(groupId);

                            if (rcon == null) {
                                return GSON.toJsonTree(Map.of("error", "Group not bound"));
                            }

                            if (!rcon.allowAi()) {
                                return GSON.toJsonTree(Map.of("error", "Group rcon configuration does not allow agent to operate"));
                            }

                            try (RconClient client = new RconClient(rcon.serverHost(), rcon.serverPort())) {
                                if (!client.authenticate(rcon.rconSecret())) {
                                    throw new IllegalStateException("Rcon authentication failed");
                                }
                                final String result = client.execute(cmd);
                                return GSON.toJsonTree(Map.of("command", cmd, "result", result));
                            } catch (Exception e) {
                                return GSON.toJsonTree(Map.of("error", "Command execution failed: " + e.getMessage()));
                            }
                        }
                )
        );
    }
}
