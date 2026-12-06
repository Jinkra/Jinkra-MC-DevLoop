package dev.mcdevloop.core;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 日志与事件中心：
 * - 把 System.out / System.err 分流进环形缓冲区（游戏日志最终都经过它们）；
 * - 维护带序号的事件流，供 HTTP 轮询 (/logs) 与 SSE 推送 (/events)。
 */
public final class EventHub {
    public static final class Entry {
        public final long seq;
        public final long time;
        public final String type;   // log | event
        public final String stream; // out | err | 事件名
        public final Object data;

        Entry(long seq, long time, String type, String stream, Object data) {
            this.seq = seq;
            this.time = time;
            this.type = type;
            this.stream = stream;
            this.data = data;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", seq);
            m.put("time", time);
            m.put("type", type);
            m.put(type.equals("log") ? "stream" : "event", stream);
            m.put(type.equals("log") ? "line" : "data", data);
            return m;
        }
    }

    private final int capacity;
    private final Entry[] ring;
    private long nextSeq = 1;
    private final List<Consumer<Entry>> listeners = new CopyOnWriteArrayList<>();

    public EventHub(int capacity) {
        this.capacity = capacity;
        this.ring = new Entry[capacity];
    }

    public synchronized long lastSeq() { return nextSeq - 1; }

    public void log(String stream, String line) { add("log", stream, line); }

    public void event(String name, Object data) { add("event", name, data); }

    private void add(String type, String stream, Object data) {
        Entry e;
        synchronized (this) {
            e = new Entry(nextSeq, System.currentTimeMillis(), type, stream, data);
            ring[(int) (nextSeq % capacity)] = e;
            nextSeq++;
        }
        for (Consumer<Entry> l : listeners) {
            try { l.accept(e); } catch (Throwable ignored) {}
        }
    }

    /** 取 seq > since 的条目，最多 limit 条。 */
    public synchronized List<Entry> since(long since, int limit, String typeFilter) {
        List<Entry> out = new ArrayList<>();
        long first = Math.max(since + 1, nextSeq - capacity);
        if (first < 1) first = 1;
        for (long s = first; s < nextSeq && out.size() < limit; s++) {
            Entry e = ring[(int) (s % capacity)];
            if (e != null && e.seq == s && (typeFilter == null || e.type.equals(typeFilter))) out.add(e);
        }
        return out;
    }

    public void subscribe(Consumer<Entry> l) { listeners.add(l); }

    public void unsubscribe(Consumer<Entry> l) { listeners.remove(l); }

    /** 安装 stdout/stderr 分流：原样输出，同时按行写入缓冲区。 */
    public void installStdTee() {
        Charset outCs = streamCharset("stdout.encoding");
        Charset errCs = streamCharset("stderr.encoding");
        System.setOut(new PrintStream(new TeeStream(System.out, "out", outCs), true, outCs));
        System.setErr(new PrintStream(new TeeStream(System.err, "err", errCs), true, errCs));
    }

    /** 与原控制台流保持同一编码，避免 Windows 控制台中文乱码。 */
    private static Charset streamCharset(String prop) {
        for (String key : new String[] {prop, "sun." + prop, "native.encoding"}) {
            String v = System.getProperty(key);
            if (v != null) {
                try { return Charset.forName(v); } catch (Exception ignored) {}
            }
        }
        return Charset.defaultCharset();
    }

    private final class TeeStream extends OutputStream {
        private final PrintStream original;
        private final String name;
        private final Charset charset;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream(256);

        TeeStream(PrintStream original, String name, Charset charset) {
            this.original = original;
            this.name = name;
            this.charset = charset;
        }

        @Override
        public synchronized void write(int b) {
            original.write(b);
            if (b == '\n') flushLine();
            else if (b != '\r') line.write(b);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            original.write(b, off, len);
            int start = off;
            for (int i = off; i < off + len; i++) {
                if (b[i] == '\n') {
                    appendNoCr(b, start, i - start);
                    flushLine();
                    start = i + 1;
                }
            }
            appendNoCr(b, start, off + len - start);
        }

        private void appendNoCr(byte[] b, int off, int len) {
            for (int i = off; i < off + len; i++) if (b[i] != '\r') line.write(b[i]);
        }

        private void flushLine() {
            byte[] bytes = line.toByteArray();
            line.reset();
            log(name, decode(bytes));
        }

        /** 日志框架常按 UTF-8 写入，而 System.out 用控制台编码：先严格按 UTF-8 解码，失败再回退。 */
        private String decode(byte[] bytes) {
            try {
                return StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException e) {
                return new String(bytes, charset);
            }
        }

        @Override
        public void flush() { original.flush(); }
    }
}
