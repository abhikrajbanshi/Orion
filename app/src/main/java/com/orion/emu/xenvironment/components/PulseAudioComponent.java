package com.orion.emu.xenvironment.components;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;
import android.util.Log;

import com.orion.emu.core.EnvVars;
import com.orion.emu.core.FileUtils;
import com.orion.emu.core.ProcessHelper;
import com.orion.emu.core.Sha256Util;
import com.orion.emu.core.TarCompressorUtils;
import com.orion.emu.xconnector.UnixSocketConfig;
import com.orion.emu.xenvironment.EnvironmentComponent;

import com.orion.emu.widget.GameRecorder;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Hosts PulseAudio 17.0.0 daemon with Oboe sink (AAudio / OpenSL ES), live sink recovery via
 * pasink, optional on-demand microphone capture via module-pipe-source, and monitor tap for
 * in-game recording.
 */
public class PulseAudioComponent extends EnvironmentComponent implements GameRecorder.AudioTap {
    private static final String TAG = "PulseAudioComponent";
    private static final String PREFS_NAME = "banner_audio_pulseaudio";
    private static final String DEFAULT_SINK = "OboeSink";
    private final UnixSocketConfig socketConfig;
    private final Context context;
    private final EnvVars envVars;
    /** The pipe the phone's microphone is written to; null when the microphone is off. */
    private final File micPipe;
    private int pid = -1;
    private final Object lock = new Object();
    private final Object recoverLock = new Object();
    private int lastRecoverModuleIdx = -1;
    private int recoverCounter = 0;
    private volatile String currentSinkName = DEFAULT_SINK;

    static {
        try {
            System.loadLibrary("pasink");
        } catch (Throwable t) {
            Log.w(TAG, "pasink native lib unavailable", t);
        }
    }

    private static native int nativeSuspendSink(String pulseDir, String server, String sink, boolean suspend);

    private static native int nativeRecreateSink(String pulseDir, String server, String newSinkName, String extraArgs, int unloadModuleIdx);

    private static native int nativeHasSourceOutputs(String pulseDir, String server);

    public PulseAudioComponent(UnixSocketConfig socketConfig, Context context, EnvVars envVars, File micPipe) {
        this.socketConfig = socketConfig;
        this.context = context;
        this.envVars = envVars != null ? envVars : new EnvVars();
        this.micPipe = micPipe;
    }

    private File pulseDir() {
        return new File(context.getFilesDir(), "pulseaudio");
    }

    private String pulseServer() {
        return "unix:" + socketConfig.path;
    }

    private String resolveApi() {
        String envApi = this.envVars.get("PULSEAUDIO_API");
        if (!envApi.isEmpty()) return envApi;
        try {
            SharedPreferences p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            return String.valueOf(p.getInt("oboe_api", 0));
        } catch (Throwable t) {
            return "0";
        }
    }

    private String resolveSinkArgs() {
        return "api=" + resolveApi();
    }

    /** Whether a program of the game is recording from the microphone right now. */
    public boolean isRecorded() {
        synchronized (lock) {
            if (pid == -1) return false;
        }
        try {
            int rc = nativeHasSourceOutputs(pulseDir().getAbsolutePath(), pulseServer());
            if (rc >= 0) return rc > 0;
        } catch (Throwable t) {
            Log.w(TAG, "pasink source-output query failed, falling back to pactl: " + t.getMessage());
        }
        String out = pactl("list", "short", "source-outputs");
        return out != null && !out.trim().isEmpty();
    }

    // ---- in-game recording: the game's sound. The pulseaudio pack has no module-pipe-sink / module-loopback and no pacat, so the app reads the
    // monitor of the output itself, through the pack's libpulse-simple (native, pulse_tap.cpp).

    private static boolean nativeTapAvailable;
    static {
        try {
            System.loadLibrary("orion");
            nativeTapAvailable = true;
        } catch (UnsatisfiedLinkError e) {
            Log.w("PulseAudioComponent", "native library not loaded: " + e);
        }
    }

    private static native long nativeOpenTap(String pulseDir, String server, String device);
    private static native int nativeReadTap(long handle, byte[] buffer, int length);
    private static native void nativeCloseTap(long handle);
    private static native String nativeLastError();

    private volatile String lastTapError = "";
    private TapSession tapSession;

    public String getLastTapError() {
        return lastTapError;
    }

    /** One recording of the game's sound: a thread reading the monitor, and the buffer it fills. */
    private static final class TapSession {
        final long handle;
        final RingInput ring = new RingInput();
        volatile boolean stopped;
        Thread thread;

        TapSession(long handle) {
            this.handle = handle;
        }
    }

    /** The newest 64 KB of sound; when the reader falls behind, the oldest is dropped (always in whole 4-byte frames). */
    private static final class RingInput extends InputStream {
        private final byte[] buf = new byte[1 << 16];
        private int head, size;
        private boolean closed;

