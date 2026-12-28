/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.airdrop;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.Signature;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/** The smallest X.509 certificate that carries a P-256 key. Android has no public API to make one. */
final class SelfSignedCertificate {
    private static final int SEQUENCE = 0x30;
    private static final int SET = 0x31;
    private static final int INTEGER = 0x02;
    private static final int BIT_STRING = 0x03;
    private static final int OID = 0x06;
    private static final int UTF8_STRING = 0x0c;
    private static final int UTC_TIME = 0x17;
    private static final int EXPLICIT_0 = 0xa0;
    private static final byte[] ECDSA_WITH_SHA256 = {0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x04, 0x03, 0x02};
    private static final byte[] COMMON_NAME = {0x55, 0x04, 0x03};
    private static final long DAY_MS = 86_400_000L;

    private SelfSignedCertificate() {
    }

    static byte[] build(KeyPair keys, String commonName, long nowMs, SecureRandom random)
            throws GeneralSecurityException {
        byte[] algorithm = tlv(SEQUENCE, tlv(OID, ECDSA_WITH_SHA256));
        byte[] name = tlv(SEQUENCE, tlv(SET, tlv(SEQUENCE,
                tlv(OID, COMMON_NAME), tlv(UTF8_STRING, commonName.getBytes(StandardCharsets.UTF_8)))));
        byte[] validity = tlv(SEQUENCE, time(nowMs - DAY_MS), time(nowMs + 7 * DAY_MS));
        byte[] serial = new BigInteger(63, random).add(BigInteger.ONE).toByteArray();
        byte[] body = tlv(SEQUENCE,
                tlv(EXPLICIT_0, tlv(INTEGER, new byte[] {2})),   // version 3
                tlv(INTEGER, serial),
                algorithm,
                name,
                validity,
                name,
                keys.getPublic().getEncoded());
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(keys.getPrivate());
        signer.update(body);
        return tlv(SEQUENCE, body, algorithm, tlv(BIT_STRING, new byte[] {0}, signer.sign()));
    }

    private static byte[] time(long ms) {
        SimpleDateFormat format = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return tlv(UTC_TIME, format.format(new Date(ms)).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] tlv(int tag, byte[]... parts) {
        int length = 0;
        for (byte[] p : parts) length += p.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(length + 4);
        out.write(tag);
        if (length < 0x80) {
            out.write(length);
        } else if (length < 0x100) {
            out.write(0x81);
            out.write(length);
        } else {
            out.write(0x82);
            out.write(length >> 8);
            out.write(length);
        }
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }
}
