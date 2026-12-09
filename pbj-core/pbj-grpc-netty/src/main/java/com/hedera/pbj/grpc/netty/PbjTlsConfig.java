// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.codec.http2.Http2SecurityUtil;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.IdentityCipherSuiteFilter;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;

/**
 * TLS for a listener: the server's key and certificate, protocols and ciphers, and optional client certificates
 * (mutual TLS). Immutable. ALPN offers {@code h2} and {@code http/1.1}. A client's verified certificate chain is
 * available to services as {@code RequestOptions.remoteCertificateChain()}.
 *
 * <pre>{@code
 * PbjTlsConfig tls = PbjTlsConfig.fromPem(Path.of("server.crt"), Path.of("server.key"))
 *         .protocols("TLSv1.2", "TLSv1.3")
 *         .ciphers("TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384", "TLS_AES_256_GCM_SHA384")
 *         .build();
 * }</pre>
 *
 * <p>Uses the JDK's TLS implementation. The configuration is checked, and PEM files are read, when it is built.
 */
public final class PbjTlsConfig {
    /** Whether the server asks clients for a certificate. */
    public enum ClientAuth {
        /** Clients are not asked for a certificate. */
        NONE,
        /** Clients are asked for a certificate, but may connect without one. A certificate given must be trusted. */
        OPTIONAL,
        /** Clients must present a trusted certificate. */
        REQUIRE
    }

    /** The default handshake timeout. */
    public static final Duration DEFAULT_HANDSHAKE_TIMEOUT = Duration.ofSeconds(10);

    private final List<String> protocols;
    private final List<String> ciphers;
    private final ClientAuth clientAuth;
    private final Duration handshakeTimeout;
    private final SslContext sslContext;

    private PbjTlsConfig(@NonNull final Builder builder, @NonNull final SslContext sslContext) {
        this.protocols = builder.protocols;
        this.ciphers = builder.ciphers;
        this.clientAuth = builder.clientAuth;
        this.handshakeTimeout = builder.handshakeTimeout;
        this.sslContext = sslContext;
    }

    /**
     * Start a configuration with the server's certificate chain and private key from PEM files.
     *
     * @param certChain the certificate chain, server certificate first, in PEM
     * @param key the private key for the server certificate, in PKCS#8 PEM, unencrypted
     * @return a new builder
     */
    @NonNull
    public static Builder fromPem(@NonNull final Path certChain, @NonNull final Path key) {
        return new Builder(requireNonNull(certChain, "certChain"), requireNonNull(key, "key"), null);
    }

    /**
     * Start a configuration with the server's key and certificate from a key manager factory.
     *
     * @param keyManager an initialized key manager factory
     * @return a new builder
     */
    @NonNull
    public static Builder fromKeyManager(@NonNull final KeyManagerFactory keyManager) {
        return new Builder(null, null, requireNonNull(keyManager, "keyManager"));
    }

    /**
     * Get the enabled protocols.
     *
     * @return the protocols, or empty for the JDK defaults
     */
    @NonNull
    public List<String> protocols() {
        return protocols;
    }

    /**
     * Get the enabled cipher suites.
     *
     * @return the cipher suites, or empty for the HTTP/2-safe defaults the JDK supports
     */
    @NonNull
    public List<String> ciphers() {
        return ciphers;
    }

    /**
     * Get whether clients are asked for a certificate.
     *
     * @return the client authentication mode
     */
    @NonNull
    public ClientAuth clientAuth() {
        return clientAuth;
    }

    /**
     * Get how long a TLS handshake may take before the connection is closed.
     *
     * @return the timeout
     */
    @NonNull
    public Duration handshakeTimeout() {
        return handshakeTimeout;
    }

    /** Get the Netty context that creates each connection's TLS engine. */
    @NonNull
    SslContext sslContext() {
        return sslContext;
    }

    /** Builds a {@link PbjTlsConfig}. */
    public static final class Builder {
        private final Path certChain;
        private final Path key;
        private final KeyManagerFactory keyManager;
        private List<String> protocols = List.of();
        private List<String> ciphers = List.of();
        private ClientAuth clientAuth = ClientAuth.NONE;
        private Path trustPem;
        private TrustManagerFactory trustManager;
        private Duration handshakeTimeout = DEFAULT_HANDSHAKE_TIMEOUT;

        private Builder(
                @Nullable final Path certChain,
                @Nullable final Path key,
                @Nullable final KeyManagerFactory keyManager) {
            this.certChain = certChain;
            this.key = key;
            this.keyManager = keyManager;
        }

        /**
         * Set the enabled protocols, for example {@code "TLSv1.2", "TLSv1.3"}. Default: the JDK's defaults.
         *
         * @param protocols the protocols
         * @return this builder
         */
        @NonNull
        public Builder protocols(@NonNull final String... protocols) {
            this.protocols = nonEmpty(protocols, "protocols");
            return this;
        }

        /**
         * Set the enabled cipher suites, exactly; include TLSv1.3 suites if TLSv1.3 is enabled. Default: the
         * cipher suites HTTP/2 allows that the JDK supports.
         *
         * @param ciphers the cipher suite names
         * @return this builder
         */
        @NonNull
        public Builder ciphers(@NonNull final String... ciphers) {
            this.ciphers = nonEmpty(ciphers, "ciphers");
            return this;
        }

