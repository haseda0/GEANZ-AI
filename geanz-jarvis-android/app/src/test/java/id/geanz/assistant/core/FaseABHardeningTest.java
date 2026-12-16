package id.geanz.assistant.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * TDD regression tests for Fase A & B security, protocol, UI-tree, memory, and loop hardening.
 */
public class FaseABHardeningTest {

    @Test
    public void escapeJsonEscapesHtmlAndUnicodeLineSeparators() {
        String raw = "line1\u2028line2\u2029<script>alert(1)</script>";
        String escaped = LlmProtocol.escapeJson(raw);
        assertFalse("U+2028 must be escaped", escaped.contains("\u2028"));
        assertFalse("U+2029 must be escaped", escaped.contains("\u2029"));
        assertFalse("Angle bracket < must be escaped", escaped.contains("<"));
        assertFalse("Angle bracket > must be escaped", escaped.contains(">"));
        assertTrue(escaped.contains("\\u2028"));
        assertTrue(escaped.contains("\\u2029"));
        assertTrue(escaped.contains("\\u003c"));
        assertTrue(escaped.contains("\\u003e"));
    }

    @Test
    public void shizukuUiTreeHandlesRightAngleBracketInTextAndPrefersClickable() {
        String xml = "<hierarchy rotation=\"0\">"
                + "<node index=\"0\" text=\"Next > Continue\" content-desc=\"\" class=\"android.widget.Button\" "
                + "package=\"com.demo.app\" clickable=\"true\" editable=\"false\" scrollable=\"false\" "
                + "checkable=\"false\" checked=\"false\" bounds=\"[100,200][300,280]\" />"
                + "<node index=\"1\" text=\"Bayar Sekarang\" content-desc=\"\" class=\"android.widget.TextView\" "
                + "package=\"com.demo.app\" clickable=\"false\" editable=\"false\" scrollable=\"false\" "
                + "checkable=\"false\" checked=\"false\" bounds=\"[50,50][150,90]\" />"
                + "<node index=\"2\" text=\"Bayar Sekarang\" content-desc=\"Tombol Bayar\" class=\"android.widget.Button\" "
                + "package=\"com.demo.app\" clickable=\"true\" editable=\"false\" scrollable=\"false\" "
                + "checkable=\"false\" checked=\"false\" bounds=\"[200,500][400,580]\" />"
                + "</hierarchy>";

        ShizukuUiTree.DumpResult dump = ShizukuUiTree.parse(xml, 4000);
        assertEquals("com.demo.app", dump.activePackage);
        assertEquals(3, dump.nodes.size());
        assertEquals("Next > Continue", dump.nodes.get(0).text);

        int[] bayarCenter = ShizukuUiTree.findCenterByTextOrDesc(dump.nodes, "bayar sekarang");
        assertEquals(300, bayarCenter[0]);
        assertEquals(540, bayarCenter[1]);
    }

    @Test
    public void skillMemorySkipsZeroOverlapIrrelevantLessonsInGuidance() {
        AgentSkillMemory.LessonEntry unrelated = new AgentSkillMemory.LessonEntry(
                10L,
                "tip",
                "",
                "atur kecerahan layar malam",
                "",
                "",
                "UNIQUE_UNRELATED_SLIDER_TIP",
                2
        );
        AgentSkillMemory.LessonEntry matched = new AgentSkillMemory.LessonEntry(
                11L,
                "reflexion",
                "com.bank.id",
                "klik tombol konfirmasi transfer",
                "tap_xy|500,500",
                "overlay menutupi tombol",
                "scroll ke bawah sebelum klik konfirmasi",
                3
        );
        String guidance = AgentSkillMemory.buildPromptGuidance(
                "konfirmasi transfer rekening",
                "com.bank.id",
                Arrays.asList(unrelated, matched),
                Collections.emptyList()
        );
        assertTrue("Matched lesson must be included", guidance.contains("scroll ke bawah sebelum klik konfirmasi"));
        assertFalse("Zero-overlap unrelated generic tip must not pollute prompt",
                guidance.contains("UNIQUE_UNRELATED_SLIDER_TIP"));
    }

    @Test
    public void progressTrackerDetectsAlternatingStagnantActionsOnEmptyTree() {
        AgentLoopEngine.ProgressTracker tracker = new AgentLoopEngine.ProgressTracker();
        tracker.record("com.game.fps", "", "scroll|down", true, 0);
        tracker.record("com.game.fps", "", "scroll|up", true, 0);
        tracker.record("com.game.fps", "", "scroll|down", true, 0);
        AgentLoopEngine.LoopCheck chk = tracker.record("com.game.fps", "", "scroll|up", true, 0);
        assertTrue("Repeated stagnant empty-tree actions must raise loopWarning", chk.loopWarning);
    }

