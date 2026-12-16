package id.geanz.assistant.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class AgentPlan {

    public static final class Step {
        public final String tool;
        public final String arg;

        public Step(String tool, String arg) {
            this.tool = tool;
            this.arg = arg;
        }
    }

    public final List<Step> steps;
    public final String reply;
    public final boolean synthesize;

    public AgentPlan(List<Step> steps, String reply) {
        this(steps, reply, false);
    }

    public AgentPlan(List<Step> steps, String reply, boolean synthesize) {
        this.steps = steps;
        this.reply = reply;
        this.synthesize = synthesize;
    }

    static Object parseRawJson(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        return new MiniJson(json.trim()).parseValue();
    }

    public static String applyPrev(String arg, String prevOutput) {
        if (arg == null) return "";
        String safePrev = prevOutput == null ? "" : prevOutput.trim();
        return arg.replace("{{PREV}}", safePrev);
    }

    public static AgentPlan parseFromLlm(String rawText) {
        String clean = LlmProtocol.extractJsonPayload(rawText);
        if (clean.isEmpty()) return null;
        try {
            Object parsed = new MiniJson(clean).parseValue();
            if (parsed instanceof List<?>) {
                List<Step> list = readStepsList((List<?>) parsed);
                return list.isEmpty() ? null : new AgentPlan(list, "", false);
            }
            if (parsed instanceof Map<?, ?>) {
                Map<?, ?> obj = (Map<?, ?>) parsed;
                String reply = asString(obj.get("reply"));
                boolean synth = Boolean.TRUE.equals(obj.get("synthesize"));
                Object stepsObj = obj.get("steps");
                if (stepsObj instanceof List<?>) {
                    List<Step> list = readStepsList((List<?>) stepsObj);
                    if (!list.isEmpty()) return new AgentPlan(list, reply, synth);
                }
                String singleTool = asString(obj.get("tool"));
                String singleArg = asString(obj.get("arg"));
                if (!singleTool.isEmpty()) {
                    List<Step> list = new ArrayList<>();
                    list.add(new Step(singleTool, singleArg));
                    return new AgentPlan(list, reply, synth);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static List<Step> readStepsList(List<?> arr) {
        List<Step> out = new ArrayList<>();
        for (Object o : arr) {
            if (!(o instanceof Map<?, ?>)) continue;
            Map<?, ?> m = (Map<?, ?>) o;
            String t = asString(m.get("tool"));
            String a = asString(m.get("arg"));
            if (!t.isEmpty()) out.add(new Step(t, a));
        }
        return out;
    }

    private static String asString(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    /** Lightweight RFC 8259 JSON parser (zero external/Android stub dependencies). */
    private static final class MiniJson {
        private final String src;
        private int pos = 0;

        MiniJson(String src) { this.src = src; }

        Object parseValue() {
            skipWs();
            if (pos >= src.length()) return null;
            char c = src.charAt(pos);
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't' && src.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (c == 'f' && src.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            if (c == 'n' && src.startsWith("null", pos)) { pos += 4; return null; }
            return parsePrimitive();
        }

        Map<String, Object> parseObject() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++; // {
            skipWs();
            if (pos < src.length() && src.charAt(pos) == '}') { pos++; return map; }
            while (pos < src.length()) {
                skipWs();
                String key = parseString();
                skipWs();
                if (pos < src.length() && src.charAt(pos) == ':') pos++;
                Object val = parseValue();
                map.put(key, val);
                skipWs();
                if (pos < src.length() && src.charAt(pos) == ',') { pos++; continue; }
                if (pos < src.length() && src.charAt(pos) == '}') { pos++; break; }
                break;
            }
            return map;
        }

        List<Object> parseArray() {
            List<Object> list = new ArrayList<>();
            pos++; // [
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ']') { pos++; return list; }
            while (pos < src.length()) {
                list.add(parseValue());
                skipWs();
                if (pos < src.length() && src.charAt(pos) == ',') { pos++; continue; }
                if (pos < src.length() && src.charAt(pos) == ']') { pos++; break; }
                break;
            }
            return list;
        }

        String parseString() {
            if (pos >= src.length() || src.charAt(pos) != '"') return "";
            pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\' && pos < src.length()) {
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 <= src.length()) {
                                sb.append((char) Integer.parseInt(src.substring(pos, pos + 4), 16));
                                pos += 4;
                            }
                            break;
                        default: sb.append(esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        String parsePrimitive() {
            int start = pos;
            while (pos < src.length() && ",}] \t\r\n".indexOf(src.charAt(pos)) < 0) pos++;
            return src.substring(start, pos);
        }

        void skipWs() {
            while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) pos++;
        }
    }
}
