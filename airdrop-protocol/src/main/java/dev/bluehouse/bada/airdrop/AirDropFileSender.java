/*
 * Copyright 2026 Bada contributors.
 * Portions Copyright (c) 2026 namedrop-re contributors (MIT, see airdrop-protocol/LICENSE-namedrop-re-public).
 *
 * SPDX-License-Identifier: GPL-3.0-or-later AND MIT
 */
package dev.bluehouse.bada.airdrop;

import com.dd.plist.BinaryPropertyListWriter;
import com.dd.plist.NSDictionary;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import tech.kwik.agent15.TlsConstants;
import tech.kwik.core.DatagramSocketFactory;
import tech.kwik.core.QuicClientConnection;
import tech.kwik.core.QuicStream;
import tech.kwik.core.impl.QuicClientConnectionImpl;
import tech.kwik.qpack.Decoder;
import tech.kwik.qpack.Encoder;

/**
 * Sends files to an iPhone that a tap has put into its listening role: /Hello, /Ask, /Upload over QUIC and HTTP/3.
 *
 * After {@link SnapReader} finishes, the iPhone announces `<its listener UUID>._asquic._udp.local` on the Apple
 * Wi-Fi link and waits. It answers only a client whose certificate carries the key we handed over by NFC. Its own
 * certificate is anonymous and new for every tap, so there is nothing to check it against.
 */
public final class AirDropFileSender {

    /** What the user should be told is happening. */
    public enum Stage { CONNECTING, WAITING_FOR_ACCEPT, UPLOADING }

    /** Called on the sending thread. */
    public interface Listener {
        void onStage(Stage stage);

        /** Encoded bytes handed to QUIC so far. */
        void onProgress(long sent, long total);

        void onLog(String line);
    }

    /** Stops a running send from another thread. */
    public static final class Control {
        private volatile boolean cancelled;
        private volatile H3 connection;

        public boolean isCancelled() {
            return cancelled;
        }

        public void cancel() {
            cancelled = true;
            H3 c = connection;
            if (c != null) c.abandon();
        }

        private void use(H3 c) throws IOException {
            connection = c;
            if (cancelled) {
                c.abandon();
                throw new IOException("cancelled");
            }
        }
    }

    public static final class Outcome {
        public int hello = -1;
        public int ask = -1;
        public int upload = -1;
        public String error;

        public boolean ok() {
            return upload == 200;
        }

        /** The iPhone answered /Ask with a refusal. */
        public boolean declined() {
            return ask > 0 && ask != 200;
        }

        @Override
        public String toString() {
            return "hello=" + hello + " ask=" + ask + " upload=" + upload + (error != null ? " error=" + error : "");
        }
    }

    /**
     * Give up on an unconfirmed connection the iPhone has been silent on for this long, and open a new
     * one. Silence, not slowness: on a lossy link a healthy handshake can take 2-3 s.
     */
    static volatile long silentMs = 2_500;
    /** ...and one still unconfirmed this long after its connect() returned is given up regardless. */
    static volatile long unconfirmedCapMs = 8_000;
    /** The whole budget for /Hello, across connections (the old /Hello timeout). */
    static volatile long connectBudgetMs = 15_000;
    /** The Apple link's MTU is 1450; full-size packets from an iPhone do not get through. */
    private static final int MAX_UDP_PAYLOAD = 1350;
    /** One attempt's connect() limit (Kwik keeps resending its Initial inside it). */
    static final long ATTEMPT_CONNECT_MS = 6_000;

    /** /Ask waits on the iPhone user (Share / Receive Only), so it gets a long timeout. */
    static volatile long askTimeoutMs = 60_000;

    private AirDropFileSender() {
    }

