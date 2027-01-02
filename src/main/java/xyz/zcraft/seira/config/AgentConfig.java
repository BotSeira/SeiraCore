package xyz.zcraft.seira.config;

public record AgentConfig(
        boolean enabled,
        String endpoint,
        String apiKey,
        Models models,
        ModelRoutes modelRoutes,
        String promptFile,
        String toolsFile,
        Integer timeoutSeconds,
        Integer connectTimeoutSeconds,
        Integer firstResponseTimeoutSeconds,
        Integer streamIdleTimeoutSeconds,
        Integer contextThresholdTokens,
        AgentProxyConfig proxy,
        LLMSettings settings,
        Usages usages,
        Context context,
        Memory memory
) {
    public AgentConfig {
        if (timeoutSeconds == null) timeoutSeconds = 120;
        if (connectTimeoutSeconds == null) connectTimeoutSeconds = timeoutSeconds;
        if (firstResponseTimeoutSeconds == null) firstResponseTimeoutSeconds = timeoutSeconds;
        if (streamIdleTimeoutSeconds == null) streamIdleTimeoutSeconds = timeoutSeconds;
        if (timeoutSeconds <= 0 || connectTimeoutSeconds <= 0 || firstResponseTimeoutSeconds <= 0 || streamIdleTimeoutSeconds <= 0)
            throw new IllegalArgumentException("Agent timeouts must be positive");
        if (contextThresholdTokens != null && contextThresholdTokens < 1024)
            throw new IllegalArgumentException("agent.contextThresholdTokens must be at least 1024");
        if (context == null) context = Context.defaults(contextThresholdTokens);
        int output = settings == null || settings.maxOutputTokens() == null ? 0 : settings.maxOutputTokens();
        if (output >= context.windowTokens())
            throw new IllegalArgumentException("agent.settings.maxOutputTokens exceeds context window");
        if (modelRoutes == null) modelRoutes = new ModelRoutes(null, null, null, null);
    }

    public record Memory(boolean enabled, String database, String fallbackEmbedding, String fallbackRerank,
                         Boolean autoRecall, Integer recallLimit, Integer recallMaxTokens, Integer recallTimeoutSeconds,
                         Integer embeddingBatchSize, Integer embeddingTimeoutSeconds, Boolean rerankEnabled,
                         Integer rerankCandidates, Integer rerankTimeoutSeconds, Boolean historyEnabled,
                         Boolean historyEmbedding, Integer historyRetentionDays, Integer chunkMessages,
                         Integer chunkMaxChars, Integer chunkOverlap, Integer chunkIdleSeconds) {
        public Memory {
            if (database == null || database.isBlank()) database = "data/agent.db";
            if (autoRecall == null) autoRecall = true;
            if (recallLimit == null) recallLimit = 5;
            if (recallMaxTokens == null) recallMaxTokens = 1024;
            if (recallTimeoutSeconds == null) recallTimeoutSeconds = 3;
            if (embeddingBatchSize == null) embeddingBatchSize = 16;
            if (embeddingTimeoutSeconds == null) embeddingTimeoutSeconds = 30;
            if (rerankEnabled == null) rerankEnabled = true;
            if (rerankCandidates == null) rerankCandidates = 20;
            if (rerankTimeoutSeconds == null) rerankTimeoutSeconds = 10;
            if (historyEnabled == null) historyEnabled = true;
            if (historyEmbedding == null) historyEmbedding = true;
            if (historyRetentionDays == null) historyRetentionDays = 0;
            if (chunkMessages == null) chunkMessages = 10;
            if (chunkMaxChars == null) chunkMaxChars = 1200;
            if (chunkOverlap == null) chunkOverlap = Math.min(2, chunkMessages - 1);
            if (chunkIdleSeconds == null) chunkIdleSeconds = 300;
            if (recallLimit < 1 || recallLimit > 20 || recallMaxTokens < 32 || recallMaxTokens > 8192
                    || recallTimeoutSeconds < 1 || embeddingBatchSize < 1 || embeddingBatchSize > 128
                    || embeddingTimeoutSeconds < 1 || rerankTimeoutSeconds < 1 || rerankCandidates < 1
                    || rerankCandidates > 100 || historyRetentionDays < 0 || chunkMessages < 1 || chunkMessages > 100
                    || chunkMaxChars < 64 || chunkOverlap < 0 || chunkOverlap >= chunkMessages || chunkIdleSeconds < 1)
                throw new IllegalArgumentException("Invalid agent.memory configuration");
        }
    }

    public record Context(Integer windowTokens, Boolean autoCompact, Double thresholdRatio, Integer headroomTokens,
                          Integer retainTokens, Integer summaryMaxTokens, Integer maxToolResultTokens,
                          Integer overflowRetries, Integer toolBatchThresholdTokens, Integer toolBatchTargetTokens,
                          Integer summaryChunkTokens) {
        public Context {
            if (windowTokens == null) windowTokens = 131072;
            if (autoCompact == null) autoCompact = true;
            if (thresholdRatio == null) thresholdRatio = 0.85;
            if (headroomTokens == null) headroomTokens = Math.min(16384, windowTokens / 8);
            if (windowTokens < 2048 || !(thresholdRatio > 0 && thresholdRatio <= 1)
                    || headroomTokens < 0 || headroomTokens >= windowTokens)
                throw new IllegalArgumentException("Invalid agent.context window, thresholdRatio or headroomTokens");
            int threshold = Math.min((int) (windowTokens * thresholdRatio), windowTokens - headroomTokens);
            if (retainTokens == null) retainTokens = Math.min(24576, threshold / 3);
            if (summaryMaxTokens == null) summaryMaxTokens = Math.min(4096, threshold / 4);
            if (maxToolResultTokens == null) maxToolResultTokens = Math.min(8192, threshold / 2);
            if (overflowRetries == null) overflowRetries = 2;
            if (toolBatchThresholdTokens == null) toolBatchThresholdTokens = Math.min(65536, threshold / 2);
            if (toolBatchTargetTokens == null) toolBatchTargetTokens = toolBatchThresholdTokens / 2;
            if (summaryChunkTokens == null) summaryChunkTokens = Math.min(65536, threshold);
            if (toolBatchTargetTokens < 64 || toolBatchTargetTokens >= toolBatchThresholdTokens || summaryChunkTokens < 256)
                throw new IllegalArgumentException("Invalid agent.context tool batch or summary chunk budget");
            if (threshold < 1024 || retainTokens < 0 || summaryMaxTokens < 64
                    || retainTokens >= threshold - summaryMaxTokens || maxToolResultTokens < 64 || overflowRetries < 0)
                throw new IllegalArgumentException("Invalid agent.context retention, summary, tool or retry budget");
        }

        static Context defaults(Integer legacyThreshold) {
            if (legacyThreshold == null)
                return new Context(null, null, null, null, null, null, null, null, null, null, null);
            int window = Math.max(131072, Math.addExact(legacyThreshold, 16384));
            return new Context(window, true, 1.0, window - legacyThreshold, null, null, null, null, null, null, null);
        }

        public int threshold(Integer output) {
            return Math.min((int) (windowTokens * thresholdRatio),
                    windowTokens - Math.max(headroomTokens, output == null ? 0 : output));
        }
    }

    public record ModelRoutes(String image, String edit, String embedding, String rerank) {
        public ModelRoutes {
            if (embedding == null || embedding.isBlank()) embedding = "/embeddings";
            if (rerank == null || rerank.isBlank()) rerank = "/rerank";
            image = route(image, "image", "/images/generations");
            edit = route(edit, "edit", "/images/edits");
        }

        private static String route(String path, String key, String fallback) {
            if (path == null || path.isBlank()) return fallback;
            path = path.strip().replaceFirst("/+$", "");
            if (path.startsWith("/v1/")) path = path.substring(3);
            if (path.equals("/responses") || path.equals("/images/generations")
                    || (key.equals("edit") && path.equals("/images/edits"))) return path;
            throw new IllegalArgumentException("Invalid agent.modelRoutes." + key);
        }
    }

    public record Models(
            String chat,
            String vision,
            String image,
            String edit,
            String embedding,
            String rerank,
            String compact
    ) {
    }

    public record Usages(
            boolean enabled,
            String endpoint,
            String path,
            double rate,
            String unit
    ) {
    }
}
