package com.zetteldraw.web.jre;

final class InlineExecutor implements ExecutorService {
    @Override public void execute(Runnable r) { r.run(); }
    @Override public void shutdown() {}
}
