package com.norule.musicbot.discord.bot.service.numberchain;

import com.norule.musicbot.ModerationService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NumberChainServiceTest {
    private static final long GUILD_ID = 10L;
    private static final long CHANNEL_ID = 20L;

    @Test
    void ignoresThreadsEvenWithAMatchingChannelIdAndAcceptsTextChannelMessages(@TempDir Path tempDir) {
        ModerationService moderation = new ModerationService(tempDir);
        moderation.setNumberChainEnabled(GUILD_ID, true);
        moderation.setNumberChainChannelId(GUILD_ID, CHANNEL_ID);
        NumberChainService service = new NumberChainService(null, moderation, null, () -> 60_000L);
        try {
            for (ChannelType thread : List.of(ChannelType.GUILD_PUBLIC_THREAD, ChannelType.GUILD_PRIVATE_THREAD,
                    ChannelType.GUILD_NEWS_THREAD)) {
                service.onMessageReceived(messageIn(thread));
                assertEquals(1L, moderation.getNumberChainNext(GUILD_ID), thread.name());
            }

            service.onMessageReceived(messageIn(ChannelType.TEXT));
            assertEquals(2L, moderation.getNumberChainNext(GUILD_ID));
        } finally {
            service.close();
        }
    }

    private static MessageReceivedEvent messageIn(ChannelType type) {
        Guild guild = stub(Guild.class, Map.of("getIdLong", GUILD_ID));
        User author = stub(User.class, Map.of("getIdLong", 30L, "isBot", false));
        MessageChannelUnion channel = stub(MessageChannelUnion.class,
                Map.of("getType", type, "getIdLong", CHANNEL_ID, "getGuild", guild));
        Message message = stub(Message.class,
                Map.of("getIdLong", 40L, "getChannel", channel, "getAuthor", author, "getContentRaw", "1"));
        return new MessageReceivedEvent(stub(JDA.class, Map.of()), 0, message);
    }

    private static <T> T stub(Class<T> type, Map<String, Object> values) {
        Class<?>[] interfaces = type == MessageChannelUnion.class
                ? new Class<?>[]{type, GuildChannel.class} : new Class<?>[]{type};
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), interfaces,
                (instance, method, args) -> values.get(method.getName())));
    }
}
