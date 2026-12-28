/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.airdrop;

import java.io.ByteArrayInputStream;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;

/**
 * Who we are to one iPhone, for one send. The public key crosses by NFC and the iPhone then accepts the QUIC
 * client that proves it holds the same key. Everything is new each time, so nothing here can be used to
 * recognise this phone later.
 */
public final class TapIdentity {
    /** DER SubjectPublicKeyInfo of a P-256 key is always this long, and the handshake depends on it. */
    static final int SPKI_BYTES = 91;
    static final int TOKEN_BYTES = 6;
    static final int SIGNATURE_BYTES = 64;

    private final PrivateKey privateKey;
    private final X509Certificate certificate;
    private final byte[] spki;
    private final byte[] listenerUuid = new byte[16];
    private final byte[] token = new byte[TOKEN_BYTES];
    private final byte[] signature = new byte[SIGNATURE_BYTES];

    private TapIdentity(KeyPair keys, X509Certificate certificate, SecureRandom random) {
        this.privateKey = keys.getPrivate();
        this.certificate = certificate;
        this.spki = keys.getPublic().getEncoded();
        random.nextBytes(listenerUuid);
        listenerUuid[6] = (byte) (listenerUuid[6] & 0x0f | 0x40);   // UUID version 4
        listenerUuid[8] = (byte) (listenerUuid[8] & 0x3f | 0x80);   // RFC 4122 variant
        random.nextBytes(token);
        // Where Apple puts an Ed25519 signature. No peer can check it at this point, so it only has to look like
        // one: the last byte keeps the scalar in range.
        random.nextBytes(signature);
        signature[SIGNATURE_BYTES - 1] &= 0x0f;
    }

    public static TapIdentity create() throws GeneralSecurityException {
        SecureRandom random = new SecureRandom();
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"), random);
        KeyPair keys = generator.generateKeyPair();
        if (keys.getPublic().getEncoded().length != SPKI_BYTES) {
            throw new GeneralSecurityException("unexpected P-256 key encoding");
        }
        byte[] der = SelfSignedCertificate.build(keys, "Bada", System.currentTimeMillis(), random);
        X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
        return new TapIdentity(keys, certificate, random);
    }

    PrivateKey privateKey() {
        return privateKey;
    }

    X509Certificate certificate() {
        return certificate;
    }

    byte[] spki() {
        return spki.clone();
    }

    byte[] listenerUuid() {
        return listenerUuid.clone();
    }

    byte[] token() {
        return token.clone();
    }

    byte[] signature() {
        return signature.clone();
    }
}