    @Test
    public void shellCommandPolicyRejectsInjectionAndAllowsDiscreteCommands() {
        assertEquals(null, ShellCommandPolicy.validate("input tap 540 1200"));
        assertEquals(null, ShellCommandPolicy.validate("settings put system screen_brightness_mode 0; settings put system screen_brightness 180"));
        assertEquals(null, ShellCommandPolicy.validate("uiautomator dump --compressed /data/local/tmp/geanz_ui.xml"));
        assertEquals(null, ShellCommandPolicy.validate("uiautomator dump /data/local/tmp/geanz_ui.xml"));
        assertEquals(null, ShellCommandPolicy.validate("cat /data/local/tmp/geanz_ui.xml"));
        assertEquals(null, ShellCommandPolicy.validate("rm -f /data/local/tmp/geanz_ui.xml"));
        assertEquals(null, ShellCommandPolicy.validate("dumpsys activity activities"));
        assertEquals(null, ShellCommandPolicy.validate("dumpsys window windows"));
        assertEquals(null, ShellCommandPolicy.validate("svc wifi enable"));
        assertEquals(null, ShellCommandPolicy.validate("svc data disable"));
        assertEquals(null, ShellCommandPolicy.validate("cmd bluetooth_manager enable"));
        assertEquals(null, ShellCommandPolicy.validate("cmd appops set id.geanz.assistant SYSTEM_ALERT_WINDOW allow"));
        assertEquals(null, ShellCommandPolicy.validate("settings get secure enabled_accessibility_services"));
        assertEquals(null, ShellCommandPolicy.validate("cat /sdcard/catatan.txt"));
        assertEquals(null, ShellCommandPolicy.validate("head -n 20 /sdcard/Download/log.txt"));
        assertEquals(null, ShellCommandPolicy.validate("tail -n 30 /storage/emulated/0/Documents/note.md"));
        assertEquals(null, ShellCommandPolicy.validate("find /sdcard/Download -maxdepth 3"));
        assertEquals(null, ShellCommandPolicy.validate("cp /sdcard/Download/a.txt /sdcard/Documents/a.txt"));
        assertEquals(null, ShellCommandPolicy.validate("rm -f /sdcard/Download/tmp.txt"));
        assertEquals(null, ShellCommandPolicy.validate("content query --uri content://contacts/phones"));

        assertFalse("Must block semicolon chaining with arbitrary binary", ShellCommandPolicy.validate("input tap 1 2; cat /etc/passwd") == null);
        assertFalse("Must block traversal in cat", ShellCommandPolicy.validate("cat /sdcard/../etc/passwd") == null);
        assertFalse("Must block unknown dumpsys service", ShellCommandPolicy.validate("dumpsys secret_service") == null);
        assertFalse("Must block && subshell injection", ShellCommandPolicy.validate("input tap 1 2 && id") == null);
        assertFalse("Must block pipe injection", ShellCommandPolicy.validate("dumpsys activity | grep foo") == null);
        assertFalse("Must block backtick command substitution", ShellCommandPolicy.validate("input text `id`") == null);
        assertFalse("Must block shell binary sh", ShellCommandPolicy.validate("sh -c id") == null);
        assertFalse("Must block arbitrary rm outside cache/tmp", ShellCommandPolicy.validate("rm -rf /sdcard/DCIM") == null);
    }

    @Test
    public void intentRouterRoutesOwnerDataAndFileCommands() {
        IntentRouter.Route rRead = IntentRouter.route("baca file /sdcard/Download/catatan.txt");
        assertEquals("read_phone_file", rRead.tool);
        assertEquals("/sdcard/Download/catatan.txt", rRead.arg);

        IntentRouter.Route rSearch = IntentRouter.route("cari file laporan pdf");
        assertEquals("search_phone_files", rSearch.tool);
        assertEquals("laporan pdf", rSearch.arg);

        IntentRouter.Route rSms = IntentRouter.route("cek sms bca");
        assertEquals("read_phone_data", rSms.tool);
        assertEquals("sms|bca", rSms.arg);

        IntentRouter.Route rContacts = IntentRouter.route("lihat kontak budi");
        assertEquals("read_phone_data", rContacts.tool);
        assertEquals("contacts|budi", rContacts.arg);

        IntentRouter.Route rShiz = IntentRouter.route("aktifin shizuku dong");
        assertEquals("check_shizuku", rShiz.tool);

        IntentRouter.Route rGame = IntentRouter.route("mainin gamenya sekarang");
        assertEquals("game_coach_play", rGame.tool);
    }