    /**
     * Offer {@code items} and upload them once accepted. Blocking; never throws.
     *
     * @param sockets how to open a UDP socket that may use the Apple link
     * @param scratch a directory for the encoded upload, which is deleted before this returns
     */
    public static Outcome send(InetSocketAddress peer, String peerUuid, TapIdentity identity,
                               List<AirDropArchive.Item> items, String computerName, File scratch,
                               DatagramSocketFactory sockets, Control control, Listener listener) {
        Outcome o = new Outcome();
        String step = "encode";
        H3 c = null;
        File body = null;
        Consumer<String> log = listener::onLog;
        try {
            body = File.createTempFile("iphone-", ".dvzip", scratch);
            AirDropArchive.writeDvzip(items, body);
            long total = AirDropArchive.totalBytes(items);
            log.accept("encoded " + items.size() + " file(s), " + total + " B -> " + body.length() + " B");

            listener.onStage(Stage.CONNECTING);
            String tid = UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
            NSDictionary tidDict = new NSDictionary();
            tidDict.put("id", tid);
            NSDictionary hello = new NSDictionary();
            hello.put("id", tidDict);
            hello.put("featureFlags", 3);
            NSDictionary unknown = new NSDictionary();
            unknown.put("unknown", new NSDictionary());
            hello.put("contextType", unknown);
            step = "/Hello";
            Hello hr = connectAndHello(peer.getAddress(), peer.getPort(), identity, sockets, control, hello, log);
            c = hr.c;
            o.hello = hr.r.status;
            log.accept("/Hello -> " + o.hello);
            if (o.hello != 200) return o;

            step = "/Ask";
            listener.onStage(Stage.WAITING_FOR_ACCEPT);
            NSDictionary ask = AirDropArchive.ask(tid, peerUuid.toUpperCase(Locale.ROOT), computerName, items);
            o.ask = c.post("/Ask", ask, askTimeoutMs).status;
            log.accept("/Ask -> " + o.ask);
            if (o.ask != 200) return o;

            step = "/Upload";
            listener.onStage(Stage.UPLOADING);
            List<Map.Entry<String, String>> extra = new ArrayList<>();
            extra.add(new AbstractMap.SimpleEntry<>("transferid", tid));
            extra.add(new AbstractMap.SimpleEntry<>("totalbytes", String.valueOf(total)));
            // 30 s plus 20 ms per KB (50 KB/s).
            long uploadTimeout = 30_000 + body.length() / 50;
            o.upload = c.postFile("/Upload", "application/x-dvzip", extra, body, uploadTimeout, listener).status;
            log.accept("/Upload -> " + o.upload);
            return o;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            o.error = control.isCancelled() ? "cancelled" : step + ": " + e;
            log.accept(o.error);
            return o;
        } finally {
            if (c != null && !control.isCancelled()) c.close();
            if (body != null && !body.delete()) body.deleteOnExit();
        }
    }

    static final class Hello {
        final H3 c;
        final Resp r;

        Hello(H3 c, Resp r) {
            this.c = c;
            this.r = r;
        }
    }

