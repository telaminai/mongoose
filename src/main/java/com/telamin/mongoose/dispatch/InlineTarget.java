package com.telamin.mongoose.dispatch;

import com.telamin.mongoose.dutycycle.ComposingEventProcessorAgent;
import com.telamin.mongoose.dutycycle.EventQueueToEventProcessorAgent;
import org.agrona.concurrent.OneToOneConcurrentArrayQueue;
import java.util.Collection;
import java.util.function.Consumer;

/** Lab only, pinned Agrona 2.2.1. One logical queue, one capacity, no out-of-order bypass.
 * On an empty queue the next position can live in an owner-local field instead of the ring.
 * Publisher lock serialises producers. Only the existing reader consumes, in its normal turn.
 * Later offers use the ordinary ring. A reserved position counts even during shutdown. */
final class InlineTarget extends OneToOneConcurrentArrayQueue<Object> {
    private final ComposingEventProcessorAgent group;
    private volatile EventQueueToEventProcessorAgent reader;
    private volatile boolean shared;
    private volatile Object local;
    private volatile long consumed;
    InlineTarget(ComposingEventProcessorAgent group) { super(1024); this.group = group; }
    synchronized void bind(EventQueueToEventProcessorAgent next) {
        if (reader != null) shared = true;
        else reader = next;
    }
    boolean transfer(byte[] request) {
        if (shared || reader == null || !isEmpty() || !group.inlineReady(reader)) return false;
        local = request;
        tail++;
        return true;
    }
    @Override public Object poll() {
        Object value = local;
        if (value == null) return super.poll();
        local = null;
        head++;
        consumed++;
        return value;
    }
    long consumed() { return consumed; }
    @Override public Object peek() {
        Object value = local;
        return value == null ? super.peek() : value;
    }
    @Override public boolean contains(Object e) { return e != null && (e == local || super.contains(e)); }
    @Override public int drain(Consumer<Object> handler) { return drain(handler, size()); }
    @Override public int drain(Consumer<Object> handler, int limit) {
        int n=0;
        for (Object e; n<limit && (e=poll())!=null; n++) handler.accept(e);
        return n;
    }
    @Override public int drainTo(Collection<? super Object> dst, int limit) { return drain(dst::add, limit); }
}
