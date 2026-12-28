/*
 * Copyright 2026 Bada contributors.
 * Portions Copyright (c) 2026 namedrop-re contributors (MIT, see airdrop-protocol/LICENSE-namedrop-re-public).
 *
 * SPDX-License-Identifier: GPL-3.0-or-later AND MIT
 */
package dev.bluehouse.bada.airdrop;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;

/**
 * The NFC half of a tap, as the reader. An iPhone that heard our frame (see {@link #tapFrame}) acts as a card with
 * Apple's `com.apple.boop` applet, and we play the part of an iPhone that is sharing a file:
 *
 * <pre>
 * touch 1   SELECT boop                       -> A503CE0101 9000
 *           GET DATA 0103 (our ServerInfo)    -> its ServerInfo 9000
 *           GET DATA 0103 (our capabilities)  -> {1: n, 2: session} 6A88   (a redirect, not an error)
 * touch 2   SELECT boop                       -> A503CE0101 9000
 *           GET DATA 0104 ({4: session})      -> 9000
 * </pre>
 *
 * Between the two the link has to drop; the iPhone stays a card for about a second. Both messages are CBOR. Ours
 * carries the public key and the iPhone's carries the name it will announce itself under on Wi-Fi.
 *
 * One instance per send. Not thread-safe: Android delivers one tag at a time.
 */
public final class SnapReader {

    /** One ISO-DEP exchange. Throws when the phones move apart. */
    public interface Link {
        byte[] transceive(byte[] apdu) throws Exception;
    }

    public enum Outcome {
        /** Not an iPhone that is ready to receive. */
        NOT_SNAP,
        /** Touch 1 is done: drop the link and poll again at once. */
        REDIRECTED,
        /** Touch 2 is done: the iPhone now listens as {@link #peerUuid}. */
        COMPLETE,
        /** The link broke or the iPhone refused; the next touch starts over. */
        FAILED,
    }

    /** How long a redirect can still be resumed. A real iPhone reader is back within a second. */
    public static final long RESUME_WINDOW_MS = 1500;

    static final String LABEL = "com.apple.airdrop.sharesheet";
    private static final String VERSION = "1.1";
    private static final byte[] BOOP_AID = {
        (byte) 0xA0, 0x00, 0x00, 0x08, 0x58, 0x04, 0x4F, 0x53, 0x45, 0x2E, 0x43, 0x48, 0x2E, 0x01};
    private static final byte[] SELECTED = {(byte) 0xA5, 0x03, (byte) 0xCE, 0x01, 0x01, (byte) 0x90, 0x00};
    private static final byte[] FRAME_HEADER = {0x6A, 0x02, (byte) 0x89, 0x05, 0x00, 0x01, 0x00, 0x01};
    private static final long APPLE_EPOCH_UNIX_S = 978_307_200L;
    /** key 3 of the ServerInfo map: map(6), key 0, bytes(4). Every field after it sits at a fixed offset. */
    private static final byte[] SERVER_MAP = {(byte) 0xA6, 0x00, 0x44};
    private static final int UUID_OFFSET = 103;

    private final TapIdentity identity;
    private int session = -1;
    private long resumeUntil;
    private String peerUuid;
    private String detail = "";

    public SnapReader(TapIdentity identity) {
        this.identity = identity;
    }

    /**
     * The polling frame that makes an iPhone take part: Apple's NameDrop header and six bytes. iOS ignores a frame
     * it has just seen, so they change every time. The iPhone compares them with its own random number to settle
     * who reads whom, and starting them with 00 makes it the card.
     */
    public static byte[] tapFrame(java.util.Random random) {
        byte[] tail = new byte[4];
        random.nextBytes(tail);
        return cat(FRAME_HEADER, new byte[] {0x00, (byte) 0xFF}, tail);
    }

    /** `xxxxxxxx-…`, lower case, once {@link Outcome#COMPLETE}. */
    public String peerUuid() {
        return peerUuid;
    }

    /** What the last {@link #run} did, for the log. Holds no key material. */
    public String detail() {
        return detail;
    }

    /** Run whichever touch is due. Never throws. */
    public Outcome run(Link link, long nowMs) {
        boolean resume = session >= 0 && nowMs < resumeUntil;
        String step = "SELECT";
        try {
            if (!Arrays.equals(link.transceive(select()), SELECTED)) return done(Outcome.NOT_SNAP, "no boop applet");
            if (resume) {
                step = "resume";
                byte[] r = link.transceive(getData(0x04, resumeBody(session)));
                session = -1;
                return status(r) == 0x9000 ? done(Outcome.COMPLETE, "resumed") : done(Outcome.FAILED, "resume refused");
            }
            session = -1;
            step = "ServerInfo";
            byte[] info = link.transceive(getData(0x03, serverInfo(identity, nowMs)));
            peerUuid = status(info) == 0x9000 ? readListenerUuid(info) : null;
            if (peerUuid == null) return done(Outcome.FAILED, "ServerInfo refused, " + info.length + " B");
            step = "capabilities";
            byte[] redirect = link.transceive(getData(0x03, capabilities()));
            session = status(redirect) == 0x6A88 ? readSession(redirect) : -1;
            if (session < 0) return done(Outcome.FAILED, "no redirect");
            resumeUntil = nowMs + RESUME_WINDOW_MS;
            return done(Outcome.REDIRECTED, "redirected");
        } catch (Exception e) {
            return done(Outcome.FAILED, step + ": " + e);
        }
    }

