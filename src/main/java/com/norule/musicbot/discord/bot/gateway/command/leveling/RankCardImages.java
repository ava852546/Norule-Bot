package com.norule.musicbot.discord.bot.gateway.command.leveling;

import okhttp3.OkHttpClient;
import okhttp3.Request;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Duration;

final class RankCardImages {
    private static final int MAX_IMAGE_BYTES = 1_048_576;
    private static final int MAX_IMAGE_PIXELS = 2_000_000;
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(Duration.ofMillis(1500))
            .callTimeout(Duration.ofSeconds(2))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build();

    private RankCardImages() {}

    static BufferedImage download(String url, int maxEdge) {
        if (url.isBlank()) return null;
        try (var response = HTTP.newCall(new Request.Builder().url(url).build()).execute()) {
            var body = response.body();
            if (!response.isSuccessful() || body == null || body.contentLength() > MAX_IMAGE_BYTES) return null;
            byte[] bytes = body.byteStream().readNBytes(MAX_IMAGE_BYTES + 1);
            if (bytes.length > MAX_IMAGE_BYTES) return null;
            return decode(bytes, maxEdge);
        } catch (IOException | IllegalArgumentException ignored) {
            // An unavailable or invalid CDN image uses the card's built-in artwork.
            return null;
        }
    }

    private static BufferedImage decode(byte[] bytes, int maxEdge) throws IOException {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) return null;
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width > maxEdge || height > maxEdge || (long) width * height > MAX_IMAGE_PIXELS) return null;
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }
}