    /**
     * Connect and POST /Hello, opening a fresh connection when the current one stalls.
     *
     * Kwik's connect() returns once we've sent our Finished, not once the iPhone has received it. If
     * that flight is lost, the iPhone goes quiet and sits on "Waiting…"; it recovers from the same
     * thing itself with a new connection, so we do too. /Hello goes out at once. Alongside it, an
     * attempt still unconfirmed after silentMs of silence (or unconfirmedCapMs) is closed, also at the
     * Handshake level (H3.close), and a new one starts, until connectBudgetMs is spent.
     */
    private static Hello connectAndHello(InetAddress peer, int port, TapIdentity identity,
                                         DatagramSocketFactory sockets, Control control, NSDictionary hello,
                                         Consumer<String> log) throws Exception {
        long deadline = System.currentTimeMillis() + connectBudgetMs;
        Exception last = null;
        for (int attempt = 1; ; attempt++) {
            long left = deadline - System.currentTimeMillis();
            if (left < 1_000) {
                throw new IOException("no response to /Hello in " + connectBudgetMs + " ms ("
                        + (attempt - 1) + " connection(s)); last: " + last);
            }
            long a0 = System.currentTimeMillis();
            H3 c = new H3(peer, port, identity, sockets, Math.min(left, ATTEMPT_CONNECT_MS));
            control.use(c);
            String why;
            try {
                c.connect();
                long up = System.currentTimeMillis();
                log.accept("QUIC + TLS up, connection " + attempt + ", "
                        + (up - a0) + " ms");
                Future<Resp> f = c.submit("/Hello", hello);
                boolean said = false;
                while (true) {
                    try {
                        Resp r = f.get(50, TimeUnit.MILLISECONDS);
                        return new Hello(c, r);
                    } catch (java.util.concurrent.TimeoutException e) {
                        // still waiting
                    }
                    long now = System.currentTimeMillis();
                    int st = c.confirmedState();
                    if (st != 0) {
                        if (!said && st > 0) {
                            log.accept("handshake confirmed " + (now - up) + " ms after ours was sent");
                            said = true;
                        }
                        if (now >= deadline) { why = "no /Hello reply"; break; }
                        continue;   // confirmed (or unreadable): just wait for the reply
                    }
                    long quiet = c.msSinceHeard();
                    if (quiet >= silentMs) { why = "the iPhone silent for " + quiet + " ms"; break; }
                    if (now - up >= unconfirmedCapMs) { why = "still unconfirmed after " + (now - up) + " ms"; break; }
                    if (now >= deadline) { why = "budget spent"; break; }
                }
                f.cancel(true);
                last = new IOException(why);
                log.accept("connection " + attempt + ": handshake not confirmed, " + why
                        + " - closing it and reconnecting");
            } catch (Exception e) {
                if (control.isCancelled()) throw e;
                last = e;
                log.accept("connection " + attempt + " failed: " + e);
            }
            c.abandon();
        }
    }

    /**
     * `[fe80::…%mosey0]` for a scoped link-local, with a raw `%`: Kwik passes uri.getHost() to
     * InetAddress as-is, so `%25` would become part of the interface name.
     */
    static String hostPart(InetAddress a) {
        if (a instanceof Inet6Address) {
            return "[" + a.getHostAddress() + "]";
        }
        return a.getHostAddress();
    }

    static final class Resp {
        int status = -1;
        byte[] body = new byte[0];
    }

