package com.zetteldraw.penpoc;

/** Web build: launch events go to the worker console. */
public final class LaunchLog {
    public static void mark(String event) { System.out.println("zd: " + event); }
    public static String all() { return ""; }
    public static int launchNumber() { return 0; }
}
