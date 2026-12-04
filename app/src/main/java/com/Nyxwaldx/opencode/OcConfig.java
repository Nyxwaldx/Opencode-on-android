package com.Nyxwaldx.opencode;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read/write helpers for the two files that actually drive OpenCode's behaviour:
 *
 * <pre>
 *   ~/.config/opencode/opencode.json   providers, default model, settings
 *   ~/.config/opencode/AGENTS.md       global instructions for the agent
 * </pre>
 *
 * The container binds the app's private home directory at /root, so a write here
 * is immediately visible inside the guest — no shell, no root, no restart of the
 * whole app, only a restart of the opencode process.
 *
 * Pure Java (no Android imports) so the file logic can be tested on a desktop.
 */
public final class OcConfig {

    /** Provider credentials OpenCode ships with, plus the env var each honours. */
    public static final class Provider {
        public final String id;
        public final String label;
        public final String env;
        public final String hintModel;

        Provider(String id, String label, String env, String hintModel) {
            this.id = id;
            this.label = label;
            this.env = env;
            this.hintModel = hintModel;
        }
    }

    private static final List<Provider> PRESETS = new ArrayList<>();

    static {
        PRESETS.add(new Provider("anthropic", "Anthropic（Claude）", "ANTHROPIC_API_KEY",
                "anthropic/claude-sonnet-5-5"));
        PRESETS.add(new Provider("openai", "OpenAI（GPT）", "OPENAI_API_KEY",
                "openai/gpt-5.4"));
        PRESETS.add(new Provider("google", "Google（Gemini）", "GOOGLE_GENERATIVE_AI_API_KEY",
                "google/gemini-pro-latest"));
        PRESETS.add(new Provider("openrouter", "OpenRouter（聚合）", "OPENROUTER_API_KEY",
                "openrouter/anthropic/claude-sonnet-5.5"));
        PRESETS.add(new Provider("deepseek", "DeepSeek", "DEEPSEEK_API_KEY",
                "deepseek/deepseek-v4-pro"));
        PRESETS.add(new Provider("xai", "xAI（Grok）", "XAI_API_KEY", "xai/grok-4.7"));
        PRESETS.add(new Provider("groq", "Groq", "GROQ_API_KEY", "groq/llama-3.3-70b-versatile"));
    }

    public static List<Provider> presets() {
        return new ArrayList<>(PRESETS);
    }

    private OcConfig() {
    }

    // ------------------------------------------------------------- locations

    public static File dir(File home) {
        return new File(home, ".config/opencode");
    }

    public static File file(File home) {
        return new File(dir(home), "opencode.json");
    }

    public static File globalAgents(File home) {
        return new File(dir(home), "AGENTS.md");
    }

    public static File agentsDir(File home) {
        return new File(dir(home), "agents");
    }

    // ------------------------------------------------------------ json layer

    /** Loads the config, or an empty map when the file does not exist yet. */
    public static Map<String, Object> load(File f) {
        if (!f.exists() || f.length() == 0) return new LinkedHashMap<>();
        String text = readText(f, 2 << 20);
        return MiniJson.parseObject(text);
    }

    /** Writes atomically: temp file first, so a crash cannot truncate config. */
    public static void save(File f, Map<String, Object> root) throws IOException {
        if (!root.containsKey("$schema")) {
            Map<String, Object> ordered = new LinkedHashMap<>();
            ordered.put("$schema", "https://opencode.ai/config.json");
            ordered.putAll(root);
            root = ordered;
        }
        writeText(f, MiniJson.stringify(root));
    }

    // ------------------------------------------------------------- api keys

