package com.zetteldraw.web.jre;

/** The engine worker is single-threaded; the lock only counts holds. */
public class ReentrantLock {
    private int holds;
    public ReentrantLock() {}
    public ReentrantLock(boolean fair) {}
    public void lock() { holds++; }
    public boolean tryLock() { holds++; return true; }
    public void unlock() { if (holds == 0) throw new IllegalMonitorStateException(); holds--; }
    public boolean isLocked() { return holds > 0; }
    public boolean isHeldByCurrentThread() { return holds > 0; }
}
