package xyz.zcraft.seira.config;

public record AgentConfig(
        boolean enabled,
        String endpoint,
        String apiKey,
        Models models,
        ModelRoutes modelRoutes,
        String promptFile,
        String toolsFile,
        int timeoutSeconds,
        boolean usePreviousResponseId,
        AgentProxyConfig proxy,
        LLMSettings settings,
        Usages usages
) {
    public AgentConfig {
        if (modelRoutes == null) modelRoutes = new ModelRoutes(null, null);
    }

    public record ModelRoutes(String image, String edit) {
        public ModelRoutes {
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
            String embedding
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
