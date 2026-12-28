/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.airdrop;

import static com.google.common.truth.Truth.assertThat;

import java.util.ArrayDeque;
import java.util.HexFormat;
import java.util.Random;
import org.junit.jupiter.api.Test;

class SnapReaderTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final long NOW = 1_790_000_000_000L;
    private static final String PEER = "0f8fad5b-d9cb-469f-a165-70867728950e";

    /** The iPhone's ServerInfo up to its UUID, laid out by hand rather than by the code under test. */
    private static byte[] iphoneServerInfo() {
        String spki = "30".repeat(91);
        return HEX.parseHex("a40063312e310173" + HEX.formatHex("com.apple.boop.SNAP".getBytes()) + "0281a20067"
                + HEX.formatHex("Bonjour".getBytes()) + "010003a6004411223344" + "01585b" + spki + "0250"
                + PEER.replace("-", "") + "0346" + "00".repeat(6) + "045840" + "00".repeat(64) + "0501" + "9000");
    }

    private static final class Card implements SnapReader.Link {
        final ArrayDeque<byte[]> answers = new ArrayDeque<>();
        final ArrayDeque<byte[]> asked = new ArrayDeque<>();

        Card answer(String hex) {
            answers.add(HEX.parseHex(hex));
            return this;
        }

        @Override
        public byte[] transceive(byte[] apdu) throws Exception {
            asked.add(apdu);
            if (answers.isEmpty()) throw new java.io.IOException("tag was lost");
            return answers.poll();
        }
    }

    @Test
    void messagesHaveTheSizesSeenOnRealIphones() throws Exception {
        // From namedrop-re-public's captures: 248 B and 95 B with the share sheet label.
        assertThat(SnapReader.serverInfo(TapIdentity.create(), NOW)).hasLength(248);
        assertThat(SnapReader.capabilities()).hasLength(95);
        assertThat(HEX.formatHex(SnapReader.select())).isEqualTo("00a404000ea000000858044f53452e43482e0100");
        assertThat(HEX.formatHex(SnapReader.resumeBody(0x5AA5))).isEqualTo("a20063312e3104195aa5");
    }

    @Test
    void twoTouchesFindTheListener() throws Exception {
        SnapReader reader = new SnapReader(TapIdentity.create());
        Card first = new Card().answer("a503ce01019000");
        first.answers.add(iphoneServerInfo());
        first.answer("a2011902cf02195aa56a88");
        assertThat(reader.run(first, NOW)).isEqualTo(SnapReader.Outcome.REDIRECTED);

        Card second = new Card().answer("a503ce01019000").answer("9000");
        assertThat(reader.run(second, NOW + 900)).isEqualTo(SnapReader.Outcome.COMPLETE);
        assertThat(reader.peerUuid()).isEqualTo(PEER);
        assertThat(HEX.formatHex(second.asked.peekLast())).isEqualTo("00ca01040aa20063312e3104195aa500");
    }

    @Test
    void aLateSecondTouchStartsOver() throws Exception {
        SnapReader reader = new SnapReader(TapIdentity.create());
        Card first = new Card().answer("a503ce01019000");
        first.answers.add(iphoneServerInfo());
        first.answer("a2011902cf02195aa56a88");
        reader.run(first, NOW);
        Card late = new Card().answer("a503ce01019000");
        assertThat(reader.run(late, NOW + 1500)).isEqualTo(SnapReader.Outcome.FAILED);
        assertThat(late.asked.peekLast()[3]).isEqualTo((byte) 0x03);
    }

    @Test
    void otherCardsAndLostLinksAreHarmless() throws Exception {
        SnapReader reader = new SnapReader(TapIdentity.create());
        assertThat(reader.run(new Card().answer("6a82"), NOW)).isEqualTo(SnapReader.Outcome.NOT_SNAP);
        assertThat(reader.run(new Card(), NOW)).isEqualTo(SnapReader.Outcome.FAILED);
        assertThat(reader.run(new Card().answer("a503ce01019000").answer("6a82"), NOW))
                .isEqualTo(SnapReader.Outcome.FAILED);
    }

    @Test
    void tapFrameIsFreshAndFitsAndroidsLimit() {
        Random random = new Random(1);
        byte[] a = SnapReader.tapFrame(random);
        assertThat(HEX.formatHex(a)).startsWith("6a0289050001000100ff");
        assertThat(a).hasLength(14);
        assertThat(SnapReader.tapFrame(random)).isNotEqualTo(a);
    }
}
