package com.norule.musicbot.bootstrap;

import org.slf4j.LoggerFactory;

/** Application boundary loaded with the external runtime dependencies. */
public final class BotMain {
    private BotMain() {
    }

    public static void main(String[] args) {
        try {
            new RuntimeBootstrap().run();
        } catch (RuntimeException | Error failure) {
            LoggerFactory.getLogger(BotMain.class).error("[NoRule] Startup failed", failure);
            System.exit(1);
        }
    }
}
