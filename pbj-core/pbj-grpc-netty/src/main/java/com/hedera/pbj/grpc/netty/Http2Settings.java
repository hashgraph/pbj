// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;

/**
 * HTTP/2 settings and protocol limits for a listener.
 *
 * @param initialWindowSize the stream flow-control window advertised in {@code SETTINGS_INITIAL_WINDOW_SIZE}, in
 *     bytes. Default 1 MiB, as grpc-java's {@code flowControlWindow}.
 * @param connectionWindowSize the connection-level flow-control window, in bytes. Default 1 MiB.
 * @param maxFrameSize {@code SETTINGS_MAX_FRAME_SIZE}, between 16384 and 16777215. Default 16384 (the HTTP/2
 *     default).
 * @param maxHeaderListSize {@code SETTINGS_MAX_HEADER_LIST_SIZE}, in bytes. Default 8192, as grpc-java.
 * @param maxConcurrentStreams {@code SETTINGS_MAX_CONCURRENT_STREAMS}; streams over the limit are refused with
 *     {@code REFUSED_STREAM}. Default {@link Integer#MAX_VALUE} (unlimited), as grpc-java.
 * @param maxRstFramesPerWindow the most {@code RST_STREAM} frames a client may send in {@code rstWindow} before the
 *     connection is closed (rapid reset protection); 0 disables the check. Default 200, as Netty.
 * @param rstWindow the window for {@code maxRstFramesPerWindow}, at least one second. Default 30 seconds, as Netty.
 * @param maxConsecutiveEmptyDataFrames the most consecutive empty {@code DATA} frames a client may send before the
 *     connection is closed; 0 disables the check. Default 2, as Netty.
 */
