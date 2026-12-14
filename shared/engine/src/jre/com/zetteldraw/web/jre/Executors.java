package com.zetteldraw.web.jre;

/** The engine worker is single-threaded; background work runs in order on the caller. */
public final class Executors {
    public static ExecutorService newSingleThreadExecutor(ThreadFactory factory) { return new InlineExecutor(); }
    public static ExecutorService newSingleThreadExecutor() { return new InlineExecutor(); }
}