    /**
     * A minimal HTTP/3 client on Kwik (Android has no java.net.http, which Flupke's client needs).
     * One control stream with empty SETTINGS (so QPACK is static-table only), one bidirectional stream
     * per POST. The iPhone's own streams are drained and ignored.
     */
    static final class H3 {
        final QuicClientConnection quic;
        final String authority;
        private final Encoder enc = Encoder.newBuilder().build();
        private final Decoder dec = Decoder.newBuilder().build();
        private final ExecutorService io = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "h3-client");
            t.setDaemon(true);
            return t;
        });
        private QuicStream control;

        H3(InetAddress peer, int port, TapIdentity identity, DatagramSocketFactory sockets, long connectMs)
                throws Exception {
            authority = hostPart(peer) + ":" + port;
            QuicClientConnectionImpl.ExtendedBuilder extended = QuicClientConnectionImpl.newExtendedBuilder();
            // The Apple link loses an iPhone's full-size packets, so ask for smaller ones.
            extended.maxUdpPayloadSize(MAX_UDP_PAYLOAD);
            QuicClientConnection.Builder builder = extended;
            quic = builder
                    .uri(URI.create("https://" + authority))
                    .applicationProtocol("h3")
                    .noServerCertificateCheck()        // anonymous and new for every tap
                    .clientCertificate(identity.certificate())
                    .clientCertificateKey(identity.privateKey())
                    // Only what AndroidKeyExchangeFactory provides: connect() throws on a group we lack.
                    .supportedGroups(List.of(TlsConstants.NamedGroup.x25519, TlsConstants.NamedGroup.secp256r1))
                    .connectTimeout(Duration.ofMillis(connectMs))
                    .maxIdleTimeout(Duration.ofSeconds(90))
                    .maxOpenPeerInitiatedUnidirectionalStreams(10)
                    .maxOpenPeerInitiatedBidirectionalStreams(0)
                    .socketFactory(sockets)
                    .build();
            quic.setPeerInitiatedStreamCallback(s -> io.execute(() -> drain(s)));
        }

        void connect() throws IOException {
            quic.connect();
            control = quic.createStream(false);
            OutputStream o = control.getOutputStream();
            o.write(new byte[]{0x00, 0x04, 0x00});   // stream type control, SETTINGS (empty)
            o.flush();
        }

        Resp post(String path, NSDictionary plist, long timeoutMs) throws Exception {
            Future<Resp> fut = submit(path, plist);
            try {
                return fut.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                fut.cancel(true);
                throw new IOException("no response to " + path + " in " + timeoutMs + " ms");
            }
        }

        /** Send the POST now; the Future completes with the response. */
        Future<Resp> submit(String path, NSDictionary plist) throws Exception {
            byte[] body = BinaryPropertyListWriter.writeToArray(plist);
            List<Map.Entry<String, String>> h = new ArrayList<>();
            h.add(new AbstractMap.SimpleEntry<>(":method", "POST"));
            h.add(new AbstractMap.SimpleEntry<>(":scheme", "https"));
            // No :authority, like a real iPhone client: a scoped link-local isn't a valid URI authority.
            h.add(new AbstractMap.SimpleEntry<>(":path", path));
            h.add(new AbstractMap.SimpleEntry<>("content-type", "application/octet-stream"));
            h.add(new AbstractMap.SimpleEntry<>("content-length", String.valueOf(body.length)));
            // compressHeaders returns the buffer unflipped (position == limit).
            java.nio.ByteBuffer hb = enc.compressHeaders(h);
            byte[] block = headerBytes(hb);

            QuicStream s = quic.createStream(true);
            OutputStream out = s.getOutputStream();
            ByteArrayOutputStream f = new ByteArrayOutputStream();
            frame(f, 0x01, block);
            frame(f, 0x00, body);
            out.write(f.toByteArray());
            out.close();   // FIN

            return io.submit(() -> readResponse(s.getInputStream()));
        }

        /**
         * POST a body streamed from a file: HEADERS, then DATA frames of up to 64 KiB, then FIN, so a
         * large upload never sits in memory. `extra` headers are lower-case.
         */
        Resp postFile(String path, String contentType, List<Map.Entry<String, String>> extra, File body,
                      long timeoutMs, Listener listener) throws Exception {
            List<Map.Entry<String, String>> h = new ArrayList<>();
            h.add(new AbstractMap.SimpleEntry<>(":method", "POST"));
            h.add(new AbstractMap.SimpleEntry<>(":scheme", "https"));
            h.add(new AbstractMap.SimpleEntry<>(":path", path));
            h.add(new AbstractMap.SimpleEntry<>("content-type", contentType));
            h.add(new AbstractMap.SimpleEntry<>("content-length", String.valueOf(body.length())));
            h.addAll(extra);
            java.nio.ByteBuffer hb = enc.compressHeaders(h);
            byte[] block = headerBytes(hb);

            QuicStream s = quic.createStream(true);
            // Read the answer concurrently: a receiver may answer (e.g. 400) before the body is done.
            Future<Resp> fut = io.submit(() -> readResponse(s.getInputStream()));
            long deadline = System.currentTimeMillis() + timeoutMs;
            try (OutputStream out = s.getOutputStream(); InputStream in = new java.io.FileInputStream(body)) {
                ByteArrayOutputStream f = new ByteArrayOutputStream();
                frame(f, 0x01, block);
                out.write(f.toByteArray());
                byte[] buf = new byte[64 * 1024];
                int k;
                long sent = 0;
                while ((k = in.read(buf)) > 0) {
                    if (System.currentTimeMillis() > deadline) throw new IOException("upload timed out after " + timeoutMs + " ms");
                    if (fut.isDone()) break;   // answered early: stop sending
                    ByteArrayOutputStream d = new ByteArrayOutputStream(k + 8);
                    putVarint(d, 0x00);
                    putVarint(d, k);
                    d.write(buf, 0, k);
                    out.write(d.toByteArray());   // blocks on QUIC flow control
                    sent += k;
                    listener.onProgress(sent, body.length());
                }
            }   // close = FIN
            try {
                return fut.get(Math.max(1000, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                fut.cancel(true);
                throw new IOException("no response to " + path + " in " + timeoutMs + " ms");
            }
        }

        /** The encoder leaves its buffer unflipped (position at the end). */
        private static byte[] headerBytes(java.nio.ByteBuffer b) {
            return java.util.Arrays.copyOf(b.array(), b.position());
        }

        private Resp readResponse(InputStream in) throws IOException {
            Resp r = new Resp();
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            while (true) {
                long type = varint(in);
                if (type < 0) break;
                long len = varint(in);
                if (len < 0) throw new IOException("truncated frame");
                byte[] p = readN(in, (int) len);
                if (type == 0x01 && r.status < 0) {
                    for (Map.Entry<String, String> e : dec.decodeStream(new ByteArrayInputStream(p))) {
                        if (":status".equals(e.getKey())) r.status = Integer.parseInt(e.getValue());
                    }
                } else if (type == 0x00) {
                    data.write(p);
                }   // trailers and unknown/reserved frame types are ignored
            }
            r.body = data.toByteArray();
            return r;
        }

        private static void drain(QuicStream s) {
            try (InputStream in = s.getInputStream()) {
                byte[] b = new byte[4096];
                while (in.read(b) >= 0) { /* the peer's control / QPACK streams: not needed */ }
            } catch (IOException ignored) {
            }
        }

        /** 1 = confirmed (HANDSHAKE_DONE), 0 = not yet, -1 = Kwik's state cannot be read (then we never reconnect). */
        int confirmedState() {
            try {
                return confirmed() ? 1 : 0;
            } catch (ReflectiveOperationException | RuntimeException e) {
                return -1;
            }
        }

        /**
         * Roughly how long since the iPhone last sent us anything here. Kwik's IdleTimer stamps
         * lastActionTime on each received packet (and only the first send after it). 0 if unreadable.
         */
        long msSinceHeard() {
            try {
                Object t = field(quic, "idleTimer");
                java.time.Instant at = (java.time.Instant) field(t, "lastActionTime");
                return at == null ? 0 : java.time.Duration.between(at, java.time.Instant.now()).toMillis();
            } catch (ReflectiveOperationException | RuntimeException e) {
                return 0;
            }
        }

        boolean confirmed() throws ReflectiveOperationException {
            Object st = field(quic, "handshakeState");
            return st != null && "Confirmed".equals(((Enum<?>) st).name());
        }

        /**
         * Kwik sends CONNECTION_CLOSE only at its current encryption level, which for a client is 1-RTT once
         * its Finished is out. A server that never got that Finished can't read 1-RTT, so before the
         * handshake is confirmed we also send it in a Handshake packet (RFC 9000 §10.2.3). Done by
         * reflection into Kwik internals; on failure this extra packet is skipped.
         */
        private void closeAtHandshakeLevel() {
            try {
                if (confirmed()) return;
                Object version = field(quic, "quicVersion");
                version = version.getClass().getMethod("getVersion").invoke(version);
                Object frame = tech.kwik.core.frame.ConnectionCloseFrame.class
                        .getConstructor(version.getClass(), long.class, boolean.class, String.class)
                        .newInstance(version, 0x0cL, true, "");
                java.lang.reflect.Method gs = method(quic.getClass(), "getSender");
                Object sender = gs.invoke(quic);
                sender.getClass().getMethod("send", tech.kwik.core.frame.QuicFrame.class,
                        tech.kwik.core.common.EncryptionLevel.class)
                        .invoke(sender, frame, tech.kwik.core.common.EncryptionLevel.Handshake);
                sender.getClass().getMethod("flush").invoke(sender);
                // Kwik's close() can run before the sender thread picks this frame up. Wait briefly until the
                // Handshake queue is empty.
                Object q = java.lang.reflect.Array.get(field(sender, "sendRequestQueue"),
                        tech.kwik.core.common.EncryptionLevel.Handshake.ordinal());
                java.lang.reflect.Method has = q.getClass().getMethod("hasRequests");
                for (int i = 0; i < 30 && (boolean) has.invoke(q); i++) Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
            }
        }

        private static Object field(Object o, String name) throws ReflectiveOperationException {
            for (Class<?> k = o.getClass(); k != null; k = k.getSuperclass()) {
                try {
                    java.lang.reflect.Field f = k.getDeclaredField(name);
                    f.setAccessible(true);
                    return f.get(o);
                } catch (NoSuchFieldException ignored) {
                }
            }
            throw new NoSuchFieldException(name);
        }

        private static java.lang.reflect.Method method(Class<?> c, String name) throws NoSuchMethodException {
            for (Class<?> k = c; k != null; k = k.getSuperclass()) {
                for (java.lang.reflect.Method m : k.getDeclaredMethods()) {
                    if (m.getName().equals(name) && m.getParameterCount() == 0) {
                        m.setAccessible(true);
                        return m;
                    }
                }
            }
            throw new NoSuchMethodException(name);
        }

        /** Give up on an unconfirmed attempt without the usual 2 s wait. */
        void abandon() {
            closeAtHandshakeLevel();
            try {
                quic.close();
            } catch (Exception ignored) {
            }
            io.shutdownNow();
        }

        void close() {
            closeAtHandshakeLevel();
            try {
                quic.closeAndWait(Duration.ofSeconds(2));
            } catch (Exception ignored) {
            }
            io.shutdownNow();
        }

        private static void frame(ByteArrayOutputStream o, int type, byte[] payload) {
            putVarint(o, type);
            putVarint(o, payload.length);
            o.write(payload, 0, payload.length);
        }

        static void putVarint(ByteArrayOutputStream o, long v) {
            if (v < 0x40) {
                o.write((int) v);
            } else if (v < 0x4000) {
                o.write((int) (0x40 | (v >> 8)));
                o.write((int) v);
            } else if (v < 0x40000000) {
                o.write((int) (0x80 | (v >> 24)));
                o.write((int) (v >> 16));
                o.write((int) (v >> 8));
                o.write((int) v);
            } else {
                o.write((int) (0xC0 | (v >> 56)));
                for (int i = 48; i >= 0; i -= 8) o.write((int) (v >> i));
            }
        }

        /** -1 at a clean end of stream before the first byte. */
        static long varint(InputStream in) throws IOException {
            int b = in.read();
            if (b < 0) return -1;
            int n = 1 << (b >> 6);
            long v = b & 0x3F;
            for (int i = 1; i < n; i++) {
                int x = in.read();
                if (x < 0) throw new IOException("truncated varint");
                v = (v << 8) | x;
            }
            return v;
        }

        private static byte[] readN(InputStream in, int n) throws IOException {
            byte[] b = new byte[n];
            int off = 0;
            while (off < n) {
                int k = in.read(b, off, n - off);
                if (k < 0) throw new IOException("stream ended inside a frame");
                off += k;
            }
            return b;
        }
    }
}