public record Http2Settings(
        int initialWindowSize,
        int connectionWindowSize,
        int maxFrameSize,
        int maxHeaderListSize,
        int maxConcurrentStreams,
        int maxRstFramesPerWindow,
        @NonNull Duration rstWindow,
        int maxConsecutiveEmptyDataFrames) {
    /** One mebibyte. */
    private static final int MIB = 1024 * 1024;

    /** The smallest {@code SETTINGS_MAX_FRAME_SIZE} allowed by HTTP/2. */
    private static final int MIN_MAX_FRAME_SIZE = 16_384;

    /** The largest {@code SETTINGS_MAX_FRAME_SIZE} allowed by HTTP/2. */
    private static final int MAX_MAX_FRAME_SIZE = 16_777_215;

    /** The HTTP/2 default window size. */
    private static final int DEFAULT_HTTP2_WINDOW = 65_535;

    /** The default settings. */
    public static final Http2Settings DEFAULT = builder().build();

    /** Validates the arguments. */
    public Http2Settings {
        requireNonNull(rstWindow, "rstWindow");
        if (initialWindowSize < 0) {
            throw new IllegalArgumentException("initialWindowSize must not be negative");
        }
        if (connectionWindowSize < DEFAULT_HTTP2_WINDOW) {
            throw new IllegalArgumentException("connectionWindowSize must be at least " + DEFAULT_HTTP2_WINDOW);
        }
        if (maxFrameSize < MIN_MAX_FRAME_SIZE || maxFrameSize > MAX_MAX_FRAME_SIZE) {
            throw new IllegalArgumentException(
                    "maxFrameSize must be between " + MIN_MAX_FRAME_SIZE + " and " + MAX_MAX_FRAME_SIZE);
        }
        if (maxHeaderListSize <= 0) {
            throw new IllegalArgumentException("maxHeaderListSize must be positive");
        }
        if (maxConcurrentStreams <= 0) {
            throw new IllegalArgumentException("maxConcurrentStreams must be positive");
        }
        if (maxRstFramesPerWindow < 0) {
            throw new IllegalArgumentException("maxRstFramesPerWindow must not be negative");
        }
        if (rstWindow.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("rstWindow must be at least one second");
        }
        if (maxConsecutiveEmptyDataFrames < 0) {
            throw new IllegalArgumentException("maxConsecutiveEmptyDataFrames must not be negative");
        }
    }

    /**
     * Create a builder with every setting at its default.
     *
     * @return a new builder
     */
    @NonNull
    public static Builder builder() {
        return new Builder();
    }

    /** Builds {@link Http2Settings}. Every setting starts at its default. */
    public static final class Builder {
        private int initialWindowSize = MIB;
        private int connectionWindowSize = MIB;
        private int maxFrameSize = MIN_MAX_FRAME_SIZE;
        private int maxHeaderListSize = 8192;
        private int maxConcurrentStreams = Integer.MAX_VALUE;
        private int maxRstFramesPerWindow = 200;
        private Duration rstWindow = Duration.ofSeconds(30);
        private int maxConsecutiveEmptyDataFrames = 2;

        private Builder() {}

        /**
         * Set the stream flow-control window.
         *
         * @param bytes the window, in bytes
         * @return this builder
         */
        @NonNull
        public Builder initialWindowSize(final int bytes) {
            this.initialWindowSize = bytes;
            return this;
        }

        /**
         * Set the connection flow-control window.
         *
         * @param bytes the window, in bytes, at least 65535
         * @return this builder
         */
        @NonNull
        public Builder connectionWindowSize(final int bytes) {
            this.connectionWindowSize = bytes;
            return this;
        }

        /**
         * Set {@code SETTINGS_MAX_FRAME_SIZE}.
         *
         * @param bytes the largest frame payload, between 16384 and 16777215
         * @return this builder
         */
        @NonNull
        public Builder maxFrameSize(final int bytes) {
            this.maxFrameSize = bytes;
            return this;
        }

        /**
         * Set {@code SETTINGS_MAX_HEADER_LIST_SIZE}.
         *
         * @param bytes the largest header list, in bytes
         * @return this builder
         */
        @NonNull
        public Builder maxHeaderListSize(final int bytes) {
            this.maxHeaderListSize = bytes;
            return this;
        }

        /**
         * Set {@code SETTINGS_MAX_CONCURRENT_STREAMS}.
         *
         * @param streams the most concurrent streams per connection
         * @return this builder
         */
        @NonNull
        public Builder maxConcurrentStreams(final int streams) {
            this.maxConcurrentStreams = streams;
            return this;
        }

        /**
         * Set the rapid reset limit.
         *
         * @param frames the most {@code RST_STREAM} frames per {@link #rstWindow}, or 0 to disable the check
         * @return this builder
         */
        @NonNull
        public Builder maxRstFramesPerWindow(final int frames) {
            this.maxRstFramesPerWindow = frames;
            return this;
        }

        /**
         * Set the window for the rapid reset limit.
         *
         * @param window the window, at least one second; whole seconds are used
         * @return this builder
         */
        @NonNull
        public Builder rstWindow(@NonNull final Duration window) {
            this.rstWindow = requireNonNull(window, "window");
            return this;
        }

        /**
         * Set the limit on consecutive empty {@code DATA} frames.
         *
         * @param frames the most consecutive empty frames, or 0 to disable the check
         * @return this builder
         */
        @NonNull
        public Builder maxConsecutiveEmptyDataFrames(final int frames) {
            this.maxConsecutiveEmptyDataFrames = frames;
            return this;
        }

        /**
         * Build the settings.
         *
         * @return the settings
         * @throws IllegalArgumentException if a setting is out of range
         */
        @NonNull
        public Http2Settings build() {
            return new Http2Settings(
                    initialWindowSize,
                    connectionWindowSize,
                    maxFrameSize,
                    maxHeaderListSize,
                    maxConcurrentStreams,
                    maxRstFramesPerWindow,
                    rstWindow,
                    maxConsecutiveEmptyDataFrames);
        }
    }
}