    @Test
    public void agentLoopEngineAcceptsArrayAndAliasActionKeys() {
        AgentLoopEngine.AgentDecision dArr = AgentLoopEngine.parseDecision(
                "[{\"type\":\"move_aim\",\"rx\":180,\"ry\":740,\"rx2\":180,\"ry2\":560,\"rx3\":650,\"ry3\":500,\"rx4\":720,\"ry4\":490}]"
        );
        assertTrue(dArr.valid);
        assertEquals(1, dArr.actions.size());
        assertEquals("move_aim", dArr.actions.get(0).action);

        AgentLoopEngine.AgentDecision dSteps = AgentLoopEngine.parseDecision(
                "{\"steps\":[{\"cmd\":\"back\",\"reason\":\"kembali\"}]}"
        );
        assertTrue(dSteps.valid);
        assertEquals("back", dSteps.actions.get(0).action);
    }

    @Test
    public void agentLoopEngineTreatsUnsetZeroCoordinatesAsInvalidWhenNormalizedAbsent() {
        AgentLoopEngine.AgentDecision dec = AgentLoopEngine.parseDecision(
                "{\"action\":\"move_aim\",\"x\":0,\"y\":0,\"x2\":0,\"y2\":0,\"rx\":-1,\"ry\":-1,\"rx2\":-1,\"ry2\":-1}"
        );
        assertTrue(dec.valid);
        int[] p1 = AgentLoopEngine.resolvePrimaryPoint(dec.actions.get(0), 2400, 1080);
        int[] p2 = AgentLoopEngine.resolveEndPoint(dec.actions.get(0), 2400, 1080);
        assertEquals(-1, p1[0]);
        assertEquals(-1, p1[1]);
        assertEquals(-1, p2[0]);
        assertEquals(-1, p2[1]);
    }

    @Test
    public void llmProtocolRejectsPrivateHttpsAndSsrfTargets() {
        assertFalse(LlmProtocol.isAllowedPublicHttpsUrl("http://api.openai.com/v1"));
        assertFalse(LlmProtocol.isAllowedPublicHttpsUrl("https://127.0.0.1:8080/v1"));
        assertFalse(LlmProtocol.isAllowedPublicHttpsUrl("https://192.168.1.5/v1"));
        assertFalse(LlmProtocol.isAllowedPublicHttpsUrl("https://[fd00::1]/v1"));
        assertFalse(LlmProtocol.isAllowedPublicHttpsUrl("https://user@api.openai.com/v1"));
        assertTrue(LlmProtocol.isAllowedPublicHttpsUrl("https://openrouter.ai/api/v1"));
    }

    @Test
    public void llmClientPreservesActiveModelCooldownOnPurge() {
        LlmClient client = new LlmClient();
        client.markModelCooldownForTest("keyA", "gemini-3.5-flash", 10_000L);
        client.purgeExpiredCooldowns(System.currentTimeMillis() + 1800L);
        assertTrue("Active 10s model 429 cooldown must not be wiped after 1.8s backoff",
                client.isModelCoolingForTest("keyA", "gemini-3.5-flash"));
        client.purgeExpiredCooldowns(System.currentTimeMillis() + 12_000L);
        assertFalse("Expired cooldown must be cleared once window elapses",
                client.isModelCoolingForTest("keyA", "gemini-3.5-flash"));
    }

    @Test
    public void nativeBridgeGracefulFallbackWorksWithoutSo() {
        assertTrue(NativeBridge.isAllowedAndroidShell("input tap 200 300"));
        assertFalse(NativeBridge.isAllowedAndroidShell("sh -c id"));
        assertTrue(NativeBridge.isAllowedPublicHttpsUrl("https://openrouter.ai/api/v1"));
        assertFalse(NativeBridge.isAllowedPublicHttpsUrl("http://127.0.0.1:8795/api/command"));
    }

