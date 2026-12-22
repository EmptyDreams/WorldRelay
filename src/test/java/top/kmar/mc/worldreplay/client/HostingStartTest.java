package top.kmar.mc.worldreplay.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static top.kmar.mc.worldreplay.client.HostingStart.Action.*;

class HostingStartTest {
    @Test
    void onlyPlayableTimeCountsAndPublicationWaitsForReply() {
        var start = new HostingStart(true);
        assertEquals(WAIT, start.tick(0, false));
        assertEquals(WAIT, start.tick(60_000, true));
        assertEquals(WAIT, start.tick(61_999, true));
        assertEquals(CONFIRM, start.tick(62_000, false));
        assertEquals(WAIT, start.tick(62_100, true));
        start.reply(62_200, false, true);
        assertEquals(WAIT, start.tick(62_449, true));
        assertEquals(CONFIRM, start.tick(62_450, true));
        start.reply(62_500, true, false);
        assertEquals(PUBLISH, start.tick(62_501, true));
        assertTrue(start.stopAndShouldUpload());
    }

    @Test
    void noReplyClosesLocallyAndLateAcknowledgementCannotEnableUpload() {
        var start = new HostingStart(true);
        start.tick(0, true);
        assertEquals(CONFIRM, start.tick(2000, true));
        assertEquals(WAIT, start.tick(6999, true));
        start.reply(7000, true, false);
        assertEquals(DISCONNECT, start.tick(7000, true));
        assertFalse(start.stopAndShouldUpload());
        start.reply(7001, true, false);
        assertFalse(start.stopAndShouldUpload());
    }

    @Test
    void earlyExitAndDefinitiveRejectionNeverUpload() {
        var start = new HostingStart(true);
        start.tick(0, true);
        assertFalse(start.stopAndShouldUpload());
        assertEquals(DISCONNECT, start.tick(2500, true));
        start = new HostingStart(true);
        start.tick(0, true);
        start.tick(2000, true);
        start.reply(2001, false, false);
        assertEquals(DISCONNECT, start.tick(2002, true));
        assertFalse(start.stopAndShouldUpload());
    }

    @Test
    void existingOwnershipIsNeverProvisional() {
        var start = new HostingStart(false);
        assertEquals(PUBLISH, start.tick(0, true));
        assertTrue(start.stopAndShouldUpload());
    }
}
