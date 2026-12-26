package io.github.opensourceupdater;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;

final class TransferGate {
    private final Executor disconnects;
    private final Set<HttpURLConnection> active = new HashSet<>();
    private volatile int generation;
    private volatile boolean paused;
    private volatile boolean cancelled;

    TransferGate(Executor disconnects) {
        this.disconnects = disconnects;
    }

    synchronized int await() throws IOException {
        try {
            while (paused) wait();
            if (cancelled) throw new InterruptedIOException("批次已取消");
            return generation;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("下载已中断");
        }
    }

    synchronized void whenResumed(Runnable start) throws IOException {
        await();
        start.run();
    }

    boolean interrupted(int ticket) {
        return ticket != generation || paused;
    }

    void check(int ticket) throws IOException {
        if (interrupted(ticket)) throw new InterruptedIOException("下载已暂停");
    }

    synchronized void register(HttpURLConnection connection, int ticket) throws IOException {
        check(ticket);
        active.add(connection);
    }

    synchronized void unregister(HttpURLConnection connection) {
        active.remove(connection);
    }

    void pause() {
        List<HttpURLConnection> connections;
        synchronized (this) {
            if (paused) return;
            paused = true;
            generation++;
            connections = List.copyOf(active);
        }
        for (HttpURLConnection connection : connections) {
            disconnects.execute(connection::disconnect);
        }
    }

    synchronized void cancel() {
        pause();
        cancelled = true;
        resume();
    }

    synchronized void resume() {
        paused = false;
        notifyAll();
    }
}
