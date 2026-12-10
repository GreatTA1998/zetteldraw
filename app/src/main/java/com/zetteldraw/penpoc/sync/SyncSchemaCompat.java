package com.zetteldraw.penpoc.sync;

/**
 * Room schema may be ahead of the deployed sync server. Wire negotiation
 * speaks the server's dialect when the gap is known-compatible; otherwise
 * {@link SyncClient.SchemaMismatch} stands (real upgrade required).
 *
 * <p>Today: Room 5 = schema 4 + local {@code notebooks.archived}. Deployed
 * sync is still 4 (migration {@code 0005} not on Render yet). Extra JSON
 * fields are ignored by schema-4 validate, so push/pull stays safe; Archive
 * stays device-local until the server reaches 5.
 */
public final class SyncSchemaCompat {
    private SyncSchemaCompat() {
    }

    /** True when this app can sync with {@code serverSchema} (possibly negotiated down). */
    public static boolean canSyncWith(int roomSchema, int serverSchema) {
        if (serverSchema == roomSchema) {
            return true;
        }
        // Client ahead only by archived (v5) while server still on page_links (v4).
        return roomSchema == 5 && serverSchema == 4;
    }

    /**
     * Schema number for {@code X-Zetteldraw-Schema} / push {@code schema_version}.
     * Equals {@code serverSchema} when negotiating down; otherwise {@code roomSchema}.
     */
    public static int wireSchema(int roomSchema, int serverSchema) {
        if (!canSyncWith(roomSchema, serverSchema)) {
            return roomSchema;
        }
        return serverSchema;
    }
}
