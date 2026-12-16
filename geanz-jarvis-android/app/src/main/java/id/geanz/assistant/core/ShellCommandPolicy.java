package id.geanz.assistant.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Fail-closed Shizuku command validator and argv tokenizer (pure Java parity with Rust geanz_core).
 * Prevents arbitrary `/system/bin/sh -c` execution, shell chaining/subshells, and off-policy binaries.
 */
public final class ShellCommandPolicy {

    private static final Set<String> ALLOWED_BINARIES = new HashSet<>(Arrays.asList(
            "input", "cmd", "svc", "pm", "am", "uiautomator", "dumpsys",
            "settings", "wm", "getprop", "ls", "du", "df", "stat",
            "find", "grep", "head", "tail", "cp", "rm",
            "mkdir", "mv", "touch", "cat", "content",
            "realpath", "readlink", "screencap", "sleep", "pidof", "ps"
    ));

    private static final Set<String> ALLOWED_CMD_SERVICES = new HashSet<>(Arrays.asList(
            "bluetooth_manager", "notification", "statusbar", "activity",
            "package", "appops", "connectivity", "wifi", "audio", "power",
            "media_session", "deviceidle"
    ));

    private static final Set<String> ALLOWED_DUMPSYS_SERVICES = new HashSet<>(Arrays.asList(
            "activity", "window", "usagestats", "meminfo", "battery",
            "display", "power", "notification", "package", "audio", "connectivity",
            "location", "wifi", "bluetooth_manager", "SurfaceFlinger", "input",
            "cpuinfo", "diskstats", "sensorservice", "media.audio_flinger"
    ));

    private ShellCommandPolicy() {}

    /** Validates a command string and returns `null` if safe, or a rejection message if blocked. */
    public static String validate(String command) {
        if (NativeBridge.isAvailable() && !NativeBridge.nativeIsAllowedAndroidShell(command == null ? "" : command)) {
            return "Diblokir oleh kebijakan native GEANZ Shell.";
        }
        try {
            tokenizeAllowedSteps(command);
            return null;
        } catch (IllegalArgumentException ex) {
            return ex.getMessage();
        }
    }