        synchronized void push(byte[] data, int length) {
            if (closed) return;
            int over = size + length - buf.length;
            if (over > 0) {
                over = (over + 3) & ~3;
                head = (head + over) % buf.length;
                size -= over;
            }
            int tail = (head + size) % buf.length;
            int first = Math.min(length, buf.length - tail);
            System.arraycopy(data, 0, buf, tail, first);
            System.arraycopy(data, first, buf, 0, length - first);
            size += length;
            notifyAll();
        }

        @Override
        public synchronized int available() {
            return size;
        }

        @Override
        public synchronized int read(byte[] out, int off, int len) throws IOException {
            while (size == 0 && !closed) {
                try {
                    wait(100);
                } catch (InterruptedException e) {
                    throw new java.io.InterruptedIOException();
                }
            }
            if (size == 0) return -1;
            int n = Math.min(len, size);
            int first = Math.min(n, buf.length - head);
            System.arraycopy(buf, head, out, off, first);
            System.arraycopy(buf, 0, out, off + first, n - first);
            head = (head + n) % buf.length;
            size -= n;
            return n;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : (one[0] & 0xff);
        }

        @Override
        public synchronized void close() {
            closed = true;
            notifyAll();
        }
    }

    /** pactl against this PulseAudio: its output on success, null on failure. */
    private String pactl(String... args) {
        File dir = pulseDir();
        com.orion.emu.library.PulseAudioCompat.ensureCompat(context, dir);
        List<String> command = new ArrayList<>();
        command.add(new File(dir, "pactl").getAbsolutePath());
        command.add("--server=" + pulseServer());
        command.addAll(java.util.Arrays.asList(args));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().put("LD_LIBRARY_PATH", new File(dir, "modules") + ":" + dir);
        builder.environment().put("HOME", dir.getAbsolutePath());
        if (android.os.Build.VERSION.SDK_INT < 33) {
            String compat = com.orion.emu.library.PulseAudioCompat.compatLibPath(context);
            if (compat != null) builder.environment().put("LD_PRELOAD", compat);
        }
        java.lang.Process process = null;
        try {
            process = builder.start();
            java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream()));
            StringBuilder out = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) out.append(line).append('\n');
            if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) || process.exitValue() != 0) return null;
            return out.toString();
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "pactl " + String.join(" ", args) + ": " + e.getMessage());
            return null;
        } finally {
            if (process != null) process.destroy();
        }
    }

    /** What the game plays comes out of the active Oboe sink monitor (OboeSink.monitor or recoverN.monitor). */
    private String findMonitorSource() {
        String sources = pactl("list", "short", "sources");
        if (sources != null) {
            for (String row : sources.split("\n")) {
                String[] columns = row.trim().split("\\s+");
                if (columns.length >= 2 && columns[1].endsWith(".monitor")) return columns[1];
            }
        }
        return currentSinkName + ".monitor";
    }

    /**
     * A stream of what the game plays, as raw 48 kHz 16-bit stereo (read it in whole 4-byte frames; available() says what is there). Null when
     * it cannot be opened; getLastTapError() says why.
     */
    public synchronized InputStream openRecordingTap() {
        stopRecordingTap();
        lastTapError = "";
        if (!nativeTapAvailable) {
            lastTapError = "the native sound tap is not loaded";
            return null;
        }
        String monitor = findMonitorSource();
        long handle = nativeOpenTap(pulseDir().getAbsolutePath(), pulseServer(), monitor);
        if (handle == 0) {
            lastTapError = "monitor=" + monitor + "\n" + nativeLastError();
            Log.w(TAG, lastTapError);
            return null;
        }
        final TapSession session = new TapSession(handle);
        session.thread = new Thread(() -> {
            byte[] chunk = new byte[4096];
            while (!session.stopped) {
                int n = nativeReadTap(session.handle, chunk, chunk.length);      // waits for the next 21 ms of sound
                if (n <= 0) {
                    if (!session.stopped) Log.w(TAG, "sound tap ended: " + nativeLastError());
                    break;
                }
                session.ring.push(chunk, n);
            }
        }, "PulseTap");
        session.thread.setDaemon(true);
        session.thread.start();
        tapSession = session;
        return session.ring;
    }

    public synchronized void stopRecordingTap() {
        TapSession session = tapSession;
        tapSession = null;
        if (session == null) return;
        session.stopped = true;
        try {
            session.thread.join(400);
        } catch (InterruptedException ignored) {
        }
        nativeCloseTap(session.handle);     // if the thread is still inside a read, that read frees the stream when it returns
        session.ring.close();
    }

    @Override
    public void start() {
        synchronized (lock) {
            stop();
            synchronized (recoverLock) {
                lastRecoverModuleIdx = -1;
                recoverCounter = 0;
                currentSinkName = DEFAULT_SINK;
            }
            pid = execPulseAudio();
        }
    }

    @Override
    public void stop() {
        stopRecordingTap();
        synchronized (lock) {
            if (pid != -1) {
                Process.killProcess(pid);
                pid = -1;
            }
        }
    }

    public void setSinkSuspended(boolean suspend) {
        synchronized (lock) {
            if (pid == -1) return;
        }
        try {
            nativeSuspendSink(pulseDir().getAbsolutePath(), pulseServer(), currentSinkName, suspend);
        } catch (Throwable t) {
            Log.w(TAG, "setSinkSuspended failed", t);
        }
    }

    /** Rebuilds the sink onto the active output route and moves guest streams onto it. Call off the main thread. */
    public void recreateSinkForRouteChange() {
        synchronized (lock) {
            if (pid == -1) return;
        }
        String dir = pulseDir().getAbsolutePath();
        String server = pulseServer();
        synchronized (recoverLock) {
            String name = "recover" + (++recoverCounter);
            try {
                int idx = nativeRecreateSink(dir, server, name, resolveSinkArgs(), lastRecoverModuleIdx);
                if (idx >= 0) {
                    lastRecoverModuleIdx = idx;
                    currentSinkName = name;
                } else {
                    Log.w(TAG, "recreateSink rc=" + idx);
                }
            } catch (Throwable t) {
                Log.w(TAG, "recreateSinkForRouteChange failed", t);
            }
        }
    }

    private void extractFromAssets(File workingDir) {
        Log.d(TAG, "Extracting PulseAudio assets");
        FileUtils.clear(workingDir);
        TarCompressorUtils.extractAndFix(TarCompressorUtils.Type.ZSTD, context, "pulseaudio.tzst", workingDir);
    }

    private int execPulseAudio() {
        File workingDir = pulseDir();
        if (!workingDir.isDirectory()) {
            workingDir.mkdirs();
            FileUtils.chmod(workingDir, 0771);
        }

        File sumFile = new File(workingDir, ".pulseaudio.sha256sum");
        byte[] sha256Sum = Sha256Util.calculate(context, "pulseaudio.tzst");
        byte[] oldSum = sumFile.exists() ? Sha256Util.readFromFile(sumFile) : null;
        if (oldSum == null || !Sha256Util.isEqual(oldSum, sha256Sum)) {
            extractFromAssets(workingDir);
            Sha256Util.writeToFile(sumFile, sha256Sum);
        }
        com.orion.emu.library.PulseAudioCompat.ensureCompat(context, workingDir);

        // Remove stale CLI/FIFO paths so module-pipe-source never hits EEXIST
        new File(workingDir, "cli").delete();
        if (micPipe != null) micPipe.delete();

        File configFile = new File(workingDir, "default.pa");
        List<String> config = new ArrayList<>();
        config.add("load-module module-native-protocol-unix auth-anonymous=1 auth-cookie-enabled=0 socket=\"" + socketConfig.path + "\"");
        config.add("load-module module-oboe-sink " + resolveSinkArgs());
        config.add("set-default-sink " + DEFAULT_SINK);
        if (micPipe != null) {
            config.add("load-module module-pipe-source source_name=OrionMic file=\"" + micPipe.getAbsolutePath()
                    + "\" format=s16le rate=" + MicrophoneComponent.SAMPLE_RATE + " channels=1");
            config.add("set-default-source OrionMic");
        }
        FileUtils.writeString(configFile, String.join("\n", config));

        File modulesDir = new File(workingDir, "modules");

        EnvVars daemonEnv = new EnvVars();
        daemonEnv.put("LD_LIBRARY_PATH", modulesDir + ":" + workingDir.getAbsolutePath());
        daemonEnv.put("HOME", workingDir.getAbsolutePath());
        daemonEnv.put("TMPDIR", environment.getImageFs().getTmpDir().getAbsolutePath());
        if (android.os.Build.VERSION.SDK_INT < 33) {
            String compat = com.orion.emu.library.PulseAudioCompat.compatLibPath(context);
            if (compat != null) daemonEnv.put("LD_PRELOAD", compat);
        }
        String latency = this.envVars.get("PULSE_LATENCY_MSEC");
        if (!latency.isEmpty()) daemonEnv.put("PULSE_LATENCY_MSEC", latency);

        File logFile = new File(workingDir, "pulse.log");
        String logLevel = com.orion.emu.library.DiagnosticsStore.INSTANCE.getActiveDebugCapture() ? "info" : "warning";
        String command = workingDir.getAbsolutePath() + "/pulseaudio"
                + " --system=false"
                + " --disable-shm=true"
                + " --fail=false"
                + " -n --file=default.pa"
                + " --daemonize=false"
                + " --use-pid-file=false"
                + " --exit-idle-time=-1"
                + " --log-level=" + logLevel
                + " --log-target=file:" + logFile.getAbsolutePath();

        return ProcessHelper.exec(command, daemonEnv.toStringArray(), workingDir);
    }
}
