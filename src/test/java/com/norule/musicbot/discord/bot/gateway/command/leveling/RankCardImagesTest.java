package com.norule.musicbot.discord.bot.gateway.command.leveling;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class RankCardImagesTest {
    @Test
    void downloadsValidImagesAndRejectsOversizedOrStalledResponses() throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] image = png(24, 32);
        byte[] oversized = png(1, 513);
        var release = new CountDownLatch(1);
        server.createContext("/valid", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, image.length);
                exchange.getResponseBody().write(image);
            }
        });
        server.createContext("/redirect", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Location", "/valid");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.createContext("/dimensions", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, oversized.length);
                exchange.getResponseBody().write(oversized);
            }
        });
        server.createContext("/too-big", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(new byte[1_048_577]);
            }
        });
        server.createContext("/stalled", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(image[0]);
                exchange.getResponseBody().flush();
                release.await(8, TimeUnit.SECONDS);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });

        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            var avatar = RankCardImages.download(url + "/valid", 512);
            assertNotNull(avatar);
            assertEquals(24, avatar.getWidth());
            assertEquals(32, avatar.getHeight());
            assertNull(RankCardImages.download(url + "/redirect", 512));
            assertNull(RankCardImages.download(url + "/dimensions", 512));
            assertNull(RankCardImages.download(url + "/too-big", 512));
            assertTimeout(Duration.ofSeconds(5), () -> assertNull(RankCardImages.download(url + "/stalled", 512)));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    private static byte[] png(int width, int height) throws IOException {
        var bytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", bytes));
        return bytes.toByteArray();
    }
}
