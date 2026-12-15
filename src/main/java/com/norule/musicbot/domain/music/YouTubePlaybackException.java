package com.norule.musicbot.domain.music;

public final class YouTubePlaybackException extends Exception {
    private final YoutubeFailureCategory category;
    private final Integer httpStatus;
    private final long retryAfterMillis;
    private final boolean transportCooldown;
    private final YouTubePlaybackBackend backend;

    public YouTubePlaybackException(YoutubeFailureCategory category, String message) {
        this(category, message, null, null);
    }

    public YouTubePlaybackException(YoutubeFailureCategory category,
                                    String message,
                                    Integer httpStatus,
                                    Throwable cause) {
        this(category, message, httpStatus, cause, YouTubePlaybackBackend.COMPANION);
    }

    public YouTubePlaybackException(YoutubeFailureCategory category, String message, Integer httpStatus,
                                    Throwable cause, YouTubePlaybackBackend backend) {
        this(category, message, httpStatus, cause, backend, 0, false);
    }

    public YouTubePlaybackException(YoutubeFailureCategory category, String message, Integer httpStatus,
                                    Throwable cause, YouTubePlaybackBackend backend, long retryAfterMillis) {
        this(category, message, httpStatus, cause, backend, retryAfterMillis, false);
    }

    public static YouTubePlaybackException cooldown(boolean transportOnly) {
        return new YouTubePlaybackException(YoutubeFailureCategory.SOURCE_COOLDOWN, "SOURCE_COOLDOWN",
                null, null, YouTubePlaybackBackend.COMPANION, 0, transportOnly);
    }

    public long retryAfterMillis() { return retryAfterMillis; }

    private YouTubePlaybackException(YoutubeFailureCategory category, String message, Integer httpStatus,
                                     Throwable cause, YouTubePlaybackBackend backend, long retryAfterMillis,
                                     boolean transportCooldown) {
        super(message, cause);
        this.retryAfterMillis = retryAfterMillis;
        this.transportCooldown = transportCooldown;
        this.category = category == null ? YoutubeFailureCategory.COMPANION_STREAM_UNAVAILABLE : category;
        this.httpStatus = httpStatus;
        this.backend = backend == null ? YouTubePlaybackBackend.COMPANION : backend;
    }

    public YouTubePlaybackBackend backend() {
        return backend;
    }

    public YoutubeFailureCategory category() {
        return category;
    }

    public Integer httpStatus() {
        return httpStatus;
    }

    public boolean allowsSourceFallback() {
        if (getCause() instanceof InterruptedException || Integer.valueOf(429).equals(httpStatus)
                || backend != YouTubePlaybackBackend.COMPANION) return false;
        if (category == YoutubeFailureCategory.SOURCE_COOLDOWN) return transportCooldown;
        return category == YoutubeFailureCategory.COMPANION_UNAVAILABLE
                || category == YoutubeFailureCategory.COMPANION_TIMEOUT
                || category == YoutubeFailureCategory.COMPANION_STREAM_UNAVAILABLE;
    }
}
