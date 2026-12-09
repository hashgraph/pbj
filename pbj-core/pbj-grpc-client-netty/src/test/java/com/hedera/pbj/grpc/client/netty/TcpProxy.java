// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A TCP proxy on loopback for tests. It can black-hole every connection, dropping all bytes in both directions without
 * closing anything, as a dead peer or a broken network would; and it can drop every connection at once.
 */
final class TcpProxy implements AutoCloseable {
    private final ServerSocket listener;
    private final int targetPort;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private volatile boolean blackHole;

    TcpProxy(final int targetPort) throws IOException {
        this.targetPort = targetPort;
        this.listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().name("tcp-proxy-accept").start(this::acceptLoop);
    }

    int port() {
        return listener.getLocalPort();
    }

    /** Drop every byte from now on, in both directions, keeping the connections open. */
    void blackHole() {
        blackHole = true;
    }

    /** Close every proxied connection. New connections are still accepted. */
    void dropConnections() throws IOException {
        for (final Socket socket : sockets) {
            socket.close();
        }
    }

    @Override
    public void close() throws IOException {
        listener.close();
        dropConnections();
    }

    private void acceptLoop() {
        while (!listener.isClosed()) {
            try {
                final Socket client = listener.accept();
                final Socket server = new Socket(InetAddress.getLoopbackAddress(), targetPort);
                sockets.add(client);
                sockets.add(server);
                Thread.ofVirtual().start(() -> pump(client, server));
                Thread.ofVirtual().start(() -> pump(server, client));
            } catch (final IOException e) {
                // Closed, or the target refused: try the next connection.
            }
        }
    }

    private void pump(final Socket from, final Socket to) {
        final byte[] buffer = new byte[16 * 1024];
        try (from;
                to) {
            final InputStream in = from.getInputStream();
            final OutputStream out = to.getOutputStream();
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (!blackHole) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
            }
        } catch (final IOException e) {
            // Either side closed.
        } finally {
            sockets.remove(from);
            sockets.remove(to);
        }
    }
}
