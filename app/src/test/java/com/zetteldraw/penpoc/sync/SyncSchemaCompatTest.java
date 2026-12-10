package com.zetteldraw.penpoc.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Pins wire negotiation: Room 5 ↔ deployed server 4 is compatible; other gaps are not. */
public class SyncSchemaCompatTest {
    @Test
    public void room5CanSpeakServer4() {
        assertTrue(SyncSchemaCompat.canSyncWith(5, 4));
        assertEquals(4, SyncSchemaCompat.wireSchema(5, 4));
    }

    @Test
    public void equalSchemasPassThrough() {
        assertTrue(SyncSchemaCompat.canSyncWith(4, 4));
        assertTrue(SyncSchemaCompat.canSyncWith(5, 5));
        assertEquals(5, SyncSchemaCompat.wireSchema(5, 5));
    }

    @Test
    public void serverAheadOrUnknownGapIsIncompatible() {
        assertFalse(SyncSchemaCompat.canSyncWith(4, 5));
        assertFalse(SyncSchemaCompat.canSyncWith(5, 3));
        assertFalse(SyncSchemaCompat.canSyncWith(5, 6));
        assertEquals(5, SyncSchemaCompat.wireSchema(5, 6));
    }
}
