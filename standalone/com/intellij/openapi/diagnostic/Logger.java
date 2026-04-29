package com.intellij.openapi.diagnostic;

public class Logger {
    private final String name;

    private Logger(String name) {
        this.name = name;
    }

    public static Logger getInstance(String name) {
        return new Logger(name);
    }

    public void info(String message) {
        System.out.println("[" + name + "] " + message);
    }

    public void error(String message) {
        System.err.println("[" + name + "] " + message);
    }
}
