package id.geanz.assistant.core;

import org.junit.Test;

import static org.junit.Assert.*;

public class ShizukuUiTreeTest {

    private static final String SAMPLE_XML =
            "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>"
            + "<hierarchy rotation=\"0\">"
            + "<node index=\"0\" text=\"\" resource-id=\"\" class=\"android.widget.FrameLayout\" package=\"com.android.settings\" content-desc=\"\" clickable=\"false\" editable=\"false\" scrollable=\"false\" bounds=\"[0,0][1080,2400]\">"
            + "<node index=\"1\" text=\"Cari\" resource-id=\"search\" class=\"android.widget.EditText\" package=\"com.android.settings\" content-desc=\"Kotak cari\" clickable=\"true\" editable=\"true\" scrollable=\"false\" bounds=\"[48,220][1032,340]\" />"
            + "<node index=\"2\" text=\"Suara &amp; getaran\" resource-id=\"\" class=\"android.widget.TextView\" package=\"com.android.settings\" content-desc=\"\" clickable=\"true\" editable=\"false\" scrollable=\"false\" bounds=\"[60,1100][1020,1240]\" />"
            + "<node index=\"3\" text=\"Tentang perangkat\" resource-id=\"about\" class=\"android.widget.TextView\" package=\"com.android.settings\" content-desc=\"\" clickable=\"true\" editable=\"false\" scrollable=\"false\" bounds=\"[60,1800][1020,1940]\" />"
            + "</node></hierarchy>";

    @Test
    public void parsesCompactTreeAndPackageFromUiautomatorXml() {
        ShizukuUiTree.DumpResult res = ShizukuUiTree.parse(SAMPLE_XML, 4000);
        assertEquals("com.android.settings", res.activePackage);
        assertTrue(res.compactTree.contains("Pkg=com.android.settings"));
        assertTrue(res.compactTree.contains("text=\"Suara & getaran\""));
        assertTrue(res.compactTree.contains("text=\"Tentang perangkat\""));
        assertTrue(res.compactTree.contains("@(540,1870)"));
        assertEquals(3, res.nodes.size());
    }

    @Test
    public void resolvesExactAndPartialTapCoordinatesAndEditableCenter() {
        ShizukuUiTree.DumpResult res = ShizukuUiTree.parse(SAMPLE_XML, 4000);
        int[] aboutPt = ShizukuUiTree.findCenterByTextOrDesc(res.nodes, "Tentang perangkat");
        assertNotNull(aboutPt);
        assertEquals(540, aboutPt[0]);
        assertEquals(1870, aboutPt[1]);

        int[] soundPt = ShizukuUiTree.findCenterByTextOrDesc(res.nodes, "getaran");
        assertNotNull(soundPt);
        assertEquals(540, soundPt[0]);
        assertEquals(1170, soundPt[1]);

        int[] editPt = ShizukuUiTree.findEditableCenter(res.nodes, "Cari");
        assertNotNull(editPt);
        assertEquals(540, editPt[0]);
        assertEquals(280, editPt[1]);

        assertNull(ShizukuUiTree.findCenterByTextOrDesc(res.nodes, "MenuTidakAda"));
    }

    @Test
    public void handlesEmptyOrMalformedXmlGracefully() {
        ShizukuUiTree.DumpResult empty = ShizukuUiTree.parse("", 4000);
        assertEquals("", empty.activePackage);
        assertEquals("", empty.compactTree);
        assertTrue(empty.nodes.isEmpty());
    }
}
