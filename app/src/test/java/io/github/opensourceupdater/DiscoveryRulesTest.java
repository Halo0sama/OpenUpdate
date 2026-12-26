package io.github.opensourceupdater;

import org.junit.Test;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import static org.junit.Assert.*;

public class DiscoveryRulesTest {
    @Test public void detectsVariantWithoutQueryInjection() {
        assertTrue(ReverseLookup.variant("org.demo.unofficialA"));
        assertFalse(ReverseLookup.variant("org.demo.application"));
        assertTrue(ReverseLookup.labelQuery("示例·客户端").contains("fork:true"));
        assertEquals("", ReverseLookup.labelQuery("demo\" OR in:name"));
    }

    @Test public void localizedTitleCanFallBackToDistinctPackageSuffix() {
        assertEquals("rivernotes", ReverseLookup.distinctiveSuffix("org.reader.RiverNotes"));
        assertEquals("", ReverseLookup.distinctiveSuffix("org.reader.android"));
        assertEquals("", ReverseLookup.distinctiveSuffix("org.reader.abc12345"));
        assertEquals("", ReverseLookup.distinctiveSuffix("org.reader..wrongname"));
    }

    @Test public void filterUnrelatedBulkHits() {
        assertEquals(3, ReverseLookup.affinity("org.example.rivernotes", "team/RiverNotes"));
        assertEquals(0, ReverseLookup.affinity("org.example.rivernotes", "team/RiverNotes-backup"));
        assertEquals(0, ReverseLookup.affinity("com.other.app", "team/RiverNotes"));
    }

    @Test public void preferExactPluginBuild() {
        String pkg = "org.reader.plugin.ink.r2.sdk33";
        String title = "Ink R2 SDK33";
        assertTrue(GitHub.assetAffinity("Ink.R2.SDK33.apk", pkg, title)
                > GitHub.assetAffinity("Ink.R1.SDK30.apk", pkg, title));
    }

    @Test public void selectLatestStableAndroidSection() {
        String prefix = "<section id=\"release-x\"><a href=\"/owner/project/releases/tag/";
        String page = prefix + "ios-v3\">iOS</a></section>" + prefix + "android-v3\">Pre-release</a></section>"
                + prefix + "android-v2\">Stable</a></section>" + prefix + "android-v1\">Old</a></section>";
        assertTrue(GitHub.androidSection(page).contains("android-v2"));
        assertNull(GitHub.androidSection(prefix + "android-v4-rc1\">RC</a></section>"));
    }

    private static byte[] field(byte[] data) {
        return ByteBuffer.allocate(data.length + 4).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(data.length).put(data).array();
    }

    @Test public void readOnlyLeafAndRejectBadLength() {
        byte[] certificate = {4, 2, 7};
        byte[] chain = field(field(certificate));
        byte[] signed = ByteBuffer.allocate(4 + chain.length).putInt(0).put(chain).array();
        byte[] value = field(field(field(signed)));
        int size = value.length + 44;
        byte[] block = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(size-8).putLong(value.length+4).putInt(0x7109871a).put(value)
                .putLong(size-8).put("APK Sig Block 42".getBytes(StandardCharsets.US_ASCII)).array();
        assertEquals(Set.of(Crypto.hex(Crypto.sha256().digest(certificate))), SigningHint.certificates(block));
        block[15] = 127;
        assertTrue(SigningHint.certificates(block).isEmpty());
        assertTrue(SigningHint.certificates(new byte[0]).isEmpty());
    }
}
