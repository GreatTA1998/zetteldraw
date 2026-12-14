package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.zetteldraw.penpoc.BuildConfig;

import org.junit.Test;

/**
 * Tip and Play builds must bake the public Google Web client id and sync URL
 * even when {@code -Pzetteldraw.googleWebClientId} / {@code -Pzetteldraw.syncUrl}
 * are omitted.
 */
public class GoogleWebClientIdBuildConfigTest {
    @Test
    public void googleWebClientIdIsBaked() {
        assertFalse(BuildConfig.GOOGLE_WEB_CLIENT_ID == null || BuildConfig.GOOGLE_WEB_CLIENT_ID.isEmpty());
        assertTrue(BuildConfig.GOOGLE_WEB_CLIENT_ID.endsWith(".apps.googleusercontent.com"));
    }

    @Test
    public void syncUrlIsBakedHttps() {
        assertFalse(BuildConfig.SYNC_URL == null || BuildConfig.SYNC_URL.isEmpty());
        assertTrue(BuildConfig.SYNC_URL.startsWith("https://"));
        assertTrue(BuildConfig.SYNC_URL.equals("https://zetteldraw.com"));
    }
}
