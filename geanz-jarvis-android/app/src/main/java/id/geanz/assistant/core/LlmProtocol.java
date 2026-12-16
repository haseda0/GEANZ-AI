package id.geanz.assistant.core;

import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class LlmProtocol {

    public static final String MASK = "••••";

    private LlmProtocol() {}

    public static String maskSecret(String value) {
        if (value == null || value.trim().isEmpty()) {
            return "";
        }
        String s = value.trim();
        if (s.length() <= 8) {
            return MASK;
        }
        return s.substring(0, 2) + MASK;
    }

    public static boolean shouldPreserveMasked(String candidate) {
        return candidate != null && candidate.contains(MASK);
    }

    /** Parses primary + comma/newline backup Gemini API keys without duplicates. */
    public static List<String> collectGeminiKeys(String primary, String backupCsv) {
        Set<String> unique = new LinkedHashSet<>();
        addKeysInto(unique, primary);
        addKeysInto(unique, backupCsv);
        return new ArrayList<>(unique);
    }

    private static void addKeysInto(Set<String> out, String raw) {
        if (raw == null || raw.trim().isEmpty()) return;
        for (String part : raw.trim().split("[\\s,;]+")) {
            String k = part.trim();
            if (!k.isEmpty()) out.add(k);
        }
    }

    public static String escapeJson(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length() + 16);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '<': sb.append("\\u003c"); break;
                case '>': sb.append("\\u003e"); break;
                case '\u2028': sb.append("\\u2028"); break;
                case '\u2029': sb.append("\\u2029"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    public static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null) {
            return "";
        }
        String s = baseUrl.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    public static boolean isAllowedRemoteUrl(String url) {
        if (url == null) return false;
        String low = url.trim().toLowerCase(Locale.ROOT);
        if (low.startsWith("https://")) return true;
        if (low.startsWith("http://")) {
            return isPrivateOrLocalHttpUrl(url.trim());
        }
        return false;
    }

    /** Strictly requires public HTTPS endpoints for cloud LLM APIs. */
    public static boolean isAllowedPublicHttpsUrl(String url) {
        if (NativeBridge.isAvailable() && (url == null || !NativeBridge.nativeIsAllowedPublicHttpsUrl(url))) {
            return false;
        }
        return isAllowedPublicHttpsUrlPureJava(url);
    }

    static boolean isAllowedPublicHttpsUrlPureJava(String url) {
        if (url == null) return false;
        try {
            URI uri = URI.create(url.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
            if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) return false;
            String host = uri.getHost();
            return host != null && !host.trim().isEmpty() && !isPrivateOrLocalHost(host);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Permits explicitly configured local/LAN open-weight LLM servers (Ollama, LM Studio, llama.cpp, vLLM)
     * strictly on standard local LLM ports while blocking cloud metadata and bridge ports.
     */
    public static boolean isAllowedLocalLlmEndpoint(String url) {
        if (url == null) return false;
        try {
            URI uri = URI.create(url.trim());
            if (!"http".equalsIgnoreCase(uri.getScheme())) return false;
            if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) return false;
            int port = uri.getPort();
            if (port != 11434 && port != 1234 && port != 8000 && port != 8080
                    && port != 5000 && port != 5001 && port != 4891) {
                return false;
            }
            String host = uri.getHost();
            if (host == null || host.trim().isEmpty()) return false;
            String h = host.trim().toLowerCase(Locale.ROOT);
            if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
            if ("localhost".equals(h) || "::1".equals(h)) return true;
            String[] octets = h.split("\\.");
            if (octets.length == 4) {
                int a = Integer.parseInt(octets[0]);
                int b = Integer.parseInt(octets[1]);
                int c = Integer.parseInt(octets[2]);
                int d = Integer.parseInt(octets[3]);
                if (a < 0 || a > 255 || b < 0 || b > 255 || c < 0 || c > 255 || d < 0 || d > 255) {
                    return false;
                }
                if (a == 169 && b == 254) return false; // metadata blocked
                return a == 127 || a == 10 || (a == 192 && b == 168) || (a == 172 && b >= 16 && b <= 31);
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** Permits public HTTP(S) destinations while blocking loopback, link-local, userinfo, obfuscated IPs, and RFC1918 LAN targets. */
    public static boolean isPublicWebUrl(String url) {
        if (url == null) return false;
        try {
            URI uri = URI.create(url.trim());
            String scheme = uri.getScheme();
            if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) return false;
            if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) return false;
            String host = uri.getHost();
            if (host == null || host.trim().isEmpty()) return false;
            return !isPrivateOrLocalHost(host);
        } catch (Exception e) {
            return false;
        }
    }

    /** Rejects dangerous URI schemes (`javascript:`, `file:`, `content:`, `intent:`, `data:`) before browser Intent dispatch. */
    public static boolean isSafeExternalBrowserTarget(String raw) {
        if (raw == null) return false;
        String firstPart = raw.trim().split("\\|", 2)[0].trim();
        if (firstPart.isEmpty()) return true;
        String low = firstPart.toLowerCase(Locale.ROOT);
        if (low.contains("\r") || low.contains("\n") || low.contains("\0")) return false;
        int colon = low.indexOf(':');
        if (colon > 0 && !low.startsWith("http://") && !low.startsWith("https://")) {
            String maybeScheme = low.substring(0, colon).trim();
            if (maybeScheme.matches("^[a-z][a-z0-9+.-]*$")) {
                return false;
            }
        }
        return !low.startsWith("javascript:")
                && !low.startsWith("vbscript:")
                && !low.startsWith("data:")
                && !low.startsWith("file:")
                && !low.startsWith("content:")
                && !low.startsWith("intent:");
    }

    private static boolean isPrivateOrLocalHost(String host) {
        if (host == null || host.trim().isEmpty()) return true;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if ("localhost".equals(h) || "::1".equals(h) || h.endsWith(".local") || h.endsWith(".internal")) return true;
        if (h.matches("^\\d+$") || h.matches("^0x[0-9a-f]+$")) return true;
        if (h.matches("^(?:127|10|0|169\\.254|192\\.168)\\.\\d+(?:\\.\\d+){0,2}$")) return true;
        String[] rawParts = h.split("\\.");
        if (rawParts.length >= 2 && rawParts.length <= 4) {
            for (String part : rawParts) {
                if ((part.startsWith("0") && part.length() > 1) || part.startsWith("0x")) {
                    return true;
                }
            }
        }
        String[] octets = h.split("\\.");
        if (octets.length == 4) {
            try {
                int a = Integer.parseInt(octets[0]);
                int b = Integer.parseInt(octets[1]);
                int c = Integer.parseInt(octets[2]);
                int d = Integer.parseInt(octets[3]);
                if (a >= 0 && a <= 255 && b >= 0 && b <= 255 && c >= 0 && c <= 255 && d >= 0 && d <= 255) {
                    if (a == 0 || a == 10 || a == 127) return true;
                    if (a == 100 && b >= 64 && b <= 127) return true;
                    if (a == 169 && b == 254) return true;
                    if (a == 192 && b == 168) return true;
                    return a == 172 && b >= 16 && b <= 31;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        if (h.contains(":")) {
            if (h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe8") || h.startsWith("fe9")
                    || h.startsWith("fea") || h.startsWith("feb") || "::".equals(h)
                    || h.startsWith("::ffff:127.") || h.startsWith("::ffff:10.")
                    || h.startsWith("::ffff:192.168.") || h.startsWith("::ffff:169.254.")) {
                return true;
            }
        }
        try {
            InetAddress[] resolved = InetAddress.getAllByName(h);
            for (InetAddress addr : resolved) {
                if (isDisallowedInetAddress(addr)) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    public static boolean isDisallowedInetAddress(InetAddress addr) {
        if (addr == null) return true;
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (raw.length == 4) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            return b0 == 0 || b0 == 10 || b0 == 127
                    || (b0 == 100 && b1 >= 64 && b1 <= 127)
                    || (b0 == 169 && b1 == 254)
                    || (b0 == 192 && b1 == 168)
                    || (b0 == 172 && b1 >= 16 && b1 <= 31);
        }
        if (raw.length == 16) {
            int first = raw[0] & 0xFF;
            return (first & 0xFE) == 0xFC; // fc00::/7 IPv6 ULA
        }
        return false;
    }

    public static boolean isPrivateOrLocalHttpUrl(String url) {
        try {
            URI uri = URI.create(url.trim());
            if (!"http".equalsIgnoreCase(uri.getScheme())) return false;
            return isPrivateOrLocalHost(uri.getHost());
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isPrivateOrLocalUri(String url) {
        if (url == null) return false;
        try {
            URI uri = URI.create(url.trim());
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
            return isPrivateOrLocalHost(uri.getHost());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Classifies initial SSE buffer: returns 1 for JSON action plan, -1 for plain prose, or 0 while prefix is ambiguous.
     */
    public static int classifyStreamPlanPrefix(String trimmedSoFar, boolean allowPlanParse) {
        if (!allowPlanParse) return -1;
        String s = trimmedSoFar == null ? "" : trimmedSoFar.trim();
        if (s.isEmpty()) return 0;
        if (s.startsWith("{") || s.startsWith("```json") || s.startsWith("[{")) return 1;
        if (s.length() < 8 && ("```json".startsWith(s) || "[{".startsWith(s))) return 0;
        return -1;
    }

    public static String stripCodeFences(String text) {
        if (text == null) {
            return "";
        }
        String s = text.trim();
        if (s.startsWith("```")) {
            int firstNl = s.indexOf('\n');
            if (firstNl > 0) {
                s = s.substring(firstNl + 1).trim();
            }
            if (s.endsWith("```")) {
                s = s.substring(0, s.length() - 3).trim();
            }
        }
        return s;
    }

    /** Extracts the outermost valid JSON object/array and repairs trailing commas cleanly. */
    public static String extractJsonPayload(String raw) {
        if (raw == null) return "";
        String candidate = stripCodeFences(raw);
        if (!candidate.startsWith("{") && !candidate.startsWith("[")) {
            int fenceStart = raw.indexOf("```");
            if (fenceStart >= 0) {
                int nl = raw.indexOf('\n', fenceStart);
                int fenceEnd = raw.indexOf("```", fenceStart + 3);
                if (nl > 0 && fenceEnd > nl) {
                    String inside = raw.substring(nl + 1, fenceEnd).trim();
                    if (inside.startsWith("{") || inside.startsWith("[")) {
                        candidate = inside;
                    }
                }
            }
        }
        if (!candidate.startsWith("{") && !candidate.startsWith("[")) {
            String balanced = extractBalancedJson(raw);
            if (!balanced.isEmpty()) candidate = balanced;
        }
        return repairCommonJsonIssues(candidate);
    }

    private static String extractBalancedJson(String raw) {
        int start = -1;
        char openCh = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '{' || c == '[') {
                start = i;
                openCh = c;
                break;
            }
        }
        if (start < 0) return "";
        char closeCh = openCh == '{' ? '}' : ']';
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = start; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (esc) {
                esc = false;
                continue;
            }
            if (inStr) {
                if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') {
                inStr = true;
            } else if (c == openCh) {
                depth++;
            } else if (c == closeCh) {
                depth--;
                if (depth == 0) {
                    return raw.substring(start, i + 1).trim();
                }
            }
        }
        int lastClose = raw.lastIndexOf(closeCh);
        return lastClose > start ? raw.substring(start, lastClose + 1).trim() : "";
    }

    /** Strips trailing commas outside string literals so slightly sloppy LLM JSON parses cleanly. */
    private static String repairCommonJsonIssues(String json) {
        if (json == null || json.isEmpty()) return "";
        StringBuilder out = new StringBuilder(json.length());
        boolean inStr = false;
        boolean esc = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (esc) {
                out.append(c);
                esc = false;
                continue;
            }
            if (inStr) {
                out.append(c);
                if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') {
                inStr = true;
                out.append(c);
                continue;
            }
            if (c == ',') {
                int j = i + 1;
                while (j < json.length() && Character.isWhitespace(json.charAt(j))) j++;
                if (j < json.length() && (json.charAt(j) == '}' || json.charAt(j) == ']')) {
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString().trim();
    }
}