    static boolean isAllowedPureJava(String command) {
        try {
            tokenizeAllowedSteps(command);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /**
     * Splits a command into strictly allowlisted discrete argv commands (unquoted `;` separator only).
     * Rejects `&&`, `||`, `|`, backticks, `$(`, `>`, `<`, newlines, and unapproved binaries/paths.
     */
    public static List<List<String>> tokenizeAllowedSteps(String command) {
        if (command == null || command.trim().isEmpty()) {
            throw new IllegalArgumentException("Perintah Shizuku kosong.");
        }
        String cmd = command.trim();
        if (cmd.indexOf('\r') >= 0 || cmd.indexOf('\n') >= 0 || cmd.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Diblokir: karakter baris baru/null tidak diizinkan.");
        }
        if (hasDisallowedShellMeta(cmd)) {
            throw new IllegalArgumentException("Diblokir: metakarakter shell/subshell/pipe tidak diizinkan.");
        }

        List<String> rawSteps = splitUnquotedSemicolon(cmd);
        if (rawSteps.isEmpty()) {
            throw new IllegalArgumentException("Diblokir: tidak ada perintah valid.");
        }
        if (rawSteps.size() > 32) {
            throw new IllegalArgumentException("Diblokir: terlalu banyak sub-perintah dalam satu eksekusi.");
        }

        List<List<String>> steps = new ArrayList<>(rawSteps.size());
        for (String step : rawSteps) {
            List<String> argv = splitShellWords(step);
            if (argv.isEmpty()) continue;
            validateSingleArgv(argv);
            steps.add(Collections.unmodifiableList(argv));
        }
        if (steps.isEmpty()) {
            throw new IllegalArgumentException("Diblokir: perintah kosong setelah parsing.");
        }
        return steps;
    }

    private static void validateSingleArgv(List<String> argv) {
        String binRaw = argv.get(0);
        int slash = binRaw.lastIndexOf('/');
        String bin = (slash >= 0 ? binRaw.substring(slash + 1) : binRaw).toLowerCase(Locale.ROOT);
        if (!ALLOWED_BINARIES.contains(bin)) {
            throw new IllegalArgumentException("Diblokir: biner '" + bin + "' tidak masuk allowlist GeanzShellService.");
        }
        argv.set(0, bin);

        switch (bin) {
            case "cat":
            case "head":
            case "tail":
            case "grep": {
                boolean expectCount = false;
                boolean expectPat = false;
                boolean sawPath = false;
                int nonFlagArgs = 0;
                for (int i = 1; i < argv.size(); i++) {
                    String a = argv.get(i);
                    if (expectCount) {
                        if (!a.matches("\\d+")) {
                            throw new IllegalArgumentException("Diblokir: argumen jumlah baris/byte harus angka positif.");
                        }
                        expectCount = false;
                        continue;
                    }
                    if (expectPat) {
                        expectPat = false;
                        continue;
                    }
                    if ("grep".equals(bin) && ("-f".equals(a) || "--file".equals(a) || a.startsWith("--file=")
                            || (a.startsWith("-") && !a.startsWith("--") && a.length() > 1 && a.indexOf('f') >= 0))) {
                        throw new IllegalArgumentException("Diblokir: `grep -f/--file` tidak diizinkan.");
                    }
                    if (("head".equals(bin) || "tail".equals(bin))
                            && ("-n".equals(a) || "-c".equals(a) || "--lines".equals(a) || "--bytes".equals(a))) {
                        expectCount = true;
                        continue;
                    }
                    if ("grep".equals(bin) && ("-e".equals(a) || "--regexp".equals(a))) {
                        expectPat = true;
                        continue;
                    }
                    if (a.startsWith("-")) continue;
                    nonFlagArgs++;
                    if ("grep".equals(bin) && nonFlagArgs == 1 && !a.startsWith("/")) continue;
                    sawPath = true;
                    boolean ok = !a.contains("..") && ("/data/local/tmp/geanz_ui.xml".equals(a)
                            || a.startsWith("/sdcard/")
                            || a.startsWith("/storage/emulated/0/")
                            || a.startsWith("/data/local/tmp/geanz_"));
                    if (!ok) {
                        throw new IllegalArgumentException("Diblokir: pembacaan file hanya diizinkan pada penyimpanan pengguna / temp GEANZ.");
                    }
                }
                if (expectCount || expectPat || !sawPath) {
                    throw new IllegalArgumentException("Diblokir: argumen file tidak lengkap.");
                }
                break;
            }
            case "find": {
                boolean sawRoot = false;
                for (int i = 1; i < argv.size(); i++) {
                    String a = argv.get(i);
                    String low = a.toLowerCase(Locale.ROOT);
                    if ("-exec".equals(low) || "-execdir".equals(low) || "-ok".equals(low) || "-okdir".equals(low)
                            || "-delete".equals(low) || "-fls".equals(low) || low.startsWith("-fprint")) {
                        throw new IllegalArgumentException("Diblokir: flag `" + a + "` pada `find` tidak diizinkan.");
                    }
                    if (a.startsWith("/")) {
                        if (a.contains("..") || (!a.startsWith("/sdcard/") && !"/sdcard".equals(a)
                                && !a.startsWith("/storage/emulated/0/") && !"/storage/emulated/0".equals(a))) {
                            throw new IllegalArgumentException("Diblokir: `find` hanya diizinkan di penyimpanan pengguna.");
                        }
                        sawRoot = true;
                    } else if (a.contains("..")) {
                        throw new IllegalArgumentException("Diblokir: path traversal pada `find` ditolak.");
                    }
                }
                if (!sawRoot) {
                    throw new IllegalArgumentException("Diblokir: `find` wajib menyertakan root penyimpanan pengguna.");
                }
                break;
            }
            case "content": {
                String sub = argv.size() > 1 ? argv.get(1) : "";
                if (!"query".equalsIgnoreCase(sub)) {
                    throw new IllegalArgumentException("Diblokir: `content` hanya mengizinkan operasi baca `query`.");
                }
                break;
            }
            case "cmd": {
                String svc = argv.size() > 1 ? argv.get(1) : "";
                if (!ALLOWED_CMD_SERVICES.contains(svc)) {
                    throw new IllegalArgumentException("Diblokir: layanan `cmd " + svc + "` tidak masuk allowlist.");
                }
                break;
            }
            case "rm": {
                boolean hasRecursive = false;
                boolean hasTarget = false;
                for (int i = 1; i < argv.size(); i++) {
                    String a = argv.get(i);
                    if (a.startsWith("-") && (a.contains("r") || a.contains("R"))) {
                        hasRecursive = true;
                    } else if (!a.startsWith("-")) {
                        hasTarget = true;
                    }
                }
                if (!hasTarget) {
                    throw new IllegalArgumentException("Diblokir: `rm` membutuhkan target file.");
                }
                for (int i = 1; i < argv.size(); i++) {
                    String a = argv.get(i);
                    if (a.startsWith("-")) continue;
                    if (a.contains("..")) {
                        throw new IllegalArgumentException("Diblokir: path traversal `..` pada `rm` ditolak.");
                    }
                    boolean okTmp = a.startsWith("/data/local/tmp/geanz_");
                    boolean okCache = a.startsWith("/sdcard/Android/data/id.geanz.assistant/cache/");
                    boolean okUserFile = !hasRecursive
                            && (a.startsWith("/sdcard/") || a.startsWith("/storage/emulated/0/"));
                    if (!okTmp && !okCache && !okUserFile) {
                        throw new IllegalArgumentException("Diblokir: `rm` dibatasi ke file non-rekursif pengguna/cache GEANZ.");
                    }
                }
                break;
            }
            case "mkdir":
                for (int i = 1; i < argv.size(); i++) {
                    String a = argv.get(i);
                    if (a.startsWith("-")) continue;
                    if ((!a.startsWith("/sdcard/") && !a.startsWith("/storage/emulated/0/")) || a.contains("..")) {
                        throw new IllegalArgumentException("Diblokir: `mkdir` hanya diizinkan di penyimpanan pengguna.");
                    }
                }
                break;
            case "mv":
            case "cp":
                if (argv.size() < 3) {
                    throw new IllegalArgumentException("Diblokir: argumen `" + bin + "` tidak lengkap.");
                }
                for (int i = 1; i < argv.size(); i++) {
                    String a = argv.get(i);
                    if (a.startsWith("-")) continue;
                    if ((!a.startsWith("/sdcard/") && !a.startsWith("/storage/emulated/0/")) || a.contains("..")) {
                        throw new IllegalArgumentException("Diblokir: `" + bin + "` hanya diizinkan di dalam penyimpanan pengguna.");
                    }
                }
                break;
            case "dumpsys":
                if (argv.size() >= 2 && !ALLOWED_DUMPSYS_SERVICES.contains(argv.get(1))) {
                    throw new IllegalArgumentException("Diblokir: layanan dumpsys '" + argv.get(1) + "' tidak diizinkan.");
                }
                break;
            case "svc":
                if (argv.size() < 3 || (!"wifi".equals(argv.get(1))
                        && !"data".equals(argv.get(1))
                        && !"bluetooth".equals(argv.get(1))
                        && !"nfc".equals(argv.get(1))
                        && !"power".equals(argv.get(1)))) {
                    throw new IllegalArgumentException("Diblokir: subperintah `svc` tidak diizinkan.");
                }
                break;
            case "pm":
                if (argv.size() < 2 || (!"grant".equals(argv.get(1))
                        && !"trim-caches".equals(argv.get(1))
                        && !"list".equals(argv.get(1))
                        && !"path".equals(argv.get(1)))) {
                    throw new IllegalArgumentException("Diblokir: subperintah `pm` tidak diizinkan.");
                }
                break;
            case "am":
                if (argv.size() < 2 || (!"force-stop".equals(argv.get(1))
                        && !"kill-all".equals(argv.get(1))
                        && !"start".equals(argv.get(1)))) {
                    throw new IllegalArgumentException("Diblokir: subperintah `am` tidak diizinkan.");
                }
                break;
            case "settings":
                if (argv.size() < 4 || (!"get".equals(argv.get(1)) && !"put".equals(argv.get(1)))) {
                    throw new IllegalArgumentException("Diblokir: subperintah `settings` hanya mendukung get/put.");
                }
                break;
            default:
                break;
        }
    }

    private static boolean hasDisallowedShellMeta(String cmd) {
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaped = false;
        for (int i = 0; i < cmd.length(); i++) {
            char c = cmd.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\' && !inSingle) {
                escaped = true;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                continue;
            }
            if (!inSingle) {
                if (c == '`' || (c == '$' && i + 1 < cmd.length() && cmd.charAt(i + 1) == '(')) {
                    return true;
                }
            }
            if (!inSingle && !inDouble) {
                if (c == '&' || c == '|' || c == '>' || c == '<') {
                    return true;
                }
            }
        }
        return inSingle || inDouble;
    }

    private static List<String> splitUnquotedSemicolon(String cmd) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaped = false;
        for (int i = 0; i < cmd.length(); i++) {
            char c = cmd.charAt(i);
            if (escaped) {
                cur.append(c);
                escaped = false;
                continue;
            }
            if (c == '\\' && !inSingle) {
                cur.append(c);
                escaped = true;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                cur.append(c);
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                cur.append(c);
                continue;
            }
            if (c == ';' && !inSingle && !inDouble) {
                String trimmed = cur.toString().trim();
                if (!trimmed.isEmpty()) out.add(trimmed);
                cur.setLength(0);
                continue;
            }
            cur.append(c);
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) out.add(tail);
        return out;
    }

    private static List<String> splitShellWords(String step) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaped = false;
        boolean hasToken = false;
        for (int i = 0; i < step.length(); i++) {
            char c = step.charAt(i);
            if (escaped) {
                cur.append(c);
                escaped = false;
                hasToken = true;
                continue;
            }
            if (c == '\\' && !inSingle) {
                escaped = true;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                hasToken = true;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                hasToken = true;
                continue;
            }
            if (Character.isWhitespace(c) && !inSingle && !inDouble) {
                if (hasToken) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    hasToken = false;
                }
            } else {
                cur.append(c);
                hasToken = true;
            }
        }
        if (hasToken) {
            out.add(cur.toString());
        }
        return out;
    }
}
