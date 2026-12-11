package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.io.IOException;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 401/403 mapping for Google session vs not_live_writer. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = android.app.Application.class)
public class SyncClientAuthTest {
    @Test
    public void unauthorizedMapsToSessionExpired() throws Exception {
        try {
            SyncClient.throwIfAuthOrSchema(401, "{\"error\":\"unauthorized\"}");
            fail("expected SessionExpired");
        } catch (SyncClient.SessionExpired e) {
            assertEquals("Sign-in expired", e.getMessage());
        }
        try {
            SyncClient.throwIfAuthOrSchema(403, "{}");
            fail("expected SessionExpired");
        } catch (SyncClient.SessionExpired ignored) {
        }
    }

    @Test
    public void notLiveWriterStaysNotLiveWriter() throws Exception {
        try {
            SyncClient.throwIfAuthOrSchema(
                    403, "{\"error\":\"not_live_writer\",\"message\":\"hand off first\"}");
            fail("expected NotLiveWriter");
        } catch (SyncClient.NotLiveWriter e) {
            assertEquals("hand off first", e.serverMessage);
        }
    }

    @Test
    public void schemaMismatchOn409() throws Exception {
        try {
            SyncClient.throwIfAuthOrSchema(409, "{\"server_schema\":9}");
            fail("expected SchemaMismatch");
        } catch (SyncClient.SchemaMismatch e) {
            assertEquals(9, e.serverVersion);
        }
    }

    @Test
    public void otherStatusesPass() throws IOException {
        SyncClient.throwIfAuthOrSchema(200, "{}");
        SyncClient.throwIfAuthOrSchema(404, "missing");
    }
}