    private Outcome done(Outcome outcome, String why) {
        detail = why;
        return outcome;
    }

    // ---- messages

    static byte[] select() {
        return cat(new byte[] {0x00, (byte) 0xA4, 0x04, 0x00, (byte) BOOP_AID.length}, BOOP_AID, new byte[] {0});
    }

    private static byte[] getData(int p2, byte[] body) {
        return cat(new byte[] {0x00, (byte) 0xCA, 0x01, (byte) p2, (byte) body.length}, body, new byte[] {0});
    }

    static byte[] serverInfo(TapIdentity id, long nowMs) {
        int seconds = (int) (nowMs / 1000 - APPLE_EPOCH_UNIX_S);
        byte[] time = {(byte) seconds, (byte) (seconds >>> 8), (byte) (seconds >>> 16), (byte) (seconds >>> 24)};
        return cat(
                map(4),
                number(0), text(VERSION),
                number(1), text(LABEL),
                number(2), list(1), map(2), number(0), text("Bonjour"), number(1), number(0),
                number(3), map(6),
                number(0), bytes(time),
                number(1), bytes(id.spki()),
                number(2), bytes(id.listenerUuid()),
                number(3), bytes(id.token()),
                number(4), bytes(id.signature()),
                number(5), number(1));
    }

    static byte[] capabilities() {
        return cat(
                map(4),
                number(0), text(VERSION),
                number(1), text(LABEL),
                number(2), list(0),
                number(3), map(3),
                number(5), number(2),
                text("RPKnownIdentityKey"), number(0),
                text("RPSupportsApplicationLabelKey"), number(1));
    }

    static byte[] resumeBody(int session) {
        return cat(map(2), number(0), text(VERSION), number(4), number(session));
    }

    private static String readListenerUuid(byte[] info) {
        for (int at = 0; at + UUID_OFFSET + 16 <= info.length - 2; at++) {
            if (info[at] != SERVER_MAP[0] || info[at + 1] != SERVER_MAP[1] || info[at + 2] != SERVER_MAP[2]) continue;
            // key 2, bytes(16)
            if (info[at + UUID_OFFSET - 2] != 0x02 || info[at + UUID_OFFSET - 1] != 0x50) return null;
            ByteBuffer b = ByteBuffer.wrap(info, at + UUID_OFFSET, 16);
            return new UUID(b.getLong(), b.getLong()).toString().toLowerCase(Locale.ROOT);
        }
        return null;
    }

    /** Key 2 of a small map of unsigned numbers, or -1. */
    static int readSession(byte[] r) {
        int end = r.length - 2;
        if (end < 1 || (r[0] & 0xE0) != 0xA0) return -1;
        int[] at = {1};
        for (int pair = 0; pair < (r[0] & 0x1F); pair++) {
            long key = readNumber(r, at, end);
            long value = readNumber(r, at, end);
            if (key < 0 || value < 0) return -1;
            if (key == 2) return value <= Integer.MAX_VALUE ? (int) value : -1;
        }
        return -1;
    }

    private static long readNumber(byte[] b, int[] at, int end) {
        if (at[0] >= end) return -1;
        int first = b[at[0]++] & 0xFF;
        if (first < 24) return first;
        int length = first == 24 ? 1 : first == 25 ? 2 : first == 26 ? 4 : -1;
        if (length < 0 || at[0] + length > end) return -1;
        long v = 0;
        for (int i = 0; i < length; i++) v = v << 8 | b[at[0]++] & 0xFF;
        return v;
    }

    private static int status(byte[] r) {
        return r.length < 2 ? -1 : (r[r.length - 2] & 0xFF) << 8 | r[r.length - 1] & 0xFF;
    }

    // ---- CBOR, definite lengths only

    private static byte[] head(int major, int v) {
        int m = major << 5;
        if (v < 24) return new byte[] {(byte) (m | v)};
        if (v < 0x100) return new byte[] {(byte) (m | 24), (byte) v};
        if (v < 0x10000) return new byte[] {(byte) (m | 25), (byte) (v >> 8), (byte) v};
        return new byte[] {(byte) (m | 26), (byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    private static byte[] number(int v) {
        return head(0, v);
    }

    private static byte[] bytes(byte[] b) {
        return cat(head(2, b.length), b);
    }

    private static byte[] text(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        return cat(head(3, b.length), b);
    }

    private static byte[] list(int size) {
        return head(4, size);
    }

    private static byte[] map(int size) {
        return head(5, size);
    }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }
}
