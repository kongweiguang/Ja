/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.support;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Minimal HTTP/1.1 server that writes the initial SSE chunk and then blocks without writing the
 * terminating chunk or trailers. The client therefore observes a genuinely open SSE stream until
 * cancellation, independent of thread scheduling or wall-clock sleeps.
 *
 * @author kongweiguang
 */
public final class StreamingSseServer implements AutoCloseable {
    private static final int TIMEOUT_MILLIS = 10_000;

    private final ServerSocket serverSocket;
    private final String payload;
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicReference<Socket> accepted = new AtomicReference<>();
    private final AtomicReference<Throwable> serverFailure = new AtomicReference<>();
    private final Thread worker;

    /** Binds an ephemeral loopback port and starts serving one open SSE response. */
    public StreamingSseServer(String payload) throws IOException {
        this.payload = payload;
        this.serverSocket = new ServerSocket();
        this.serverSocket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        this.worker = Thread.startVirtualThread(this::serve);
    }

    /** Returns a URI path on this local server. */
    public URI uri(String path) {
        return URI.create("http://127.0.0.1:" + serverSocket.getLocalPort() + path);
    }

    /** Fails the test if request handling failed before fixture shutdown. */
    public void verifyNoServerFailure() {
        Throwable failure = serverFailure.get();
        if (failure != null) {
            throw new AssertionError("Streaming SSE test server failed", failure);
        }
    }

    /** Accepts one request, sends the initial chunked SSE payload, then holds the socket open. */
    private void serve() {
        try {
            serverSocket.setSoTimeout(TIMEOUT_MILLIS);
            Socket socket = serverSocket.accept();
            accepted.set(socket);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(TIMEOUT_MILLIS);
            drainRequest(new BufferedInputStream(socket.getInputStream()));
            OutputStream output = socket.getOutputStream();
            String headers = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream\r\n"
                    + "Transfer-Encoding: chunked\r\n"
                    + "Connection: keep-alive\r\n\r\n";
            output.write(headers.getBytes(StandardCharsets.US_ASCII));
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            output.write((Integer.toHexString(bytes.length).toUpperCase(Locale.ROOT)
                    + "\r\n").getBytes(StandardCharsets.US_ASCII));
            output.write(bytes);
            output.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            output.flush();
            // Keep the response open with no terminal chunk or trailers until fixture cleanup.
            if (!release.await(30, TimeUnit.SECONDS)) {
                throw new IOException("Timed out waiting for streaming SSE fixture close");
            }
        } catch (SocketException closed) {
            if (release.getCount() != 0) {
                serverFailure.compareAndSet(null, closed);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            serverFailure.compareAndSet(null, interrupted);
        } catch (Throwable failure) {
            if (release.getCount() != 0) {
                serverFailure.compareAndSet(null, failure);
            }
        } finally {
            closeQuietly(accepted.getAndSet(null));
            closeQuietly(serverSocket);
        }
    }

    /** Reads request headers and content-length bytes so the client can finish sending its body. */
    private static void drainRequest(InputStream input) throws IOException {
        ByteArrayOutputStream headers = new ByteArrayOutputStream();
        byte[] terminator = {'\r', '\n', '\r', '\n'};
        int matched = 0;
        while (matched < terminator.length) {
            int value = input.read();
            if (value < 0) {
                throw new IOException("Connection closed before HTTP request headers completed");
            }
            headers.write(value);
            if (value == terminator[matched]) {
                matched++;
            } else {
                matched = value == terminator[0] ? 1 : 0;
            }
        }
        String headerText = headers.toString(StandardCharsets.US_ASCII);
        int contentLength = parseContentLength(headerText);
        for (int index = 0; index < contentLength; index++) {
            if (input.read() < 0) {
                throw new IOException("Connection closed before HTTP request body completed");
            }
        }
    }

    /** Parses the request Content-Length header or returns zero for a bodyless request. */
    private static int parseContentLength(String headers) {
        for (String line : headers.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                return Integer.parseInt(line.substring(colon + 1).trim());
            }
        }
        return 0;
    }

    /** Releases the blocked handler and closes the listening and accepted sockets promptly. */
    @Override
    public void close() {
        release.countDown();
        closeQuietly(accepted.getAndSet(null));
        closeQuietly(serverSocket);
        try {
            worker.join(2_000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Closes a resource without masking the test outcome. */
    private static void closeQuietly(AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Exception ignored) {
            // Cleanup failures cannot change the assertion result.
        }
    }
}