        /**
         * Set whether clients are asked for a certificate. Default {@link ClientAuth#NONE}. With
         * {@link ClientAuth#OPTIONAL} or {@link ClientAuth#REQUIRE}, client certificates are checked against
         * {@link #trustPem(Path)} or {@link #trustManager(TrustManagerFactory)}, one of which must be set.
         *
         * @param clientAuth the client authentication mode
         * @return this builder
         */
        @NonNull
        public Builder clientAuth(@NonNull final ClientAuth clientAuth) {
            this.clientAuth = requireNonNull(clientAuth, "clientAuth");
            return this;
        }

        /**
         * Trust client certificates issued by the certificates in a PEM file. Replaces any trust manager set.
         *
         * @param trustedCerts the trusted certificates, in PEM
         * @return this builder
         */
        @NonNull
        public Builder trustPem(@NonNull final Path trustedCerts) {
            this.trustPem = requireNonNull(trustedCerts, "trustedCerts");
            this.trustManager = null;
            return this;
        }

        /**
         * Check client certificates with a trust manager factory. Replaces any PEM trust set.
         *
         * @param trustManager an initialized trust manager factory
         * @return this builder
         */
        @NonNull
        public Builder trustManager(@NonNull final TrustManagerFactory trustManager) {
            this.trustManager = requireNonNull(trustManager, "trustManager");
            this.trustPem = null;
            return this;
        }

        /**
         * Set how long a TLS handshake may take before the connection is closed. Default
         * {@link #DEFAULT_HANDSHAKE_TIMEOUT}.
         *
         * @param timeout the timeout
         * @return this builder
         */
        @NonNull
        public Builder handshakeTimeout(@NonNull final Duration timeout) {
            requireNonNull(timeout, "timeout");
            if (timeout.isNegative() || timeout.isZero()) {
                throw new IllegalArgumentException("handshakeTimeout must be positive");
            }
            this.handshakeTimeout = timeout;
            return this;
        }

        /**
         * Build the configuration, reading any PEM files.
         *
         * @return the configuration
         * @throws IllegalArgumentException if a file cannot be read, does not hold valid certificates or a key, a
         *     protocol or cipher suite is not supported, client authentication is on without trust, or trust is set
         *     with client authentication off
         */
        @NonNull
        public PbjTlsConfig build() {
            if (keyManager == null) {
                readable(requireNonNull(certChain), "certificate chain");
                readable(requireNonNull(key), "private key");
            }
            final boolean trustSet = trustPem != null || trustManager != null;
            if (clientAuth != ClientAuth.NONE && !trustSet) {
                // Otherwise the JDK's default trust store would accept any publicly issued client certificate.
                throw new IllegalArgumentException("clientAuth " + clientAuth + " needs trustPem or trustManager");
            }
            if (clientAuth == ClientAuth.NONE && trustSet) {
                throw new IllegalArgumentException(
                        "trustPem or trustManager is only used with clientAuth OPTIONAL" + " or REQUIRE");
            }
            if (trustPem != null) {
                readable(trustPem, "trusted certificates");
            }
            final SslContext context;
            try {
                context = sslContextBuilder().build();
                // Creating an engine applies the protocols and cipher suites, so unsupported names fail now.
                final SSLEngine engine = context.newEngine(ByteBufAllocator.DEFAULT);
                engine.closeOutbound();
            } catch (final SSLException | RuntimeException e) {
                throw new IllegalArgumentException("Invalid TLS configuration: " + e.getMessage(), e);
            }
            return new PbjTlsConfig(this, context);
        }

        /** Configure Netty's builder. Reads the PEM files. */
        @NonNull
        private SslContextBuilder sslContextBuilder() {
            final SslContextBuilder ssl = keyManager != null
                    ? SslContextBuilder.forServer(keyManager)
                    : SslContextBuilder.forServer(
                            requireNonNull(certChain).toFile(),
                            requireNonNull(key).toFile());
            ssl.sslProvider(SslProvider.JDK)
                    .clientAuth(
                            switch (clientAuth) {
                                case NONE -> io.netty.handler.ssl.ClientAuth.NONE;
                                case OPTIONAL -> io.netty.handler.ssl.ClientAuth.OPTIONAL;
                                case REQUIRE -> io.netty.handler.ssl.ClientAuth.REQUIRE;
                            })
                    .applicationProtocolConfig(new ApplicationProtocolConfig(
                            ApplicationProtocolConfig.Protocol.ALPN,
                            // Without a common protocol, select none; the server then detects it from the bytes.
                            ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                            ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                            ApplicationProtocolNames.HTTP_2,
                            ApplicationProtocolNames.HTTP_1_1));
            if (!protocols.isEmpty()) {
                ssl.protocols(protocols);
            }
            if (ciphers.isEmpty()) {
                ssl.ciphers(Http2SecurityUtil.CIPHERS, SupportedCipherSuiteFilter.INSTANCE);
            } else {
                ssl.ciphers(ciphers, IdentityCipherSuiteFilter.INSTANCE);
            }
            if (trustPem != null) {
                ssl.trustManager(trustPem.toFile());
            } else if (trustManager != null) {
                ssl.trustManager(trustManager);
            }
            return ssl;
        }

        private static void readable(@NonNull final Path file, @NonNull final String what) {
            if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
                throw new IllegalArgumentException("TLS " + what + " file is not readable: " + file);
            }
        }

        @NonNull
        private static List<String> nonEmpty(@NonNull final String[] values, @NonNull final String name) {
            requireNonNull(values, name);
            if (values.length == 0) {
                throw new IllegalArgumentException(name + " must not be empty");
            }
            return List.of(values);
        }
    }
}
