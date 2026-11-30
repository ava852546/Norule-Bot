package com.norule.musicbot.discord.bot.gateway.command.leveling;

import com.norule.musicbot.domain.leveling.LevelOptions.RankStyle;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.List;

final class RankCardRenderer {
    private static final Color TEXT = new Color(0xF3F7F8);
    private static final Color SECONDARY = new Color(0xA7BDC1);
    private static final Font FONT = new Font(Font.SANS_SERIF, Font.PLAIN, 16);
    private static final int MAX_IMAGE_BYTES = 1_048_576;

    byte[] render(String displayName, String username, BufferedImage avatar, List<Metric> metrics,
                  String progress, double fraction, String breakdown, RankStyle style) throws IOException {
        BufferedImage card = new BufferedImage(780, 330, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = card.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            Color background = new Color(style.background());
            Color accent = new Color(style.accent());
            boolean light = background.getRed() * .2126 + background.getGreen() * .7152 + background.getBlue() * .0722 > 150;
            Color foreground = light ? new Color(0x142024) : TEXT;
            Color secondary = light ? new Color(0x34474D) : SECONDARY;
            graphics.setColor(background);
            graphics.fillRect(0, 0, card.getWidth(), card.getHeight());
            BufferedImage artwork = artwork(style);
            if (artwork != null) {
                graphics.setComposite(AlphaComposite.SrcOver.derive(.18f));
                graphics.drawImage(artwork, 0, 0, card.getWidth(), card.getHeight(), null);
                graphics.setComposite(AlphaComposite.SrcOver);
            }
            graphics.setColor(accent);
            graphics.fillRect(0, 0, 6, card.getHeight());
            graphics.setClip(new Ellipse2D.Double(34, 28, 68, 68));
            graphics.setColor(new Color(0x30494B));
            graphics.fillRect(34, 28, 68, 68);
            if (avatar != null) graphics.drawImage(avatar, 34, 28, 68, 68, null);
            graphics.setClip(null);

            draw(graphics, displayName, 124, 58, 620, foreground, 31, true);
            draw(graphics, username, 124, 85, 620, secondary, 17, false);
            graphics.setColor(new Color(0x35484B));
            graphics.drawLine(34, 116, 746, 116);
            for (int i = 0; i < metrics.size(); i++) {
                int x = 34 + 240 * i;
                draw(graphics, metrics.get(i).label(), x, 146, 228, secondary, 17, false);
                draw(graphics, metrics.get(i).value(), x, 184, 228, foreground, 34, true);
            }
            draw(graphics, progress, 34, 230, 712, foreground, 18, true);
            graphics.setColor(new Color(0x35484B));
            graphics.fillRoundRect(34, 245, 712, 10, 10, 10);
            graphics.setColor(accent);
            graphics.fillRoundRect(34, 245, (int) Math.round(712 * fraction), 10, 10, 10);
            draw(graphics, breakdown, 34, 292, 712, secondary, 18, false);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        if (!ImageIO.write(card, "png", png)) throw new IOException("PNG writer unavailable");
        return png.toByteArray();
    }

    private static BufferedImage artwork(RankStyle style) {
        if (style.image().isBlank()) return null;
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create(style.image()).toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(1_500);
            connection.setReadTimeout(1_500);
            if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > MAX_IMAGE_BYTES) return null;
            byte[] content;
            try (var body = connection.getInputStream()) {
                content = body.readNBytes(MAX_IMAGE_BYTES + 1);
            }
            if (content.length > MAX_IMAGE_BYTES) return null;
            try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(content))) {
                var readers = ImageIO.getImageReaders(stream);
                if (!readers.hasNext()) return null;
                var reader = readers.next();
                try {
                    reader.setInput(stream, true, true);
                    if ((long) reader.getWidth(0) * reader.getHeight(0) > 2_000_000) return null;
                    return reader.read(0);
                } finally {
                    reader.dispose();
                }
            }
        } catch (IOException | IllegalArgumentException ignored) {
            return null; // A missing background uses the configured base color.
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static void draw(Graphics2D graphics, String value, int x, int y, int width,
                             Color color, int size, boolean bold) {
        graphics.setColor(color);
        graphics.setFont(FONT.deriveFont(bold ? Font.BOLD : Font.PLAIN, (float) size));
        var metrics = graphics.getFontMetrics();
        if (metrics.stringWidth(value) > width) {
            int end = value.length();
            while (end > 0 && metrics.stringWidth(value.substring(0, end) + "…") > width) {
                end = value.offsetByCodePoints(end, -1);
            }
            value = value.substring(0, end) + "…";
        }
        graphics.drawString(value, x, y);
    }

    record Metric(String label, String value) {}
}