    @Test
    public void remotePcHttpsRequiresMatchingSha256PinAndBlocksCleartext() throws Exception {
        File p12File = Files.createTempFile("geanz_tls_test_", ".p12").toFile();
        p12File.delete();
        try {
            String keytool = new File(System.getProperty("java.home"),
                    "bin" + File.separator + (System.getProperty("os.name", "").toLowerCase().contains("win")
                            ? "keytool.exe" : "keytool")).getAbsolutePath();
            ProcessBuilder pb = new ProcessBuilder(
                    keytool, "-genkeypair",
                    "-alias", "geanztest",
                    "-keyalg", "EC",
                    "-groupname", "secp256r1",
                    "-validity", "7",
                    "-storetype", "PKCS12",
                    "-keystore", p12File.getAbsolutePath(),
                    "-storepass", "changeit",
                    "-keypass", "changeit",
                    "-dname", "CN=localhost",
                    "-ext", "SAN=dns:localhost,ip:127.0.0.1"
            );
            Process genProc = pb.start();
            assertEquals("keytool must generate ECDSA P-256 test keystore", 0, genProc.waitFor());

            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (FileInputStream fis = new FileInputStream(p12File)) {
                ks.load(fis, "changeit".toCharArray());
            }
            X509Certificate cert = (X509Certificate) ks.getCertificate("geanztest");
            String expectedPin = LlmClient.extractLeafSha256Pin(cert);
            assertEquals(64, expectedPin.length());
            assertEquals(expectedPin, LlmClient.normalizeSha256Pin("sha256/" + expectedPin.toLowerCase()));

            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, "changeit".toCharArray());
            SSLContext srvCtx = SSLContext.getInstance("TLS");
            srvCtx.init(kmf.getKeyManagers(), null, null);

            try (SSLServerSocket srv = (SSLServerSocket) srvCtx.getServerSocketFactory()
                    .createServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
                int port = srv.getLocalPort();
                Thread serverThread = new Thread(() -> {
                    while (!srv.isClosed()) {
                        try (SSLSocket sock = (SSLSocket) srv.accept()) {
                            BufferedReader br = new BufferedReader(
                                    new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                            String reqLine = br.readLine();
                            if (reqLine == null) continue;
                            int contentLen = 0;
                            String line;
                            while ((line = br.readLine()) != null && !line.isEmpty()) {
                                if (line.toLowerCase().startsWith("content-length:")) {
                                    contentLen = Integer.parseInt(line.substring(15).trim());
                                }
                            }
                            if (contentLen > 0) {
                                char[] bodyBuf = new char[contentLen];
                                int read = 0;
                                while (read < contentLen) {
                                    int r = br.read(bodyBuf, read, contentLen - read);
                                    if (r < 0) break;
                                    read += r;
                                }
                            }
                            String jsonResp = reqLine.contains("/api/ping")
                                    ? "{\"ok\":true,\"service\":\"geanz-jarvis\",\"tls\":true}"
                                    : "{\"ok\":true,\"reply\":\"TLS PIN OK\",\"engine\":\"Laptop PC\",\"tool\":\"remote_pc\"}";
                            byte[] bytes = jsonResp.getBytes(StandardCharsets.UTF_8);
                            String httpResp = "HTTP/1.1 200 OK\r\n"
                                    + "Content-Type: application/json\r\n"
                                    + "Content-Length: " + bytes.length + "\r\n"
                                    + "Connection: close\r\n\r\n";
                            OutputStream os = sock.getOutputStream();
                            os.write(httpResp.getBytes(StandardCharsets.US_ASCII));
                            os.write(bytes);
                            os.flush();
                        } catch (Exception ignored) {
                            if (srv.isClosed()) break;
                        }
                    }
                });
                serverThread.setDaemon(true);
                serverThread.start();

                String httpsUrl = "https://127.0.0.1:" + port;
                String httpUrl = "http://127.0.0.1:" + port;
                LlmClient client = new LlmClient();

                // 1. Cleartext HTTP must be blocked before hitting wire
                LlmClient.ReplyResult httpRes = client.callRemotePc(httpUrl, "123456", "cek", "auto");
                assertFalse("Cleartext HTTP remote PC call must be rejected", httpRes.ok);
                assertFalse("Cleartext HTTP ping must fail", client.pingRemotePc(httpUrl));

                // 2. Empty pin must never blindly accept self-signed LAN certificate
                client.setRemoteTlsPin("");
                assertFalse("Empty pin must reject unpinned self-signed cert", client.pingRemotePc(httpsUrl));

                // 3. Mismatched 64-hex pin must reject connection
                client.setRemoteTlsPin("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA");
                assertFalse("Mismatched SHA-256 pin must fail TLS handshake", client.pingRemotePc(httpsUrl));

                // 4. Matching SHA-256 pin succeeds for both /api/ping and POST /api/command
                client.setRemoteTlsPin(expectedPin);
                assertTrue("Matching SHA-256 pin must succeed on HTTPS /api/ping (err=" + client.getLastRemoteError() + ")",
                        client.pingRemotePc(httpsUrl));
                LlmClient.ReplyResult okRes = client.callRemotePc(httpsUrl, "123456", "cek status", "auto");
                assertTrue("Matching SHA-256 pin must succeed on HTTPS /api/command: " + okRes.reply, okRes.ok);
                assertEquals("TLS PIN OK", okRes.reply);
            }
        } finally {
            if (p12File.exists()) p12File.delete();
        }
    }
}
