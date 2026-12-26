package io.github.opensourceupdater;

import org.junit.Test;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;

public class EmbeddedProjectsTest {
    private List<String> scan(String text) throws Exception {
        var apk = Files.createTempFile("projects", ".apk");
        try {
            try (var out = new ZipOutputStream(Files.newOutputStream(apk))) {
                out.putNextEntry(new ZipEntry("classes2.dex"));
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            return EmbeddedProjects.scan(apk.toString(), "org.studio.river_notes", "River Notes");
        } finally {
            Files.deleteIfExists(apk);
        }
    }

    @Test public void unrelatedDependenciesAreIgnored() throws Exception {
        assertEquals(List.of(), scan("https://github.com/other/common/releases/latest "
                + "https://github.com/android/tools"));
    }

    @Test public void linksAcrossBuffersArePreserved() throws Exception {
        for (int offset : new int[]{65530, 65572, 65762, 65785}) {
            assertEquals(List.of("team/River-Notes"), scan(" ".repeat(offset)
                    + "https://api.github.com/repos/team/River-Notes/releases/latest"));
        }
    }

    @Test public void rankedResultsAreBoundedAndDeduplicated() throws Exception {
        assertEquals(List.of("team/RiverNotes", "team/RiverNotes-Android"), scan(
                "https://github.com/studio/library "
                + "https://github.com/team/RiverNotes-Android "
                + "https://github.com/team/RiverNotes.git "
                + "https://github.com/team/RiverNotes/releases/latest"));
    }

    @Test public void releaseRepositoryStaysInShortlistAfterUpdate() throws Exception {
        assertEquals(List.of("team/RiverNotes-release", "team/RiverNotes"), scan(
                "https://github.com/team/RiverNotes https://github.com/team/RiverNotes-plugin "
                + "https://github.com/team/RiverNotes-release"));
    }
}
