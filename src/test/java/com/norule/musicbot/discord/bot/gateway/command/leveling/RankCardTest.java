package com.norule.musicbot.discord.bot.gateway.command.leveling;

import com.norule.musicbot.domain.leveling.LevelFormula;
import com.norule.musicbot.domain.leveling.LevelOptions;
import com.norule.musicbot.domain.leveling.LevelRepository.MemberRank;
import com.norule.musicbot.domain.leveling.LevelRepository.Profile;
import com.norule.musicbot.domain.leveling.LevelRepository.RankSnapshot;
import com.norule.musicbot.i18n.I18nService;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import net.dv8tion.jda.api.utils.messages.MessageEditData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Font;
import java.awt.font.FontRenderContext;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class RankCardTest {
    private static final LevelOptions.RankStyle STYLE = LevelOptions.DEFAULT.rankStyle();
    private static final String MIXED_NAME = "繁體中文 简体中文 日本語 한글 Alex 👩🏽‍💻";
    private static final String GUILD_NAME = "測試伺服器";
    @TempDir Path temp;

    @Test
    void bundledFontsCoverMixedNamesAndFitLongGraphemeSequences() throws IOException {
        RankCardText text = RankCardText.bundled();
        assertSame(text, RankCardText.bundled());
        assertEquals("Noto Sans CJK TC", text.fontFor("體").getFamily());
        for (String cluster : List.of("繁", "简", "语", "あ", "韓", "한", "A", "é", "A\u0301", "＆", "𠮷")) {
            assertNotNull(text.fontFor(cluster), cluster);
        }
        "等級排名總升級進度距離下一級還需文字語音管理員調整等级总升级进度距离下一级还需语音管理员调整"
                .codePoints().distinct().mapToObj(Character::toString)
                .forEach(glyph -> assertEquals("Noto Sans CJK TC", text.fontFor(glyph).getFamily(), glyph));
        assertEquals("Noto Sans Symbols 2", text.fontFor("🂡").getFamily());
        var context = new FontRenderContext(null, true, true);
        for (String sequence : List.of("👩🏽‍💻", "👨‍👩‍👧‍👦", "🎵", "❤️", "🇹🇼", "1️⃣")) {
            Font font = text.fontFor(sequence);
            assertNotNull(font, sequence);
            assertEquals("Noto Emoji", font.getFamily());
            char[] codeUnits = sequence.toCharArray();
            var glyphs = font.deriveFont(32f).layoutGlyphVector(context, codeUnits, 0, codeUnits.length, Font.LAYOUT_LEFT_TO_RIGHT);
            assertEquals(1, glyphs.getNumGlyphs(), sequence);
            assertNotEquals(font.getMissingGlyphCode(), glyphs.getGlyphCode(0), sequence);
        }
        assertNotNull(text.fit(MIXED_NAME, context, 33, true, 610));
        assertTrue(RankCardText.width(text.fit(("繁體👩🏽‍💻").repeat(180), context, 33, true, 610)) <= 610);
        assertEquals(RankCardText.width(text.fit("A", context, 33, true, 610)),
                RankCardText.width(text.fit("𝒜", context, 33, true, 610)));
        assertEquals(RankCardText.width(text.fit("?", context, 33, true, 610)),
                RankCardText.width(text.fit("\u0378", context, 33, true, 610)));
    }

    @Test
    void imageReplyShowsSummaryAbovePngFromTheSameSnapshot() throws IOException {
        var edits = new ArrayList<MessageEditData>();
        var i18n = I18nService.load(temp, "en");
        try (var handler = new LevelCommandHandler(() -> i18n)) {
            var view = handler.rankView(snapshot(105, -6), MIXED_NAME, "alex", "", GUILD_NAME, "zh-TW");
            handler.sendRankCard(hook(edits, false), view, STYLE);
            assertEquals(1, edits.size());
            try (var edit = edits.getFirst()) {
                assertTrue(edit.getContent().isEmpty());
                var upload = edit.getFiles().getFirst();
                assertEquals(1, edit.getAttachments().size());
                assertEquals("rank.png", upload.getName());
                var embed = edit.getEmbeds().getFirst();
                assertEquals(MIXED_NAME, embed.getTitle());
                assertEquals("attachment://" + upload.getName(), embed.getImage().getUrl());
                assertEquals(GUILD_NAME, embed.getFooter().getText());
                assertEquals("@alex\n升級進度 · 99 / 100 XP · 99%\n距離下一級還需 1 XP\n"
                        + "**文字 XP** 105 XP  ·  **語音 XP** 0 XP  ·  **管理員調整** -6 XP", embed.getDescription());
                assertEquals(view.card().stats().stream().map(RankCardRenderer.Metric::value).toList(),
                        embed.getFields().stream().map(field -> field.getValue()).toList());
                assertEquals(List.of("等級", "排名", "總 XP"),
                        embed.getFields().stream().map(field -> field.getName()).toList());
                String alt = upload.getDescription();
                for (String detail : List.of(MIXED_NAME, "@alex", "Lv. 0", "#1", "99 XP", "99%", "文字 XP · 105 XP",
                        "語音 XP · 0 XP", "管理員調整 · -6 XP", "距離下一級還需 1 XP")) {
                    assertTrue(alt.contains(detail), detail);
                }
                assertFalse(alt.contains("NoRule Bot"));
                var png = ImageIO.read(upload.getData());
                assertEquals(1000, png.getWidth());
                assertEquals(420, png.getHeight());
                assertEquals(STYLE.accent(), png.getRGB(45, 277) & 0xFFFFFF);
            }
        }
    }

    @Test
    void renderFailureAndUploadFailureUseCompleteEmbedWithoutAttachment() {
        var edits = new ArrayList<MessageEditData>();
        var i18n = I18nService.load(temp, "en");
        try (var handler = new LevelCommandHandler(() -> i18n)) {
            var view = handler.rankView(snapshot(105, -6), "简体中文", "alex", "", GUILD_NAME, "zh-CN");
            // Force the renderer down its failure path while keeping the view available to the reply.
            handler.sendRankCard(hook(edits, false), view, null);
            assertEquals(1, edits.size());
            assertFallback(edits.getFirst());
            edits.clear();

            handler.sendRankCard(hook(edits, true), view, STYLE);
            assertEquals(2, edits.size());
            try (var upload = edits.getFirst()) {
                var embed = upload.getEmbeds().getFirst();
                var fallback = edits.getLast().getEmbeds().getFirst();
                assertEquals(embed.getDescription(), fallback.getDescription());
                assertEquals(embed.getFields(), fallback.getFields());
            }
            assertFallback(edits.getLast());
        }
    }

    @Test
    void maximumUsesFullProgressAndZeroManualXpIsOmitted() {
        var i18n = I18nService.load(temp, "en");
        try (var handler = new LevelCommandHandler(() -> i18n)) {
            var next = handler.rankView(snapshot(100, 0), "Alex", "alex", "", GUILD_NAME, "en");
            assertEquals("Lv. 1", next.card().stats().getFirst().value());
            assertEquals(0, next.card().progress().percent());
            assertEquals(2, next.card().sources().size());
            var avatar = "https://cdn.discordapp.com/embed/avatars/0.png";
            var max = handler.rankView(snapshot(LevelFormula.DEFAULT.threshold(LevelFormula.DEFAULT.maximumLevel()), 0),
                    "Alex", "alex", avatar, GUILD_NAME, "en");
            try (var edit = max.fallbackReply()) {
                var embed = edit.getEmbeds().getFirst();
                assertEquals(avatar, embed.getThumbnail().getUrl());
                assertTrue(embed.getDescription().startsWith("@alex\nMAX LEVEL · 100%\n"));
            }
            assertEquals(100, max.card().progress().percent());
            assertEquals("", max.card().progress().remaining());
        }
    }

    @Test
    void progressBarUsesTheDisplayedPercentageNearLevelBoundaries() throws IOException {
        var i18n = I18nService.load(temp, "en");
        var formula = new LevelFormula(0, 0, 10_000, 100);
        try (var handler = new LevelCommandHandler(() -> i18n)) {
            for (long xp : List.of(99L, 9_999L)) {
                var profile = new Profile(7, xp, 0, 0, 0, true);
                var view = handler.rankView(new RankSnapshot(new MemberRank(profile, 1), formula, STYLE),
                        "Alex", "alex", "", GUILD_NAME, "en");
                var edits = new ArrayList<MessageEditData>();
                handler.sendRankCard(hook(edits, false), view, STYLE);
                try (var edit = edits.getFirst()) {
                    int percent = xp == 99L ? 0 : 99;
                    assertTrue(edit.getEmbeds().getFirst().getDescription().contains(" · " + percent + "%"));
                    var png = ImageIO.read(edit.getFiles().getFirst().getData());
                    assertEquals(percent == 0 ? 0x365052 : STYLE.accent(), png.getRGB(45, 277) & 0xFFFFFF);
                    assertEquals(0x365052, png.getRGB(953, 277) & 0xFFFFFF);
                }
            }
        }
    }

    private static void assertFallback(MessageEditData edit) {
        try (edit) {
            assertTrue(edit.getAttachments().isEmpty());
            var embed = edit.getEmbeds().getFirst();
            assertNull(embed.getImage());
            assertEquals(GUILD_NAME, embed.getFooter().getText());
            assertEquals("简体中文", embed.getTitle());
            assertTrue(embed.getDescription().contains("99%"));
            assertTrue(embed.getDescription().contains("距离下一级还需 1 XP"));
            assertTrue(embed.getDescription().contains("**文字 XP** 105 XP  ·  **语音 XP** 0 XP  ·  **管理员调整** -6 XP"));
            assertEquals(List.of("Lv. 0", "#1", "99 XP"),
                    embed.getFields().stream().map(field -> field.getValue()).toList());
        }
    }

    private static RankSnapshot snapshot(long textXp, long manualXp) {
        var formula = LevelFormula.DEFAULT;
        var profile = new Profile(7, textXp, 0, manualXp, formula.levelFor(textXp + manualXp), true);
        return new RankSnapshot(new MemberRank(profile, 1), formula, STYLE);
    }

    @SuppressWarnings("unchecked")
    private static InteractionHook hook(List<MessageEditData> edits, boolean failUpload) {
        return (InteractionHook) Proxy.newProxyInstance(InteractionHook.class.getClassLoader(), new Class<?>[]{InteractionHook.class},
                (proxy, method, args) -> {
                    if (!method.getName().equals("editOriginal")) throw new UnsupportedOperationException(method.getName());
                    var edit = (MessageEditData) args[0];
                    edits.add(edit);
                    return Proxy.newProxyInstance(WebhookMessageEditAction.class.getClassLoader(),
                            new Class<?>[]{WebhookMessageEditAction.class}, (action, call, callbacks) -> {
                                if (!call.getName().equals("queue")) throw new UnsupportedOperationException(call.getName());
                                if (failUpload && !edit.getAttachments().isEmpty()) {
                                    ((Consumer<Throwable>) callbacks[1]).accept(new IOException("Simulated upload error"));
                                }
                                return null;
                            });
                });
    }
}
