// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.handler.codec.http2.Http2SecurityUtil;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.IdentityCipherSuiteFilter;
import io.netty.handler.ssl.JdkSslContext;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;

/**
 * How a {@link PbjNettyGrpcClient} secures its connection: plaintext, or TLS with HTTP/2 chosen by ALPN. With TLS, the
 * server certificate's host name is checked against the client's authority host unless
 * {@link PbjNettyGrpcClient.Builder#hostnameVerification(boolean)} turns that off.
 *
 * <ul>
 *   <li>{@link #disabled()}: plaintext HTTP/2 (h2c). The default.
 *   <li>{@link #system()}: TLS, trusting the JDK's default certificate authorities.
 *   <li>{@link #of(TrustManagerFactory)}: TLS, trusting what the trust managers trust, for example a private CA or a
 *       pinned certificate.
 *   <li>{@link #of(SSLContext)}: TLS with a fully configured JDK {@link SSLContext}, including any client key for
 *       mutual TLS.
 *   <li>{@link #insecureTrustAll()}: TLS that trusts any server certificate and does not check its host name. For
 *       tests only.
 * </ul>
 */
public final class PbjClientTls {
    private static final PbjClientTls DISABLED = new PbjClientTls(Mode.DISABLED, null, null);
    private static final PbjClientTls SYSTEM = new PbjClientTls(Mode.SYSTEM, null, null);
    private static final PbjClientTls INSECURE = new PbjClientTls(Mode.INSECURE_TRUST_ALL, null, null);

    /** The kinds of client TLS. */
    private enum Mode {
        DISABLED,
        SYSTEM,
        SSL_CONTEXT,
        TRUST_MANAGER,
        INSECURE_TRUST_ALL
    }

    /** The JDK's name for checking a server certificate's host name as HTTPS does. */
    private static final String HTTPS_IDENTIFICATION = "HTTPS";

    private final Mode mode;

    @Nullable
    private final SSLContext sslContext;

    @Nullable
    private final TrustManagerFactory trustManager;

    private PbjClientTls(
            @NonNull final Mode mode,
            @Nullable final SSLContext sslContext,
            @Nullable final TrustManagerFactory trustManager) {
        this.mode = mode;
        this.sslContext = sslContext;
        this.trustManager = trustManager;
    }

    /**
     * Plaintext HTTP/2, with no TLS.
     *
     * @return plaintext
     */
    @NonNull
    public static PbjClientTls disabled() {
        return DISABLED;
    }

    /**
     * TLS trusting the JDK's default certificate authorities.
     *
     * @return TLS with system trust
     */
    @NonNull
    public static PbjClientTls system() {
        return SYSTEM;
    }

    /**
     * TLS with a configured JDK context. Its trust managers, key managers (for mutual TLS), protocols and cipher
     * suites are used as they are.
     *
     * @param sslContext the context
     * @return TLS with this context
     */
    @NonNull
    public static PbjClientTls of(@NonNull final SSLContext sslContext) {
        return new PbjClientTls(Mode.SSL_CONTEXT, requireNonNull(sslContext, "sslContext"), null);
    }

    /**
     * TLS trusting what these trust managers trust.
     *
     * @param trustManager the initialized trust manager factory
     * @return TLS with this trust
     */
    @NonNull
    public static PbjClientTls of(@NonNull final TrustManagerFactory trustManager) {
        return new PbjClientTls(Mode.TRUST_MANAGER, null, requireNonNull(trustManager, "trustManager"));
    }

    /**
     * TLS that trusts any server certificate and never checks its host name. Insecure: for tests only.
     *
     * @return TLS without verification
     */
    @NonNull
    public static PbjClientTls insecureTrustAll() {
        return INSECURE;
    }

    /**
     * Check whether TLS is used.
     *
     * @return false for {@link #disabled()}
     */
    public boolean isEnabled() {
        return mode != Mode.DISABLED;
    }

    /**
     * Whether the server's host name is checked: if asked, and never for {@link #insecureTrustAll()}.
     *
     * @param hostnameVerification whether the client asks for the check
     * @return true if checked
     */
    boolean verifiesHostname(final boolean hostnameVerification) {
        return hostnameVerification && mode != Mode.INSECURE_TRUST_ALL;
    }

    /**
     * Build the Netty TLS context, offering only HTTP/2 with ALPN.
     *
     * @param hostnameVerification whether the server certificate must match the server name; ignored, and never
     *     checked, for {@link #insecureTrustAll()}
     * @return the context, or null for plaintext
     * @throws SSLException if the context cannot be built
     */
    @Nullable
    SslContext toNettyContext(final boolean hostnameVerification) throws SSLException {
        final String endpointIdentification = verifiesHostname(hostnameVerification) ? HTTPS_IDENTIFICATION : null;
        final ApplicationProtocolConfig alpn = new ApplicationProtocolConfig(
                ApplicationProtocolConfig.Protocol.ALPN,
                ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                ApplicationProtocolNames.HTTP_2);
        return switch (mode) {
            case DISABLED -> null;
            // The client sets the endpoint identification on each engine, as a plain JdkSslContext leaves it unset.
            case SSL_CONTEXT ->
                new JdkSslContext(
                        requireNonNull(sslContext),
                        true,
                        null,
                        IdentityCipherSuiteFilter.INSTANCE,
                        alpn,
                        ClientAuth.NONE,
                        null,
                        false);
            case SYSTEM, TRUST_MANAGER, INSECURE_TRUST_ALL -> {
                final SslContextBuilder builder = SslContextBuilder.forClient()
                        .sslProvider(SslProvider.JDK)
                        .ciphers(Http2SecurityUtil.CIPHERS, SupportedCipherSuiteFilter.INSTANCE)
                        .applicationProtocolConfig(alpn)
                        .endpointIdentificationAlgorithm(endpointIdentification);
                if (mode == Mode.TRUST_MANAGER) {
                    builder.trustManager(trustManager);
                } else if (mode == Mode.INSECURE_TRUST_ALL) {
                    builder.trustManager(InsecureTrustManagerFactory.INSTANCE);
                }
                yield builder.build();
            }
        };
    }

    @Override
    public String toString() {
        return "PbjClientTls[" + mode + "]";
    }
}
