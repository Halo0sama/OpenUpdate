package io.github.opensourceupdater;

import static org.junit.Assert.*;
import org.junit.Test;

public class ReverseLookupTest {
    @Test public void acceptsOnlyOrganizationRepositories() {
        assertEquals("org.example.app", Discovery.moduleId("Xposed-Modules-Repo/org.example.app"));
        assertEquals("org.example.app", Discovery.moduleId("https://github.com/Xposed-Modules-Repo/org.example.app"));
        assertNull(Discovery.moduleId("https://github.com/example/org.example.app"));
        assertNull(Discovery.moduleId("Xposed-Modules-Repo/org.example.app/releases"));
        assertNull(Discovery.moduleId("Xposed-Modules-Repo/org..app"));
    }

    @Test public void usesDistinctiveLabelTokensOnly() {
        assertEquals("rivernotes", ReverseLookup.keyword("com.river_notes.client", "River Notes"));
        assertEquals("", ReverseLookup.keyword("org.example.client", "Android Client"));
        assertEquals("", ReverseLookup.keyword("com.test+OR", "testOR"));
    }
}
