package com.norule.musicbot.discord.bot.gateway.command.leveling;

import com.norule.musicbot.domain.leveling.LevelRepository.Reward;
import com.norule.musicbot.domain.leveling.LevelSettings;
import com.norule.musicbot.i18n.I18nService;
import com.norule.musicbot.service.leveling.LevelingService;
import com.norule.musicbot.storage.sqlite.LevelingSqliteRepository;
import com.norule.musicbot.storage.sqlite.SqliteDatabase;
import gnu.trove.map.hash.TLongObjectHashMap;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.Component;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction;
import net.dv8tion.jda.api.interactions.components.selections.StringSelectInteraction;
import net.dv8tion.jda.api.interactions.modals.ModalInteraction;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.MessageEditCallbackAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ModalCallbackAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.api.utils.data.DataArray;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class LevelSettingsPanelTest {
    @Test
    void rewardValidationKeepsThePanelAndCanRetryTheSameConfirmation(@TempDir Path temp) throws Exception {
        var repository = new LevelingSqliteRepository(new SqliteDatabase(temp.resolve("rewards.db")));
        var i18n = I18nService.load(temp.resolve("lang"), "en");
        var discord = new Discord();
        var assignable = new AtomicBoolean();
        var manager = rewardManager(assignable);
        var panel = new LevelSettingsPanel(() -> i18n, Runnable::run);
        try (var leveling = new LevelingService(repository, Clock.systemUTC());
             var handler = new LevelCommandHandler(() -> i18n)) {
            handler.initialize(leveling, () -> "");
            panel.open(leveling, manager, discord.hook, "zh-TW");
            assertTrue(panel.select(leveling, discord.select(manager, discord.selectId(), "REWARDS"), "zh-TW"));
            String form = discord.controlId(1, "form:REWARD");
            assertTrue(panel.button(leveling, discord.button(manager, form), "zh-TW"));
            assertTrue(panel.modal(leveling, discord.submitReward(manager), "zh-TW"));
            assertEquals(form, discord.controlId(1, "form:REWARD"));
            assertTrue(discord.feedback.contains("身分組「Regulars」"));
            assertTrue(discord.feedback.contains("伺服器設定 → 身分組"));
            assertTrue(discord.feedback.contains("將 Bot 的最高身分組移至目標身分組上方"));
            String panelError = discord.feedback;
            discord.replies.clear();
            handler.slash(discord.rewardSlash(manager), "zh-TW");
            assertEquals(panelError, discord.replies.poll(5, TimeUnit.SECONDS));
            assertTrue(leveling.rewards(41).isEmpty());

            assignable.set(true);
            assertTrue(panel.button(leveling, discord.button(manager, form), "en"));
            assertTrue(panel.modal(leveling, discord.submitReward(manager), "en"));
            String confirm = discord.controlId("confirm");
            assignable.set(false);
            assertTrue(panel.button(leveling, discord.button(manager, confirm), "zh-CN"));
            assertTrue(discord.feedback.contains("服务器设置 → 身份组"));
            assertTrue(discord.feedback.contains("将 Bot 的最高身份组移至目标身份组上方"));
            assertEquals(confirm, discord.controlId("confirm"));
            assertTrue(leveling.rewards(41).isEmpty());

            assignable.set(true);
            assertTrue(panel.button(leveling, discord.button(manager, confirm), "en"));
            assertEquals(List.of(new Reward(3, 71)), leveling.rewards(41));
        } finally {
            panel.close();
        }
    }

    @Test
    void infoAndSettingsHaveDistinctEmbedsAndPermissions(@TempDir Path temp) throws InterruptedException {
        var repository = new LevelingSqliteRepository(new SqliteDatabase(temp.resolve("leveling.db")));
        var i18n = I18nService.load(temp.resolve("lang"), "en");
        var discord = new Discord();
        try (var leveling = new LevelingService(repository, Clock.systemUTC());
             var handler = new LevelCommandHandler(() -> i18n)) {
            handler.initialize(leveling, () -> "https://example.com");
            var regular = member(41, 51, false);
            handler.slash(discord.slash(regular, "settings"), "en");
            assertEquals(1, discord.privateReplies);
            assertTrue(discord.edits.isEmpty());

            handler.slash(discord.slash(regular, "info"), "en");
            var info = discord.edits.poll(5, TimeUnit.SECONDS);
            assertNotNull(info);
            assertEquals("Server leveling", info.getTitle());
            assertTrue(info.getFields().stream().anyMatch(field -> field.getValue().contains("/rank")));

            handler.slash(discord.slash(member(41, 52, true), "settings"), "en");
            var settings = discord.edits.poll(5, TimeUnit.SECONDS);
            assertNotNull(settings);
            assertEquals("Leveling settings · Overview", settings.getTitle());
            assertTrue(settings.getFields().stream().anyMatch(field -> "Server time zone (IANA)".equals(field.getName())));
            assertEquals(3, discord.privateReplies);
        }
    }

    @Test
    void savesToTheOriginalPanelAndRejectsUnauthorizedStaleAndExpiredInteractions(@TempDir Path temp) {
        var database = new SqliteDatabase(temp.resolve("leveling.db"));
        var i18n = I18nService.load(temp.resolve("lang"), "en");
        var panel = new LevelSettingsPanel(() -> i18n, Runnable::run);
        panel.initializeDashboard(() -> "https://example.com");
        var discord = new Discord();
        Member manager = member(41, 51, true);
        Member demoted = member(41, 51, false);
        try (var leveling = new LevelingService(new LevelingSqliteRepository(database), Clock.systemUTC())) {
            panel.open(leveling, manager, discord.hook, "en");
            String initial = discord.selectId();
            assertTrue(panel.select(leveling, discord.select(demoted, initial), "en"));
            assertTrue(panel.select(leveling, discord.select(member(42, 51, true), initial), "en"));
            assertTrue(panel.select(leveling, discord.select(member(41, 52, true), initial), "en"));
            assertEquals(0, discord.deferredEdits);
            assertEquals(3, discord.privateReplies);

            assertTrue(panel.select(leveling, discord.select(manager, initial), "en"));
            String form = discord.firstFormButtonId();
            assertTrue(panel.button(leveling, discord.button(demoted, form), "en"));
            assertNull(discord.modal);
            assertTrue(panel.button(leveling, discord.button(manager, form), "en"));
            String modal = discord.modal.getId();
            assertTrue(panel.modal(leveling, discord.submit(demoted, modal), "en"));
            assertEquals(1, discord.deferredEdits);
            assertTrue(panel.modal(leveling, discord.submit(manager, modal), "en"));
            assertEquals(2, discord.deferredEdits);
            assertNotEquals(form, discord.firstFormButtonId());
            assertEquals(31, new LevelingSqliteRepository(database).settings(41).settings().text().minimumXp());
            assertEquals(0, leveling.settings(42).revision());

            assertTrue(panel.button(leveling, discord.button(manager, discord.firstFormButtonId()), "en"));
            String staleModal = discord.modal.getId();
            var version = leveling.settings(41);
            leveling.saveSettings(41, 99, version.revision(), version.settings().withEnabled(true));
            assertTrue(panel.modal(leveling, discord.submit(manager, staleModal), "en"));
            assertEquals(version.revision() + 1, leveling.settings(41).revision());
            assertEquals(panel.text("en", "stale"), discord.feedback);

            panel.cleanupExpiredRequests(Instant.now().plusSeconds(601));
            assertTrue(panel.select(leveling, discord.select(manager, discord.selectId()), "en"));
            assertEquals(6, discord.privateReplies);
        } finally {
            panel.close();
        }
    }

    @Test
    void voiceModalReportsInvalidFieldsAndLetsTheManagerRetry(@TempDir Path temp) {
        var database = new SqliteDatabase(temp.resolve("leveling.db"));
        var i18n = I18nService.load(temp.resolve("lang"), "en");
        var panel = new LevelSettingsPanel(() -> i18n, Runnable::run);
        var discord = new Discord();
        var manager = member(41, 51, true);
        try (var leveling = new LevelingService(new LevelingSqliteRepository(database), Clock.systemUTC())) {
            panel.open(leveling, manager, discord.hook, "zh-TW");
            assertTrue(panel.select(leveling, discord.select(manager, discord.selectId(), "VOICE_XP"), "zh-TW"));
            String edit = discord.firstFormButtonId();
            assertTrue(panel.button(leveling, discord.button(manager, edit), "zh-TW"));
            assertTrue(panel.modal(leveling, discord.submitVoice(manager, "0", "60", "100000", "60"), "zh-TW"));
            assertTrue(discord.feedback.contains("最低有效真人數」必須介於 1 至 99"));
            assertTrue(discord.feedback.contains("再次點選"));
            assertEquals(0, leveling.settings(41).revision());
            assertEquals(edit, discord.firstFormButtonId());

            assertTrue(panel.button(leveling, discord.button(manager, edit), "zh-CN"));
            assertTrue(panel.modal(leveling, discord.submitVoice(manager, "1", "60.5", "100000", "60"), "zh-CN"));
            assertTrue(discord.feedback.contains("每分钟语音 XP」请输入 1 至 10000 的整数"));
            assertEquals(0, leveling.settings(41).revision());

            assertTrue(panel.button(leveling, discord.button(manager, edit), "en"));
            assertTrue(panel.modal(leveling, discord.submitVoice(manager, "1", "60", "100000", "121"), "en"));
            assertTrue(discord.feedback.contains("must be between 15 and 120 seconds"));
            assertEquals(0, leveling.settings(41).revision());

            assertTrue(panel.button(leveling, discord.button(manager, edit), "en"));
            assertTrue(panel.modal(leveling, discord.submitVoice(manager, "1", "60", "100000", "60"), "en"));
            var saved = new LevelingSqliteRepository(database).settings(41);
            assertEquals(1, saved.revision());
            assertEquals(1, saved.settings().voice().minimumHumans());
            assertEquals(60, saved.settings().voice().xpPerMinute());
            assertEquals(100_000, saved.settings().voice().dailyCap());
        } finally {
            panel.close();
        }
    }

    @Test
    void restoringDefaultsPersistsTheNotificationValuesUsedByTheDiscordModal(@TempDir Path temp) {
        var database = new SqliteDatabase(temp.resolve("leveling.db"));
        var i18n = I18nService.load(temp.resolve("lang"), "en");
        var discord = new Discord();
        var manager = member(41, 51, true);
        var panel = new LevelSettingsPanel(() -> i18n, Runnable::run);
        try (var leveling = new LevelingService(new LevelingSqliteRepository(database), Clock.systemUTC())) {
            leveling.saveSettings(41, 51, 0, LevelSettings.DEFAULT.withEnabled(true));
            panel.open(leveling, manager, discord.hook, "en");
            assertTrue(panel.button(leveling, discord.button(manager, discord.controlId("reset")), "en"));
            assertTrue(panel.button(leveling, discord.button(manager, discord.controlId("confirm")), "en"));
        } finally {
            panel.close();
        }
        var reset = new LevelingSqliteRepository(database).settings(41);
        assertEquals(2, reset.revision());
        assertFalse(reset.settings().enabled());
        var destination = LevelSettingsForm.DESTINATION.fields(reset.settings());
        assertEquals(List.of("OFF", "ORIGINAL", "CHANNEL"), destination.getFirst().choices());
        assertEquals(List.of("ORIGINAL", "", "EMBED", "OFF"), destination.stream().map(LevelSettingsForm.Field::current).toList());
        assertEquals(List.of("ON", "ON", "ON", "ON", "OFF"), LevelSettingsForm.NOTICE_DETAILS.fields(reset.settings())
                .stream().map(LevelSettingsForm.Field::current).toList());
    }

    private static Member member(long guildId, long actorId, boolean manager) {
        Guild guild = proxy(Guild.class, (self, method, args) -> switch (method.getName()) {
            case "getIdLong" -> guildId;
            default -> throw new AssertionError(method);
        });
        return proxy(Member.class, (self, method, args) -> switch (method.getName()) {
            case "getIdLong" -> actorId;
            case "getId" -> Long.toString(actorId);
            case "getGuild" -> guild;
            case "hasPermission" -> {
                assertArrayEquals(new Permission[]{Permission.MANAGE_SERVER}, (Permission[]) args[0]);
                yield manager;
            }
            default -> throw new AssertionError(method);
        });
    }

    private static Member rewardManager(AtomicBoolean assignable) {
        Role role = proxy(Role.class, (self, method, args) -> switch (method.getName()) {
            case "getName" -> "Regulars";
            case "isManaged", "isPublicRole" -> false;
            case "getPermissionsRaw" -> 0L;
            default -> throw new AssertionError(method);
        });
        SelfMember bot = proxy(SelfMember.class, (self, method, args) -> switch (method.getName()) {
            case "hasPermission" -> true;
            case "canInteract" -> assignable.get();
            default -> throw new AssertionError(method);
        });
        Guild guild = proxy(Guild.class, (self, method, args) -> switch (method.getName()) {
            case "getIdLong" -> 41L;
            case "getChannels" -> List.of();
            case "getSelfMember" -> bot;
            case "getRoleById" -> role;
            default -> throw new AssertionError(method);
        });
        return proxy(Member.class, (self, method, args) -> switch (method.getName()) {
            case "getId" -> "51";
            case "getIdLong" -> 51L;
            case "getGuild" -> guild;
            case "hasPermission", "canInteract" -> true;
            default -> throw new AssertionError(method);
        });
    }

    @SuppressWarnings("unchecked")
    private static final class Discord {
        private static final long MESSAGE_ID = 42;
        private int deferredEdits;
        private int privateReplies;
        private List<ActionRow> rows;
        private Modal modal;
        private String feedback;
        private final LinkedBlockingQueue<MessageEmbed> edits = new LinkedBlockingQueue<>();
        private final LinkedBlockingQueue<String> replies = new LinkedBlockingQueue<>();
        private final JDA jda = proxy(JDA.class, (self, method, args) -> { throw new AssertionError(method); });
        private final Message message = proxy(Message.class, (self, method, args) -> {
            assertEquals("getIdLong", method.getName());
            return MESSAGE_ID;
        });
        private final MessageChannelUnion channel = proxy(MessageChannelUnion.class, (self, method, args) -> {
            assertEquals("getIdLong", method.getName());
            return 8L;
        });
        private final InteractionHook hook = proxy(InteractionHook.class, (self, method, args) -> switch (method.getName()) {
            case "editOriginal" -> edit(null, args[0].toString());
            case "editOriginalEmbeds" -> edit(firstEmbed(args[0]), "");
            case "sendMessage" -> {
                feedback = (String) args[0];
                yield proxy(WebhookMessageCreateAction.class, (create, call, values) -> switch (call.getName()) {
                    case "setEphemeral" -> {
                        assertEquals(true, values[0]);
                        yield create;
                    }
                    case "setAllowedMentions" -> create;
                    case "queue" -> null;
                    default -> throw new AssertionError(call);
                });
            }
            default -> throw new AssertionError(method);
        });

        private WebhookMessageEditAction<?> edit(MessageEmbed originalEmbed, String content) {
            return proxy(WebhookMessageEditAction.class, new InvocationHandler() {
                private MessageEmbed embed = originalEmbed;

                @Override
                public Object invoke(Object edit, java.lang.reflect.Method call, Object[] values) {
                    return switch (call.getName()) {
                        case "setComponents" -> {
                            rows = (List<ActionRow>) values[0];
                            yield edit;
                        }
                        case "setEmbeds" -> {
                            embed = firstEmbed(values[0]);
                            yield edit;
                        }
                        case "setAllowedMentions", "timeout" -> edit;
                        case "complete", "queue" -> {
                            if (embed != null) edits.add(embed);
                            if (!content.isEmpty()) replies.add(content);
                            yield call.getName().equals("complete") ? message : null;
                        }
                        default -> throw new AssertionError(call);
                    };
                }
            });
        }

        private static MessageEmbed firstEmbed(Object value) {
            if (value instanceof MessageEmbed[] embeds) return embeds.length == 0 ? null : embeds[0];
            return (MessageEmbed) ((List<?>) value).stream().findFirst().orElse(null);
        }

        String selectId() {
            return rows.getFirst().getComponents().getFirst().asStringSelectMenu().getCustomId();
        }

        String firstFormButtonId() {
            return rows.get(1).getComponents().getFirst().asButton().getCustomId();
        }

        String controlId(String action) {
            return controlId(rows.size() - 1, action);
        }

        String controlId(int row, String action) {
            return rows.get(row).getComponents().stream().map(component -> component.asButton().getCustomId())
                    .filter(id -> id != null && id.endsWith(":" + action)).findFirst().orElseThrow();
        }

        SlashCommandInteractionEvent slash(Member actor, String subcommand) {
            return new SlashCommandInteractionEvent(jda, 0, interaction(SlashCommandInteraction.class, actor, subcommand, List.of()));
        }

        SlashCommandInteractionEvent rewardSlash(Member actor) {
            var role = option(actor, OptionType.ROLE, "role", "71");
            var level = option(actor, OptionType.INTEGER, "level", 3);
            return new SlashCommandInteractionEvent(jda, 0,
                    interaction(SlashCommandInteraction.class, actor, "reward-add", List.of(role, level)));
        }

        private OptionMapping option(Member actor, OptionType type, String name, Object value) {
            return new OptionMapping(DataObject.empty().put("name", name).put("type", type.getKey()).put("value", value),
                    new TLongObjectHashMap<>(), null, actor.getGuild());
        }

        StringSelectInteractionEvent select(Member actor, String id) {
            return select(actor, id, "TEXT_XP");
        }

        StringSelectInteractionEvent select(Member actor, String id, String page) {
            return new StringSelectInteractionEvent(jda, 1, interaction(StringSelectInteraction.class, actor, id, List.of(page)));
        }

        ButtonInteractionEvent button(Member actor, String id) {
            return new ButtonInteractionEvent(jda, 2, interaction(ButtonInteraction.class, actor, id, List.of()));
        }

        ModalInteractionEvent submit(Member actor, String id) {
            return new ModalInteractionEvent(jda, 3, interaction(ModalInteraction.class, actor, id, List.of(
                    input("minimum_xp", "31"), input("maximum_xp", "42"), input("cooldown", "30"),
                    input("minimum_length", "4"), input("text_cap", "800"))));
        }

        ModalInteractionEvent submitVoice(Member actor, String humans, String rate, String cap, String settlement) {
            return new ModalInteractionEvent(jda, 3, interaction(ModalInteraction.class, actor, modal.getId(), List.of(
                    input("minimum_humans", humans), input("voice_rate", rate), input("voice_cap", cap), input("settlement", settlement))));
        }

        ModalInteractionEvent submitReward(Member actor) {
            var operation = new ModalMapping(null, DataObject.empty(), DataObject.empty().put("id", 1)
                    .put("type", Component.Type.STRING_SELECT.getKey()).put("custom_id", "operation")
                    .put("values", DataArray.empty().add("ADD")));
            return new ModalInteractionEvent(jda, 3, interaction(ModalInteraction.class, actor, modal.getId(),
                    List.of(operation, input("role_id", "71"), input("level", "3"))));
        }

        private static ModalMapping input(String key, String value) {
            return new ModalMapping(null, DataObject.empty(), DataObject.empty().put("id", 1)
                    .put("type", Component.Type.TEXT_INPUT.getKey()).put("custom_id", key).put("value", value));
        }

        private <T> T interaction(Class<T> type, Member actor, String id, List<?> values) {
            return proxy(type, (self, method, args) -> switch (method.getName()) {
                case "getMember" -> actor;
                case "getGuild" -> actor.getGuild();
                case "getName" -> "level";
                case "getSubcommandName" -> id;
                case "getUser" -> proxy(User.class, (user, call, parameters) -> actor.getIdLong());
                case "getComponentId", "getModalId" -> id;
                case "getMessageIdLong" -> MESSAGE_ID;
                case "getMessage" -> message;
                case "getChannel" -> channel;
                case "getValues", "getOptions" -> values;
                case "deferReply" -> proxy(ReplyCallbackAction.class, (reply, call, parameters) -> switch (call.getName()) {
                    case "setEphemeral" -> {
                        assertEquals(true, parameters[0]);
                        yield reply;
                    }
                    case "setContent" -> reply;
                    case "queue" -> {
                        privateReplies++;
                        if (parameters != null && parameters.length == 1) {
                            ((Consumer<InteractionHook>) parameters[0]).accept(hook);
                        }
                        yield null;
                    }
                    default -> throw new AssertionError(call);
                });
                case "deferEdit" -> proxy(MessageEditCallbackAction.class, (edit, call, parameters) -> {
                    assertEquals("queue", call.getName());
                    deferredEdits++;
                    ((Consumer<InteractionHook>) parameters[0]).accept(hook);
                    return null;
                });
                case "replyModal" -> {
                    modal = (Modal) args[0];
                    yield proxy(ModalCallbackAction.class, (reply, call, parameters) -> {
                        assertEquals("queue", call.getName());
                        return null;
                    });
                }
                default -> {
                    if (method.isDefault()) yield InvocationHandler.invokeDefault(self, method, args);
                    throw new AssertionError(method);
                }
            });
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
