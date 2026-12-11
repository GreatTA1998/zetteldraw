package com.zetteldraw.penpoc.sync;

import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public final class SyncDiagParseTest {
    @Test
    public void parseErrorExtractsPathStatusHash() throws Exception {
        JSONObject err = SyncDiag.parseError(new IOException(
                "GET /sync/blob/7d82877fa607ee510dfbf086d66b63423fdfd0d00ec971895017794e80dce765 -> 404: missing"));
        assertNotNull(err);
        assertEquals("/sync/blob/7d82877fa607ee510dfbf086d66b63423fdfd0d00ec971895017794e80dce765",
                err.getString("path"));
        assertEquals(404, err.getInt("status"));
        assertEquals("7d82877fa607ee510dfbf086d66b63423fdfd0d00ec971895017794e80dce765",
                err.getString("hash"));
        assertTrue(err.getString("message").contains("404"));
    }
}
