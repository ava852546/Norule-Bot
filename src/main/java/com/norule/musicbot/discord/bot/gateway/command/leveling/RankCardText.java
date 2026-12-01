package com.norule.musicbot.discord.bot.gateway.command.leveling;

import java.awt.Font;
import java.awt.FontFormatException;
import java.awt.font.FontRenderContext;
import java.awt.font.TextAttribute;
import java.awt.font.TextLayout;
import java.io.IOException;
import java.text.AttributedString;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

final class RankCardText {
    private static final String FONT_DIRECTORY = "/fonts/rank-card/";
    private static final Pattern GRAPHEME = Pattern.compile("\\X");
    private static final Pattern LINE_BREAK_OR_CONTROL = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}]");
    private static final Pattern BIDI_CONTROL = Pattern.compile("[\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u206F]");
    private static final int MAX_GRAPHEMES = 160;

    private final Font cjk;
    private final Font emoji;
    private final Font symbols;

    private RankCardText() throws IOException {
        cjk = load("NotoSansCJKtc-Regular.otf");
        emoji = load("NotoEmoji.ttf");
        symbols = load("NotoSansSymbols2-Regular.ttf");
    }

    static RankCardText bundled() throws IOException {
        if (Bundled.FAILURE != null) throw new IOException("Could not initialize rank card fonts", Bundled.FAILURE);
        return Bundled.TEXT;
    }

    TextLayout fit(String value, FontRenderContext context, int size, boolean bold, int width) {
        String cleaned = BIDI_CONTROL.matcher(LINE_BREAK_OR_CONTROL.matcher(value).replaceAll(" ")).replaceAll("");
        if (cleaned.isBlank()) return null;

        Font primary = cjk.deriveFont(bold ? Font.BOLD : Font.PLAIN, (float) size);
        Font emojiFont = emoji.deriveFont((float) size);
        Font symbolFont = symbols.deriveFont((float) size);
        List<GlyphRun> clusters = new ArrayList<>();
        var matcher = GRAPHEME.matcher(cleaned);
        while (clusters.size() < MAX_GRAPHEMES && matcher.find()) {
            String cluster = matcher.group();
            Font face = fontFor(cluster);
            if (face == null) {
                String normalized = Normalizer.normalize(cluster, Normalizer.Form.NFKC);
                if (!normalized.equals(cluster)) {
                    cluster = normalized;
                    face = fontFor(cluster);
                }
            }
            if (face == cjk) clusters.add(new GlyphRun(cluster, primary));
            else if (face == emoji) clusters.add(new GlyphRun(cluster, emojiFont));
            else if (face == symbols) clusters.add(new GlyphRun(cluster, symbolFont));
            else clusters.add(new GlyphRun("?", primary));
        }
        GlyphRun ellipsis = new GlyphRun("…", primary);
        int end = clusters.size();
        if (end == MAX_GRAPHEMES && matcher.end() < cleaned.length()) clusters.add(ellipsis);
        TextLayout layout = layout(clusters, context);
        if (width(layout) <= width) return layout;

        for (int length = end - 1; length >= 0; length--) {
            clusters.subList(length, clusters.size()).clear();
            clusters.add(ellipsis);
            layout = layout(clusters, context);
            if (width(layout) <= width) return layout;
        }
        return null;
    }

    Font fontFor(String cluster) {
        boolean emojiPresentation = cluster.codePoints().anyMatch(cp -> cp == 0xFE0F || Character.isEmojiPresentation(cp));
        if (emojiPresentation && supports(emoji, cluster)) return emoji;
        if (supports(cjk, cluster)) return cjk;
        if (supports(symbols, cluster)) return symbols;
        return supports(emoji, cluster) ? emoji : null;
    }

    private static boolean supports(Font face, String cluster) {
        return cluster.codePoints().allMatch(cp -> face.canDisplay(cp) || cp == 0x200C || cp == 0x200D
                || (cp >= 0xFE00 && cp <= 0xFE0F) || (cp >= 0xE0100 && cp <= 0xE01EF)
                || (cp >= 0xE0020 && cp <= 0xE007F));
    }

    private static TextLayout layout(List<GlyphRun> clusters, FontRenderContext context) {
        StringBuilder text = new StringBuilder();
        for (GlyphRun cluster : clusters) text.append(cluster.text());
        AttributedString attributed = new AttributedString(text.toString());
        int start = 0;
        int end = 0;
        Font font = clusters.getFirst().font();
        for (GlyphRun cluster : clusters) {
            if (cluster.font() != font) {
                attributed.addAttribute(TextAttribute.FONT, font, start, end);
                font = cluster.font();
                start = end;
            }
            end += cluster.text().length();
        }
        attributed.addAttribute(TextAttribute.FONT, font, start, end);
        return new TextLayout(attributed.getIterator(), context);
    }

    static double width(TextLayout layout) {
        var bounds = layout.getBounds();
        return Math.max(layout.getAdvance(), bounds.getMaxX()) - Math.min(0, bounds.getMinX());
    }

    private static Font load(String name) throws IOException {
        try (var stream = RankCardText.class.getResourceAsStream(FONT_DIRECTORY + name)) {
            if (stream == null) throw new IOException("Missing bundled font " + name);
            return Font.createFont(Font.TRUETYPE_FONT, stream);
        } catch (FontFormatException failure) {
            throw new IOException("Invalid bundled font " + name, failure);
        }
    }

    private record GlyphRun(String text, Font font) {}

    private static final class Bundled {
        private static final RankCardText TEXT;
        private static final IOException FAILURE;

        static {
            RankCardText loaded = null;
            IOException error = null;
            try {
                loaded = new RankCardText();
            } catch (IOException failure) {
                error = failure;
            }
            TEXT = loaded;
            FAILURE = error;
        }
    }
}
