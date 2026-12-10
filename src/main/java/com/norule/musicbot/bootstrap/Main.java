package com.norule.musicbot.bootstrap;

public class Main {
    public static void main(String[] args) {
        try {
            RuntimeDependencyBootstrap.launch(args);
        } catch (Throwable failure) {
            System.getLogger(Main.class.getName()).log(System.Logger.Level.ERROR, "[NoRule] Startup failed", failure);
            System.exit(1);
        }
    }
}

