package dev.g64519957.universalvoice;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.HexFormat;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** Opt-in raw PCM voice relay: 16 kHz, 16-bit signed little-endian, mono. */
public final class VoiceTransport {
    private static final AudioFormat FORMAT = new AudioFormat(16000, 16, 1, true, false);
    private static final int FRAME_BYTES = 640;  // 20ms
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private final Consumer<String> notify;
    private final AtomicLong generation = new AtomicLong();
    private final AtomicBoolean capturing = new AtomicBoolean();
    private final Map<String, Speaker> speakers = new ConcurrentHashMap<>();
    private volatile WebSocket socket;
    private volatile boolean joined;
    private volatile boolean talking;
    private volatile boolean playbackEnabled = true;
    private volatile long micRetryAfter;

    public VoiceTransport(Consumer<String> notify) {
        this.notify = notify;
    }

    public void connect(URI uri, String room) {
        disconnect();
        if (!"wss".equalsIgnoreCase(uri.getScheme()) || !"/voice".equals(uri.getPath())) {
            notify.accept("Нужен адрес wss://.../voice");
            return;
        }
        long id = generation.incrementAndGet();
        notify.accept("Подключаюсь к голосовому серверу");
        http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(20))
                .buildAsync(uri, new WebSocket.Listener() {
                    private final StringBuilder textMessage = new StringBuilder();
                    private final ByteArrayOutputStream binaryMessage = new ByteArrayOutputStream();
                    @Override
                    public void onOpen(WebSocket ws) {
                        ws.request(1);
                    }
                    @Override
                    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                        if (id == generation.get()) {
                            textMessage.append(data);
                            if (last) {
                                String payload = textMessage.toString();
                                textMessage.setLength(0);
                                if (payload.contains("\"op\":\"joined\"")) {
                                    joined = true;
                                    notify.accept("Голосовой чат подключён. Удерживай V");
                                }
                            }
                        }
                        ws.request(1);
                        return null;
                    }
                    @Override
                    public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
                        if (id == generation.get()) {
                            if (binaryMessage.size() + data.remaining() <= 1400) {
                                byte[] part = new byte[data.remaining()];
                                data.get(part);
                                binaryMessage.writeBytes(part);
                            } else {
                                binaryMessage.reset();
                            }
                            if (last) {
                                receive(binaryMessage.toByteArray());
                                binaryMessage.reset();
                            }
                        }
                        ws.request(1);
                        return null;
                    }
                    @Override
                    public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
                        if (id == generation.get()) {
                            joined = false;
                            talking = false;
                            socket = null;
                            closeSpeakers();
                            notify.accept("Голосовой сервер отключён (" + status + ")");
                        }
                        return null;
                    }
                    @Override
                    public void onError(WebSocket ws, Throwable error) {
                        if (id == generation.get()) {
                            joined = false;
                            talking = false;
                            socket = null;
                            closeSpeakers();
                            notify.accept("Ошибка связи: " + error.getClass().getSimpleName());
                        }
                    }
                }).whenComplete((ws, error) -> {
                    if (id != generation.get()) {
                        if (ws != null) ws.abort();
                        return;
                    }
                    if (error != null) {
                        notify.accept("Не удалось подключиться: " + error.getClass().getSimpleName());
                        return;
                    }
                    socket = ws;
                    ws.sendText("{\"op\":\"join\",\"room\":\"" + room + "\"}", true);
                });
    }

    /** Called from the game tick; the mic opens only when the actual talk key is held. */
    public void setTalking(boolean enabled) {
        talking = enabled && joined && socket != null;
        if (talking && System.currentTimeMillis() >= micRetryAfter && capturing.compareAndSet(false, true)) {
            Thread t = new Thread(this::capture, "universalvoice-mic");
            t.setDaemon(true);
            t.start();
        }
    }

    private void capture() {
        TargetDataLine line = null;
        try {
            DataLine.Info info = new DataLine.Info(TargetDataLine.class, FORMAT);
            line = (TargetDataLine) AudioSystem.getLine(info);
            line.open(FORMAT, FRAME_BYTES * 8);
            line.start();
            byte[] frame = new byte[FRAME_BYTES];
            WebSocket ws = socket;
            while (talking && joined && socket == ws) {
                int n = 0;
                while (n < FRAME_BYTES && talking && joined && socket == ws) {
                    int read = line.read(frame, n, FRAME_BYTES - n);
                    if (read <= 0) break;
                    n += read;
                }
                if (n != FRAME_BYTES || !talking || !joined || socket != ws) continue;
                ws.sendBinary(ByteBuffer.wrap(Arrays.copyOf(frame, FRAME_BYTES)), true)
                        .get(2, TimeUnit.SECONDS);
            }
        } catch (Exception ex) {
            micRetryAfter = System.currentTimeMillis() + 5000;
            notify.accept("Ошибка микрофона или отправки: " + ex.getClass().getSimpleName());
        } finally {
            if (line != null) {
                line.stop();
                line.close();
            }
            capturing.set(false);
        }
    }

    private void receive(byte[] payload) {
        // The server prepends 16 random bytes identifying the sender.
        if (!joined || !playbackEnabled || payload.length <= 16 || payload.length > 1291) return;
        byte[] audio = Arrays.copyOfRange(payload, 16, payload.length);
        if ((audio.length & 1) != 0) return;
        String sender = HexFormat.of().formatHex(payload, 0, 16);
        speakers.computeIfAbsent(sender, Speaker::new).offer(audio);
    }

    public void setPlaybackEnabled(boolean enabled) {
        playbackEnabled = enabled;
        if (!enabled) closeSpeakers();
    }

    private void closeSpeakers() {
        speakers.values().forEach(Speaker::close);
        speakers.clear();
    }

    public void disconnect() {
        generation.incrementAndGet();
        joined = false;
        talking = false;
        WebSocket old = socket;
        socket = null;
        if (old != null) old.sendClose(WebSocket.NORMAL_CLOSURE, "bye").exceptionally(e -> null);
        closeSpeakers();
    }

    private final class Speaker {
        final String id;
        final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(12);
        volatile boolean closed;
        Speaker(String id) {
            this.id = id;
            Thread t = new Thread(this::play, "universalvoice-speaker");
            t.setDaemon(true);
            t.start();
        }
        void offer(byte[] audio) {
            if (closed) return;
            if (!queue.offer(audio)) {
                queue.poll();
                queue.offer(audio);
            }
        }
        void close() {
            closed = true;
            queue.clear();
        }
        void play() {
            SourceDataLine line = null;
            try {
                line = (SourceDataLine) AudioSystem.getLine(new DataLine.Info(SourceDataLine.class, FORMAT));
                line.open(FORMAT, FRAME_BYTES * 8);
                line.start();
                while (!closed && joined && playbackEnabled) {
                    byte[] audio = queue.poll(3, TimeUnit.SECONDS);
                    if (audio == null) break;
                    line.write(audio, 0, audio.length);
                }
            } catch (Exception ignored) {
                // The player may not have a working output audio device.
            } finally {
                closed = true;
                if (line != null) {
                    line.stop();
                    line.flush();
                    line.close();
                }
                speakers.remove(id, this);
            }
        }
    }
}
