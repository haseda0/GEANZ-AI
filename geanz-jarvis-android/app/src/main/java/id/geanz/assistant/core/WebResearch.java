package id.geanz.assistant.core;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class WebResearch {

    public static final class NewsItem {
        public final String title;
        public final String link;
        public final String date;

        public NewsItem(String title, String link, String date) {
            this.title = title;
            this.link = link;
            this.date = date;
        }
    }

    private static final Pattern ITEM_PATTERN = Pattern.compile("<item>(.*?)</item>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern TITLE_PATTERN = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern LINK_PATTERN = Pattern.compile("<link>(.*?)</link>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern DATE_PATTERN = Pattern.compile("<pubDate>(.*?)</pubDate>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern DDG_LINK_PATTERN = Pattern.compile(
            "<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DDG_SNIPPET_PATTERN = Pattern.compile(
            "<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>",
            Pattern.DOTALL | Pattern.CASE_INSENSITIVE
    );

    private WebResearch() {}

    public static List<NewsItem> parseRssXml(String xml, int limit) {
        List<NewsItem> out = new ArrayList<>();
        if (xml == null || xml.isEmpty()) return out;
        Matcher m = ITEM_PATTERN.matcher(xml);
        while (m.find() && out.size() < limit) {
            String block = m.group(1);
            String title = decodeEntities(stripCdata(extractTag(TITLE_PATTERN, block)));
            String link = decodeEntities(stripCdata(extractTag(LINK_PATTERN, block)));
            String date = decodeEntities(stripCdata(extractTag(DATE_PATTERN, block)));
            if (!title.isEmpty()) {
                out.add(new NewsItem(title, link, date));
            }
        }
        return out;
    }

    public static String extractReadableText(String html, int maxChars) {
        if (html == null || html.isEmpty()) return "";
        String cleaned = html
                .replaceAll("(?is)<script[^>]*>.*?</script>", " ")
                .replaceAll("(?is)<style[^>]*>.*?</style>", " ")
                .replaceAll("(?is)<noscript[^>]*>.*?</noscript>", " ")
                .replaceAll("(?is)<(?:br|p|div|li|h[1-6]|tr)[^>]*>", "\n")
                .replaceAll("(?s)<[^>]+>", " ");
        cleaned = decodeEntities(cleaned)
                .replaceAll("[ \\t\\x0B\\f\\r]+", " ")
                .replaceAll("\\n\\s*\\n+", "\n")
                .trim();
        if (cleaned.length() > maxChars) {
            cleaned = cleaned.substring(0, maxChars) + "...";
        }
        return cleaned;
    }

    public static String fetchLiveResearchContext(String query) {
        String q = query == null ? "" : query.trim();
        StringBuilder sb = new StringBuilder();
        try {
            boolean looksNews = q.toLowerCase(java.util.Locale.ROOT).matches(".*\\b(berita|news|terbaru|hari ini|kabar|update|terkini)\\b.*");
            if (looksNews) {
                String topic = q.replaceAll("(?i)\\b(rangkum|cari|tolong|tentang|hari ini|terbaru|berita|news)\\b", "").trim();
                String rssUrl = topic.isEmpty()
                        ? "https://news.google.com/rss?hl=id&gl=ID&ceid=ID:id"
                        : "https://news.google.com/rss/search?q=" + URLEncoder.encode(topic, "UTF-8") + "&hl=id&gl=ID&ceid=ID:id";
                String xml = httpGet(rssUrl, 6000);
                List<NewsItem> news = parseRssXml(xml, 7);
                if (!news.isEmpty()) {
                    sb.append("Headline Google News Indonesia (Live):\n");
                    for (int i = 0; i < news.size(); i++) {
                        NewsItem it = news.get(i);
                        sb.append(i + 1).append(". ").append(it.title);
                        if (!it.date.isEmpty()) sb.append(" (").append(it.date).append(")");
                        sb.append("\n");
                    }
                }
            }

            // DuckDuckGo Lite HTML + Instant Answer for factual/price/weather/general queries
            if (!q.isEmpty()) {
                String ddgHtml = httpGet("https://html.duckduckgo.com/html/?q=" + URLEncoder.encode(q, "UTF-8"), 6000);
                List<String> snippets = parseDuckDuckGoResults(ddgHtml, 5);
                if (!snippets.isEmpty()) {
                    sb.append("Hasil Pencarian Web Live:\n");
                    for (String s : snippets) {
                        sb.append("- ").append(s).append("\n");
                    }
                } else {
                    String wikiJson = httpGet("https://id.wikipedia.org/w/api.php?action=opensearch&search="
                            + URLEncoder.encode(q, "UTF-8") + "&limit=3&format=json", 4000);
                    if (wikiJson.startsWith("[")) {
                        Matcher wm = Pattern.compile("\"([^\"]{4,140})\"").matcher(wikiJson);
                        List<String> wHits = new ArrayList<>();
                        while (wm.find() && wHits.size() < 4) {
                            String item = wm.group(1);
                            if (!item.equalsIgnoreCase(q) && !item.startsWith("http")) {
                                wHits.add(item);
                            }
                        }
                        if (!wHits.isEmpty()) {
                            sb.append("Referensi Wikipedia:\n");
                            for (String w : wHits) sb.append("- ").append(w).append("\n");
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return sb.toString().trim();
    }

    public static String fetchUrlReadable(String targetUrl) {
        if (!LlmProtocol.isPublicWebUrl(targetUrl)) {
            return "URL publik harus menggunakan https:// atau http:// dan tidak boleh mengarah ke jaringan lokal.";
        }
        try {
            String cur = targetUrl.trim();
            for (int hop = 0; hop < 3; hop++) {
                URL parsedUrl = new URL(cur);
                if (!hasOnlyPublicResolvedAddresses(parsedUrl.getHost())) {
                    return "URL mengarah ke alamat IP privat/lokal dan diblokir demi keamanan.";
                }
                HttpURLConnection conn = (HttpURLConnection) parsedUrl.openConnection();
                conn.setRequestMethod("GET");
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(7000);
                conn.setReadTimeout(7000);
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) GEANZ-Assistant/3.0");
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || !LlmProtocol.isPublicWebUrl(loc)) {
                        return "Redirect URL diblokir demi keamanan jaringan lokal.";
                    }
                    cur = loc.trim();
                    continue;
                }
                if (code >= 400) {
                    conn.disconnect();
                    return "Gagal membuka URL: HTTP " + code;
                }
                StringBuilder sb = new StringBuilder();
                try (InputStream is = conn.getInputStream();
                     BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line).append('\n');
                        if (sb.length() > 180_000) break;
                    }
                } finally {
                    conn.disconnect();
                }
                String text = extractReadableText(sb.toString(), 4500);
                return text.isEmpty() ? "Halaman tidak memiliki teks terbaca." : text;
            }
            return "Terlalu banyak redirect URL.";
        } catch (Exception e) {
            return "Gagal membuka URL: " + e.getMessage();
        }
    }

    private static List<String> parseDuckDuckGoResults(String html, int limit) {
        List<String> out = new ArrayList<>();
        if (html == null || html.isEmpty()) return out;
        Matcher mt = DDG_LINK_PATTERN.matcher(html);
        Matcher ms = DDG_SNIPPET_PATTERN.matcher(html);
        while (mt.find() && out.size() < limit) {
            String title = decodeEntities(mt.group(2).replaceAll("(?s)<[^>]+>", "")).trim();
            String snip = ms.find() ? decodeEntities(ms.group(1).replaceAll("(?s)<[^>]+>", "")).trim() : "";
            if (!title.isEmpty()) {
                out.add(snip.isEmpty() ? title : (title + " — " + snip));
            }
        }
        return out;
    }

    private static String extractTag(Pattern p, String src) {
        Matcher m = p.matcher(src);
        return m.find() ? m.group(1).trim() : "";
    }

    private static String stripCdata(String s) {
        if (s == null) return "";
        return s.replaceAll("(?s)^<!\\[CDATA\\[(.*)\\]\\]>$", "$1").trim();
    }

    private static String decodeEntities(String s) {
        if (s == null) return "";
        return s.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ");
    }

    private static String httpGet(String urlStr, int timeoutMs) throws Exception {
        if (!LlmProtocol.isPublicWebUrl(urlStr)) {
            throw new SecurityException("Blocked non-public URL");
        }
        String cur = urlStr.trim();
        for (int hop = 0; hop < 3; hop++) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(cur);
                if (!hasOnlyPublicResolvedAddresses(url.getHost())) {
                    return "";
                }
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) GEANZ-Assistant/3.0");
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || !LlmProtocol.isPublicWebUrl(loc)) {
                        return "";
                    }
                    cur = loc.trim();
                    continue;
                }
                if (code >= 400) return "";
                InputStream is = conn.getInputStream();
                if (is == null) return "";
                try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line).append('\n');
                        if (sb.length() > 180_000) break;
                    }
                    return sb.toString();
                }
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return "";
    }

    private static boolean hasOnlyPublicResolvedAddresses(String host) {
        if (host == null || host.trim().isEmpty()) return false;
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs == null || addrs.length == 0) return false;
            for (InetAddress addr : addrs) {
                if (LlmProtocol.isDisallowedInetAddress(addr)) return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
