package xyz.zcraft.seira.command.parse;

import xyz.zcraft.seira.command.Context;

import java.util.*;
import java.util.function.UnaryOperator;

public final class CommandParser {
    private static final String PREFIX = "/";

    private final UnaryOperator<String> sanitizer;

    public CommandParser(UnaryOperator<String> sanitizer) {
        this.sanitizer = Objects.requireNonNull(sanitizer);
    }

    /**
     * Splits arguments on unquoted whitespace and removes double-quote delimiters.
     */
    private static String[] splitArguments(String body) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;

        for (int i = 0; i < body.length(); i++) {
            char character = body.charAt(i);
            if (character == '\\' && i + 1 < body.length() && body.charAt(i + 1) == '"') {
                current.append('"');
                i++;
            } else if (character == '"') {
                quoted = !quoted;
            } else if (Character.isWhitespace(character) && !quoted) {
                if (!current.isEmpty()) {
                    parts.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(character);
            }
        }

        if (!current.isEmpty()) {
            parts.add(current.toString());
        }
        return parts.toArray(String[]::new);
    }

    public ParseResult parse(
            String rawContent, String senderUserId, String groupId, String messageId,
            String senderNickname, String senderGroupNickname, String memberRole,
            Map<String, String> nicks
    ) {
        if (rawContent == null) {
            return ParseResult.ignored();
        }

        int permissionLevel = memberRole == null ? 0 : switch (memberRole) {
            case "owner" -> Context.Permission.OWNER;
            case "admin" -> Context.Permission.ADMIN;
            default -> Context.Permission.MEMBER;
        };

        String normalized = rawContent.trim();
        if (!normalized.startsWith(PREFIX)) {
            return ParseResult.text(new Context(
                    senderGroupNickname, senderNickname, senderUserId, groupId, messageId,
                    null, null, rawContent, null, permissionLevel, nicks
            ));
        }

        String body = normalized.substring(PREFIX.length()).trim();
        String bodyRaw = body;
        if (body.isEmpty()) {
            return ParseResult.emptyCommand();
        }

        body = Objects.requireNonNull(sanitizer.apply(body), "Command pre-processor returned null").trim();
        if (body.isEmpty()) {
            return ParseResult.emptyCommand();
        }

        String[] parts = splitArguments(body);
        String command = parts[0].toLowerCase(Locale.ROOT);
        String query = bodyRaw.length() > command.length() ? bodyRaw.substring(command.length()).trim() : "";
        String[] args = Arrays.copyOfRange(parts, 1, parts.length);

        return ParseResult.parsed(new Context(
                senderGroupNickname, senderNickname,
                senderUserId, groupId, messageId,
                command, args, rawContent, query, permissionLevel,
                nicks
        ));
    }

    public record ParseResult(Status status, Context context) {
        public ParseResult {
            if ((status == Status.PARSED || status == Status.TEXT) == (context == null)) {
                throw new IllegalArgumentException("Only parsed results or text may contain a context");
            }
        }

        static ParseResult ignored() {
            return new ParseResult(Status.IGNORED, null);
        }

        static ParseResult emptyCommand() {
            return new ParseResult(Status.EMPTY_COMMAND, null);
        }

        static ParseResult parsed(Context context) {
            return new ParseResult(Status.PARSED, Objects.requireNonNull(context));
        }

        static ParseResult text(Context context) {
            return new ParseResult(Status.TEXT, Objects.requireNonNull(context));
        }

        public enum Status {
            IGNORED,
            EMPTY_COMMAND,
            PARSED,
            TEXT
        }
    }
}
