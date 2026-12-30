package xyz.zcraft.seira.agent;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

final class SkillRegistry {
    private static final Logger LOGGER = LogManager.getLogger("AgentLogger");
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private final Path root;
    private volatile Map<String, Path> skills = Map.of();

    SkillRegistry(Path root) {
        this.root = root;
    }

    private static String summary(Path file, String id) throws IOException {
        try (var reader = Files.newBufferedReader(file)) {
            if (!"---".equals(reader.readLine())) return "";
            var header = new StringBuilder();
            for (String line; (line = reader.readLine()) != null; ) {
                if (line.strip().equals("---")) {
                    var metadata = YAML.readTree(header.toString());
                    String name = metadata.path("name").asString("");
                    String description = metadata.path("description").asString("");
                    return name.equals(id) ? description : (name + " " + description).strip();
                }
                header.append(line).append('\n');
            }
            return "";
        }
    }

    private static Path resolve(Path dir, String path) throws IOException {
        Path relative = Path.of(path).normalize();
        if (relative.getRoot() != null || relative.startsWith("..")) {
            throw new IllegalArgumentException("Invalid skill file path");
        }
        Path file = dir.resolve(relative).toRealPath();
        if (!file.startsWith(dir) || !Files.isRegularFile(file)) {
            throw new IllegalArgumentException("Invalid skill file");
        }
        return file;
    }

    String reload() throws IOException {
        Files.createDirectories(root);
        Path base = root.toRealPath();
        var found = new HashMap<String, Path>();
        var prompt = new StringBuilder();
        try (var entries = Files.list(base)) {
            for (Path dir : entries.filter(Files::isDirectory).sorted().toList()) {
                if (!Files.isRegularFile(dir.resolve("SKILL.md"))) continue;
                try {
                    if (!dir.toRealPath().equals(dir)) continue;
                    String id = dir.getFileName().toString();
                    String summary = summary(resolve(dir, "SKILL.md"), id);
                    found.put(id, dir);
                    prompt.append("\n- [").append(id).append("] ").append(summary);
                } catch (IOException | RuntimeException e) {
                    LOGGER.warn("Cannot load skill {}", dir, e);
                }
            }
        }
        skills = Map.copyOf(found);
        if (found.isEmpty()) return "";
        return "\n\n可用 Skills（方括号内为目录名）。任务匹配时，先用 read_skill 读取对应目录的 SKILL.md 并遵循其指令。"
                + "需要引用文件时，用 read_skill_file 读取该目录下的相对路径。" + prompt;
    }

    String read(String name, String path) throws IOException {
        Path dir = skills.get(name);
        if (dir == null) throw new IllegalArgumentException("Unknown skill");
        return Files.readString(resolve(dir, path));
    }
}
