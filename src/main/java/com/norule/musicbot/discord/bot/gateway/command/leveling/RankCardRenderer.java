package com.norule.musicbot.discord.bot.gateway.command.leveling;

import com.norule.musicbot.domain.leveling.LevelOptions.RankStyle;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

final class RankCardRenderer {
    private static final int WIDTH = 1000;
    private static final int HEIGHT = 420;
    private static final int MARGIN = 40;
    private static final int CONTENT_WIDTH = WIDTH - 2 * MARGIN;
    static final String BRAND = "NoRule Bot";

    byte[] render(Card data, BufferedImage avatar, BufferedImage artwork, RankStyle style) throws IOException {
        RankCardText text = RankCardText.bundled();
        BufferedImage card = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = card.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            Palette palette = Palette.from(style);
            background(graphics, artwork, palette);
            header(graphics, text, data, avatar, palette);
            metrics(graphics, text, data.stats(), 130, 86, palette, true);
            progress(graphics, text, data.progress(), palette);
            metrics(graphics, text, data.sources(), 339, 57, palette, false);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(png)) {
            if (!ImageIO.write(card, "png", output)) throw new IOException("PNG writer unavailable");
        }
        return png.toByteArray();
    }

    private static void background(Graphics2D graphics, BufferedImage artwork, Palette palette) {
        graphics.setColor(palette.base());
        graphics.fillRect(0, 0, WIDTH, HEIGHT);
        if (artwork != null) {
            cover(graphics, artwork, 0, 0, WIDTH, HEIGHT);
            graphics.setColor(alpha(palette.base(), 225));
            graphics.fillRect(0, 0, WIDTH, HEIGHT);
        }
        graphics.setPaint(new GradientPaint(0, 0, alpha(palette.accent(), 30), WIDTH, HEIGHT, alpha(palette.accent(), 0)));
        graphics.fillRect(0, 0, WIDTH, HEIGHT);
        graphics.setColor(palette.accent());
        graphics.fillRect(0, 0, WIDTH, 4);
    }

    private static void header(Graphics2D graphics, RankCardText text, Card data, BufferedImage avatar, Palette palette) {
        graphics.setColor(palette.accent());
        graphics.fillOval(MARGIN, 28, 88, 88);
        var clip = graphics.getClip();
        graphics.clip(new Ellipse2D.Double(MARGIN + 3, 31, 82, 82));
        if (avatar != null) {
            cover(graphics, avatar, MARGIN + 3, 31, 82, 82);
        } else {
            graphics.setColor(palette.surface());
            graphics.fillRect(MARGIN + 3, 31, 82, 82);
            graphics.setColor(palette.secondary());
            graphics.fillOval(72, 49, 24, 24);
            graphics.fillRoundRect(62, 77, 44, 27, 21, 21);
        }
        graphics.setClip(clip);
        draw(graphics, text, data.displayName(), 148, 65, 610, palette.primary(), 33, true, false);
        draw(graphics, text, data.username(), 148, 98, 610, palette.secondary(), 20, false, false);
        graphics.setColor(palette.surface());
        graphics.fillRoundRect(807, 49, 153, 40, 16, 16);
        draw(graphics, text, BRAND, 823, 76, 121, palette.primary(), 19, true, true);
    }

    private static void metrics(Graphics2D graphics, RankCardText text, List<Metric> metrics, int y, int height,
                                Palette palette, boolean headline) {
        int width = (CONTENT_WIDTH - 16 * (metrics.size() - 1)) / metrics.size();
        for (int i = 0; i < metrics.size(); i++) {
            int x = MARGIN + (width + 16) * i;
            Metric metric = metrics.get(i);
            graphics.setColor(palette.surface());
            graphics.fillRoundRect(x, y, width, height, 18, 18);
            draw(graphics, text, metric.label(), x + 16, y + (headline ? 27 : 22), width - 32,
                    palette.secondary(), headline ? 17 : 15, false, false);
            int valueSize = headline ? (metric.value().length() > 12 ? 28 : 34) : 21;
            draw(graphics, text, metric.value(), x + 16, y + (headline ? 69 : 47), width - 32,
                    palette.primary(), valueSize, true, false);
        }
    }

    private static void progress(Graphics2D graphics, RankCardText text, Progress progress, Palette palette) {
        draw(graphics, text, progress.label(), MARGIN, 254, 775, palette.primary(), 21, true, false);
        draw(graphics, text, progress.percent(), 820, 254, 140, palette.primary(), 24, true, true);
        graphics.setColor(palette.track());
        graphics.fillRoundRect(MARGIN, 271, CONTENT_WIDTH, 12, 12, 12);
        int filled = (int) Math.round(CONTENT_WIDTH * progress.fraction());
        if (filled > 0) {
            graphics.setColor(palette.accent());
            graphics.fillRoundRect(MARGIN, 271, filled, 12, 12, 12);
        }
        draw(graphics, text, progress.remaining(), MARGIN, 312, CONTENT_WIDTH, palette.secondary(), 17, false, false);
    }

    private static void cover(Graphics2D graphics, BufferedImage image, int x, int y, int width, int height) {
        double scale = Math.max((double) width / image.getWidth(), (double) height / image.getHeight());
        int cropWidth = Math.max(1, (int) Math.round(width / scale));
        int cropHeight = Math.max(1, (int) Math.round(height / scale));
        int left = (image.getWidth() - cropWidth) / 2;
        int top = (image.getHeight() - cropHeight) / 2;
        graphics.drawImage(image, x, y, x + width, y + height, left, top, left + cropWidth, top + cropHeight, null);
    }

    private static void draw(Graphics2D graphics, RankCardText text, String value, int x, int y, int width,
                             Color color, int size, boolean bold, boolean alignRight) {
        var layout = text.fit(value, graphics.getFontRenderContext(), size, bold, width);
        if (layout == null) return;
        double left = x - Math.min(0, layout.getBounds().getMinX());
        if (alignRight) left += width - RankCardText.width(layout);
        graphics.setColor(color);
        layout.draw(graphics, (float) left, y);
    }

    private static Color alpha(Color color, int opacity) {
        return new Color(color.getRed(), color.getGreen(), color.getBlue(), opacity);
    }

    record Metric(String label, String value) {}
    record Progress(String label, String remaining, String percent, double fraction) {}
    record Card(String displayName, String username, List<Metric> stats, Progress progress, List<Metric> sources) {}

    private record Palette(Color base, Color accent, Color surface, Color track, Color primary, Color secondary) {
        private static Palette from(RankStyle style) {
            Color base = new Color(style.background());
            Color accent = new Color(style.accent());
            boolean light = .2126 * base.getRed() + .7152 * base.getGreen() + .0722 * base.getBlue() > 150;
            return light
                    ? new Palette(base, accent, new Color(0xEDF4F3), new Color(0xCEDDDA), new Color(0x142024), new Color(0x34474D))
                    : new Palette(base, accent, new Color(0x203436), new Color(0x365052), new Color(0xF3F7F8), new Color(0xB6CCCB));
        }
    }
}
