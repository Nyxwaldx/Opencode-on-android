package io.ocandroid.container;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * User-editable shortcut macros. A macro is a label plus a payload written with
 * C-style escapes (\e \r \n \t \xNN) so a leader-key chord such as
 * "Ctrl+X then n" can be stored as "\x18n" and replayed with one tap.
 */
public final class Macros {

    public static final String KIND_BYTES = "bytes";
    public static final String KIND_PASTE = "paste";

    public static final class Macro {
        public String label;
        public String payload;
        public String kind;

        public Macro(String label, String payload, String kind) {
            this.label = label;
            this.payload = payload;
            this.kind = kind;
        }
    }

    private static final String PREF = "oc_macros";
    private static final String KEY = "list_v1";

    private Macros() {
    }

    /** Defaults mirror OpenCode's documented keybinds (leader is ctrl+x). */
    public static List<Macro> defaults() {
        List<Macro> l = new ArrayList<>();
        l.add(new Macro("⏎ 提交", "\\r", KIND_BYTES));
        l.add(new Macro("⇧Tab Agent", "\\x1b[Z", KIND_BYTES));
        l.add(new Macro("^C 清空", "\\x03", KIND_BYTES));
        l.add(new Macro("^X n 新会话", "\\x18n", KIND_BYTES));
        l.add(new Macro("^X m 模型", "\\x18m", KIND_BYTES));
        l.add(new Macro("^X a Agent 列表", "\\x18a", KIND_BYTES));
        l.add(new Macro("^X l 会话列表", "\\x18l", KIND_BYTES));
        l.add(new Macro("^X u 撤销", "\\x18u", KIND_BYTES));
        l.add(new Macro("^X c 压缩上下文", "\\x18c", KIND_BYTES));
        l.add(new Macro("^X q 退出", "\\x18q", KIND_BYTES));
        l.add(new Macro("^P 命令面板", "\\x10", KIND_BYTES));
        l.add(new Macro("^O 最近会话", "\\x0f", KIND_BYTES));
        l.add(new Macro("^B 后台运行", "\\x02", KIND_BYTES));
        l.add(new Macro("^X t 终端", "\\x18t", KIND_BYTES));
        l.add(new Macro("^X f 会话内搜索", "\\x18f", KIND_BYTES));
        l.add(new Macro("^J 输入内换行", "\\x0a", KIND_BYTES));
        l.add(new Macro("@ 引用文件", "@", KIND_BYTES));
        l.add(new Macro("^V 粘贴", "", KIND_PASTE));
        return l;
    }

    public static List<Macro> load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY, null);
        if (raw == null) {
            return defaults();
        }
        try {
            JSONArray arr = new JSONArray(raw);
            List<Macro> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                out.add(new Macro(
                        o.optString("label", "macro"),
                        o.optString("payload", ""),
                        o.optString("kind", KIND_BYTES)));
            }
            return out.isEmpty() ? defaults() : out;
        } catch (Exception e) {
            return defaults();
        }
    }

    public static void save(Context ctx, List<Macro> list) {
        JSONArray arr = new JSONArray();
        try {
            for (Macro m : list) {
                JSONObject o = new JSONObject();
                o.put("label", m.label);
                o.put("payload", m.payload);
                o.put("kind", m.kind);
                arr.put(o);
            }
        } catch (Exception ignored) {
        }
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putString(KEY, arr.toString()).apply();
    }

    public static void reset(Context ctx) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(KEY).apply();
    }

    /** Decode the escape syntax used by macro payloads. */
    public static byte[] decode(String s) {
        if (s == null) return new byte[0];
        byte[] buf = new byte[s.length()];
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i == s.length() - 1) {
                int cp = s.codePointAt(i);
                if (cp > 0x7f) {
                    byte[] enc = new String(Character.toChars(cp)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    for (byte b : enc) {
                        if (n >= buf.length) buf = java.util.Arrays.copyOf(buf, buf.length * 2 + 8);
                        buf[n++] = b;
                    }
                    if (Character.isHighSurrogate(c)) i++;
                    continue;
                }
                buf[n++] = (byte) cp;
                continue;
            }
            char e = s.charAt(++i);
            switch (e) {
                case 'e': buf[n++] = 0x1b; break;
                case 'r': buf[n++] = '\r'; break;
                case 'n': buf[n++] = '\n'; break;
                case 't': buf[n++] = '\t'; break;
                case '0': buf[n++] = 0; break;
                case '\\': buf[n++] = '\\'; break;
                case 'x': {
                    int v = 0, k = 0;
                    while (k < 2 && i + 1 < s.length() && isHex(s.charAt(i + 1))) {
                        v = v * 16 + hex(s.charAt(++i));
                        k++;
                    }
                    buf[n++] = (byte) v;
                    break;
                }
                default: buf[n++] = (byte) e;
            }
        }
        return java.util.Arrays.copyOf(buf, n);
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static int hex(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        return c - 'A' + 10;
    }
}
