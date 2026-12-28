/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.airdrop;

import static com.google.common.truth.Truth.assertThat;

import com.dd.plist.NSArray;
import com.dd.plist.NSDictionary;
import com.dd.plist.PropertyListParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.zip.InflaterInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tech.kwik.core.QuicConnection;
import tech.kwik.core.QuicStream;
import tech.kwik.core.log.NullLogger;
import tech.kwik.core.server.ApplicationProtocolConnection;
import tech.kwik.core.server.ApplicationProtocolConnectionFactory;
import tech.kwik.core.server.ServerConnectionConfig;
import tech.kwik.core.server.ServerConnector;
import tech.kwik.qpack.Decoder;

/**
 * The whole send over real QUIC, TLS and HTTP/3 against a stand-in for the iPhone on loopback. It shows that our
 * side is consistent and that files arrive intact. It says nothing about the Apple Wi-Fi link or a real iPhone.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AirDropFileSenderTest {
    private static final String PEER = "0f8fad5b-d9cb-469f-a165-70867728950e";

    @TempDir Path scratch;
    private FakeIphone iphone;

    @BeforeEach
    void start() throws Exception {
        iphone = new FakeIphone();
    }

    @AfterEach
    void stop() {
        iphone.server.close();
    }

    @Test
    void filesArriveIntact() throws Exception {
        byte[] photo = new byte[700_000];
        new Random(7).nextBytes(photo);                          // does not compress: stored blocks
        byte[] notes = "hello iPhone\n".repeat(20_000).getBytes(StandardCharsets.UTF_8);
        List<String> events = Collections.synchronizedList(new ArrayList<>());

        AirDropFileSender.Outcome o = send(new AirDropFileSender.Control(), events,
                item("IMG 1.jpg", "image/jpeg", photo), item("notes.txt", "text/plain", notes));

        assertThat(o.error).isNull();
        assertThat(o.ok()).isTrue();
        Map<String, byte[]> files = unpack(iphone.bodies.get("/Upload"));
        assertThat(files.get("./IMG 1.jpg")).isEqualTo(photo);
        assertThat(files.get("./notes.txt")).isEqualTo(notes);
        assertThat(iphone.headers.get("/Upload")).containsEntry("totalbytes",
                String.valueOf(photo.length + notes.length));

        NSDictionary ask = (NSDictionary) PropertyListParser.parse(iphone.bodies.get("/Ask"));
        NSArray offered = (NSArray) ask.get("Files");
        assertThat(offered.count()).isEqualTo(2);
        assertThat(((NSDictionary) offered.objectAtIndex(0)).get("FileType").toJavaObject()).isEqualTo("public.jpeg");
        assertThat(ask.get("SenderComputerName").toJavaObject()).isEqualTo("Test phone");
        assertThat(events).containsAtLeast("CONNECTING", "WAITING_FOR_ACCEPT", "UPLOADING", "100%").inOrder();
        assertThat(scratch.toFile().list()).isEmpty();
    }

    @Test
    void aRefusalIsReportedAndNothingIsUploaded() throws Exception {
        iphone.askStatus = 406;
        AirDropFileSender.Outcome o = send(new AirDropFileSender.Control(), new ArrayList<>(),
                item("a.txt", "text/plain", new byte[10]));
        assertThat(o.declined()).isTrue();
        assertThat(o.ok()).isFalse();
        assertThat(iphone.bodies).doesNotContainKey("/Upload");
    }

    @Test
    void cancellingWhileTheIphoneDecidesEndsTheSend() throws Exception {
        iphone.answerAsk = false;
        AirDropFileSender.Control control = new AirDropFileSender.Control();
        Thread canceller = new Thread(() -> {
            try {
                while (!iphone.bodies.containsKey("/Ask")) Thread.sleep(20);
            } catch (InterruptedException e) {
                return;
            }
            control.cancel();
        });
        canceller.start();
        AirDropFileSender.Outcome o = send(control, new ArrayList<>(), item("a.txt", "text/plain", new byte[10]));
        assertThat(o.error).isEqualTo("cancelled");
        assertThat(scratch.toFile().list()).isEmpty();
    }

    @Test
    void aFileThatChangedSizeIsNotSent() throws Exception {
        AirDropArchive.Item wrong =
                new AirDropArchive.Item(() -> new ByteArrayInputStream(new byte[5]), "a.bin", null, 9);
        AirDropFileSender.Outcome o = send(new AirDropFileSender.Control(), new ArrayList<>(), wrong);
        assertThat(o.error).contains("changed while sending");
        assertThat(iphone.bodies).isEmpty();
    }

    private AirDropFileSender.Outcome send(AirDropFileSender.Control control, List<String> events,
                                           AirDropArchive.Item... items) throws Exception {
        InetSocketAddress peer = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), iphone.port);
        return AirDropFileSender.send(peer, PEER, TapIdentity.create(), List.of(items), "Test phone",
                scratch.toFile(), destination -> new DatagramSocket(), control, new AirDropFileSender.Listener() {
                    @Override
                    public void onStage(AirDropFileSender.Stage stage) {
                        events.add(stage.name());
                    }

                    @Override
                    public void onProgress(long sent, long total) {
                        if (sent == total) events.add("100%");
                    }

                    @Override
                    public void onLog(String line) {
                        System.out.println(line);
                    }
                });
    }

    private static AirDropArchive.Item item(String name, String mime, byte[] data) {
        return new AirDropArchive.Item(() -> new ByteArrayInputStream(data), name, mime, data.length);
    }

    /** dvzip to cpio to files, without the '._' sidecars. */
    private static Map<String, byte[]> unpack(byte[] dvzip) throws IOException {
        ByteArrayOutputStream cpio = new ByteArrayOutputStream();
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(dvzip));
        while (in.available() > 0) {
            int length = in.readInt();
            byte[] block = new byte[length & 0x7fffffff];
            in.readFully(block);
            cpio.write(length < 0 ? block : new InflaterInputStream(new ByteArrayInputStream(block)).readAllBytes());
        }
        assertThat(cpio.size() % 512).isEqualTo(0);
        Map<String, byte[]> files = new LinkedHashMap<>();
        DataInputStream c = new DataInputStream(new ByteArrayInputStream(cpio.toByteArray()));
        while (true) {
            String header = new String(c.readNBytes(76), StandardCharsets.US_ASCII);
            assertThat(header).startsWith("070707");
            int nameLength = Integer.parseInt(header.substring(59, 65), 8);
            int size = Integer.parseInt(header.substring(65, 76), 8);
            String name = new String(c.readNBytes(nameLength), StandardCharsets.UTF_8).replace("\0", "");
            if (name.equals("TRAILER!!!")) return files;
            byte[] data = c.readNBytes(size);
            if (!name.startsWith("./._")) files.put(name, data);
        }
    }

    /** Just enough HTTP/3 server to take the three requests. */
    private static final class FakeIphone implements ApplicationProtocolConnectionFactory {
        final ServerConnector server;
        final int port;
        final Map<String, byte[]> bodies = Collections.synchronizedMap(new LinkedHashMap<>());
        final Map<String, Map<String, String>> headers = Collections.synchronizedMap(new LinkedHashMap<>());
        volatile int askStatus = 200;
        volatile boolean answerAsk = true;

        FakeIphone() throws Exception {
            TapIdentity id = TapIdentity.create();
            char[] password = "test".toCharArray();
            KeyStore keys = KeyStore.getInstance("PKCS12");
            keys.load(null, null);
            keys.setKeyEntry("iphone", id.privateKey(), password, new Certificate[] {id.certificate()});
            DatagramSocket socket = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
            port = socket.getLocalPort();
            server = ServerConnector.builder()
                    .withPort(port)
                    .withSocket(socket)
                    .withKeyStore(keys, "iphone", password, "secp256r1")
                    .withSupportedVersion(QuicConnection.QuicVersion.V1)
                    .withConfiguration(ServerConnectionConfig.builder()
                            .maxIdleTimeoutInSeconds(30)
                            .maxOpenPeerInitiatedBidirectionalStreams(10)
                            .maxOpenPeerInitiatedUnidirectionalStreams(10)
                            .build())
                    .withLogger(new NullLogger())
                    .build();
            server.registerApplicationProtocol("h3", this);
            server.start();
        }

        @Override
        public int maxConcurrentPeerInitiatedUnidirectionalStreams() {
            return 10;
        }

        @Override
        public int maxConcurrentPeerInitiatedBidirectionalStreams() {
            return 10;
        }

        @Override
        public ApplicationProtocolConnection createConnection(String protocol, QuicConnection connection) {
            return new ApplicationProtocolConnection() {
                @Override
                public void acceptPeerInitiatedStream(QuicStream stream) {
                    if (stream.isUnidirectional()) return;
                    Thread worker = new Thread(() -> answer(stream));
                    worker.setDaemon(true);
                    worker.start();
                }
            };
        }

        private void answer(QuicStream stream) {
            try {
                InputStream in = stream.getInputStream();
                Map<String, String> head = new LinkedHashMap<>();
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                while (true) {
                    long type = AirDropFileSender.H3.varint(in);
                    if (type < 0) break;
                    int length = (int) AirDropFileSender.H3.varint(in);
                    byte[] payload = in.readNBytes(length);
                    if (payload.length != length) throw new EOFException();
                    if (type == 0) {
                        body.write(payload);
                    } else if (type == 1) {
                        for (Map.Entry<String, String> e : Decoder.newBuilder().build()
                                .decodeStream(new ByteArrayInputStream(payload))) {
                            head.put(e.getKey(), e.getValue());
                        }
                    }
                }
                String path = head.get(":path");
                headers.put(path, head);
                bodies.put(path, body.toByteArray());
                if (path.equals("/Ask") && !answerAsk) return;
                int status = path.equals("/Ask") ? askStatus : 200;
                try (OutputStream out = stream.getOutputStream()) {
                    out.write(responseHeaders(status));
                }
            } catch (IOException e) {
                System.out.println("fake iPhone: " + e);
            }
        }

        /** HEADERS with `:status` as a literal that names static table entry 24 (RFC 9204, 4.5.4). */
        private static byte[] responseHeaders(int status) {
            byte[] digits = String.valueOf(status).getBytes(StandardCharsets.US_ASCII);
            return new byte[] {0x01, 0x08, 0x00, 0x00, 0x5f, 0x09, 0x03, digits[0], digits[1], digits[2]};
        }
    }
}