    @SuppressWarnings("unchecked")
    private static Map<String, Object> providers(Map<String, Object> root, boolean create) {
        Object o = root.get("providers");
        if (o instanceof Map) return (Map<String, Object>) o;
        if (!create) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        root.put("providers", m);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> settings(Map<String, Object> provider, boolean create) {
        Object o = provider.get("settings");
        if (o instanceof Map) return (Map<String, Object>) o;
        if (!create) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        provider.put("settings", m);
        return m;
    }

    /** Current key for a provider, or "" when unset. */
    public static String apiKey(Map<String, Object> root, String providerId) {
        Map<String, Object> ps = providers(root, false);
        if (ps == null) return "";
        Object p = ps.get(providerId);
        if (!(p instanceof Map)) return "";
        Map<String, Object> s = settings((Map<String, Object>) p, false);
        if (s == null) return "";
        Object k = s.get("apiKey");
        return k instanceof String ? (String) k : "";
    }

    public static void setApiKey(Map<String, Object> root, String providerId, String key) {
        Map<String, Object> ps = providers(root, true);
        @SuppressWarnings("unchecked")
        Map<String, Object> p = (Map<String, Object>) ps.get(providerId);
        if (p == null) {
            p = new LinkedHashMap<>();
            ps.put(providerId, p);
        }
        settings(p, true).put("apiKey", key);
    }

    /** Removes just the key, keeping endpoints/models the user may have added. */
    @SuppressWarnings("unchecked")
    public static void clearApiKey(Map<String, Object> root, String providerId) {
        Map<String, Object> ps = providers(root, false);
        if (ps == null) return;
        Object p = ps.get(providerId);
        if (!(p instanceof Map)) return;
        Map<String, Object> s = settings((Map<String, Object>) p, false);
        if (s != null) s.remove("apiKey");
    }

    /** Registers an OpenAI-compatible endpoint under its own provider id. */
    public static void addCustomProvider(Map<String, Object> root, String id, String name,
                                         String baseUrl, String modelId, String key) {
        Map<String, Object> ps = providers(root, true);
        Map<String, Object> p = new LinkedHashMap<>();
        if (name != null && !name.trim().isEmpty()) p.put("name", name.trim());
        p.put("env", new ArrayList<Object>());
        p.put("package", "@opencode/ai/providers/openai-compatible");

        Map<String, Object> s = new LinkedHashMap<>();
        if (baseUrl != null && !baseUrl.trim().isEmpty()) s.put("baseURL", baseUrl.trim());
        if (key != null && !key.trim().isEmpty()) s.put("apiKey", key.trim());
        p.put("settings", s);

        if (modelId != null && !modelId.trim().isEmpty()) {
            Map<String, Object> models = new LinkedHashMap<>();
            models.put(modelId.trim(), new LinkedHashMap<String, Object>());
            p.put("models", models);
        }
        ps.put(id, p);
    }

    // ---------------------------------------------------------------- model

    public static String model(Map<String, Object> root) {
        Object m = root.get("model");
        return m instanceof String ? (String) m : "";
    }

    public static void setModel(Map<String, Object> root, String model) {
        if (model == null || model.trim().isEmpty()) root.remove("model");
        else root.put("model", model.trim());
    }

    // ----------------------------------------------------------------- text

    public static String readText(File f, int maxBytes) {
        if (!f.exists()) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            int total = 0;
            while ((r = in.read(buf)) != -1) {
                if (total + r > maxBytes) {
                    out.write(buf, 0, Math.max(0, maxBytes - total));
                    break;
                }
                out.write(buf, 0, r);
                total += r;
            }
            return out.toString("UTF-8");
        } catch (IOException e) {
            return "";
        }
    }

    public static void writeText(File f, String text) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("无法创建目录 " + parent);
        }
        File tmp = new File(f.getAbsolutePath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes("UTF-8"));
            out.flush();
            out.getFD().sync();
        }
        if (!tmp.renameTo(f)) {
            // Fallback for filesystems that refuse rename over an existing file.
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(text.getBytes("UTF-8"));
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    /** "sk-abc…9f2" style preview; never shows more than the last four chars. */
    public static String mask(String key) {
        if (key == null || key.isEmpty()) return "";
        if (key.length() <= 8) return "****";
        return key.substring(0, Math.min(4, key.length())) + "…"
                + key.substring(key.length() - 4);
    }
}
