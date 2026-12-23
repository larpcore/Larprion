package com.orion.emu.xenvironment.components;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;
import android.util.Log;

import com.orion.emu.core.AppUtils;
import com.orion.emu.core.EnvVars;
import com.orion.emu.core.FileUtils;
import com.orion.emu.core.ProcessHelper;
import com.orion.emu.core.Sha256Util;
import com.orion.emu.core.TarCompressorUtils;
import com.orion.emu.xconnector.UnixSocketConfig;
import com.orion.emu.xenvironment.EnvironmentComponent;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Hosts Bannerlator's PulseAudio 13.0 daemon with adaptive AAudio sink, live sink recovery via
 * pasink, and optional on-demand microphone capture via module-pipe-source.
 */
public class PulseAudioComponent extends EnvironmentComponent {
    private static final String TAG = "PulseAudioComponent";
    private static final String PREFS_NAME = "banner_audio_pulseaudio";
    private static final String DEFAULT_SINK = "AAudioSink";
    private static final String[] PACKAGED_LIBS = {
        "libltdl.so", "libpulseaudio.so", "libpulse.so",
        "libpulsecommon-13.0.so", "libpulsecore-13.0.so", "libsndfile.so"
    };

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

    private String resolveSinkArgs() {
        try {
            SharedPreferences p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            int perf = p.getInt("perf_mode", 1);
            boolean adaptive = p.getBoolean("adaptive", true);
            int bf = p.getInt("buffer_frames", 0);
            int mbf = p.getInt("max_buffer_frames", 0);
            StringBuilder sb = new StringBuilder();
            sb.append("performance_mode=").append(perf).append(" adaptive=").append(adaptive ? 1 : 0);
            if (bf > 0) sb.append(" buffer_frames=").append(bf);
            if (mbf > 0) sb.append(" max_buffer_frames=").append(mbf);
            // module-aaudio-sink defaults to 0.0 volume unless volume=1.0 is passed explicitly
            sb.append(" volume=1.0");
            return sb.toString();
        } catch (Throwable t) {
            return "performance_mode=1 adaptive=1 volume=1.0";
        }
    }

    /** Whether a program of the game is recording from the microphone right now. */
    public boolean isRecorded() {
        synchronized (lock) {
            if (pid == -1) return false;
        }
        try {
            return nativeHasSourceOutputs(pulseDir().getAbsolutePath(), pulseServer()) > 0;
        } catch (Throwable t) {
            Log.w(TAG, "cannot ask PulseAudio about recording: " + t.getMessage());
            return false;
        }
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
        TarCompressorUtils.extractAsset(TarCompressorUtils.Type.ZSTD, context, "pulseaudio.tzst", workingDir);
    }

    private void copyFromLibraryDir(File dst) {
        ClassLoader loader = PulseAudioComponent.class.getClassLoader();
        File nativeDir = new File(context.getApplicationInfo().nativeLibraryDir);
        for (String lib : PACKAGED_LIBS) {
            Path target = Paths.get(dst.getAbsolutePath(), lib);
            File nativeFile = new File(nativeDir, lib);
            if (nativeFile.isFile()) {
                if (FileUtils.copy(nativeFile, target.toFile())) {
                    FileUtils.chmod(target.toFile(), 0771);
                }
                continue;
            }
            String resource = "lib/arm64-v8a/" + lib;
            URL url = loader != null ? loader.getResource(resource) : null;
            if (url == null) continue;
            try (InputStream is = url.openStream()) {
                Files.copy(is, target, StandardCopyOption.REPLACE_EXISTING);
                FileUtils.chmod(target.toFile(), 0771);
            } catch (IOException e) {
                throw new RuntimeException("Failed to unpack " + lib, e);
            }
        }
    }

    private int execPulseAudio() {
        File workingDir = pulseDir();
        if (!workingDir.isDirectory()) {
            workingDir.mkdirs();
            FileUtils.chmod(workingDir, 0771);
        }

        File sumFile = new File(workingDir, ".pulseaudio.sha256sum");
        byte[] sha256Sum = Sha256Util.calculateAsset(context, "pulseaudio.tzst");
        byte[] oldSum = sumFile.exists() ? Sha256Util.readFromFile(sumFile) : null;
        if (oldSum == null || !Sha256Util.isEqual(oldSum, sha256Sum)) {
            extractFromAssets(workingDir);
            Sha256Util.writeToFile(sumFile, sha256Sum);
        }

        // Remove stale CLI/FIFO paths so module-pipe-source never hits EEXIST
        new File(workingDir, "cli").delete();
        if (micPipe != null) micPipe.delete();

        File configFile = new File(workingDir, "default.pa");
        List<String> config = new ArrayList<>();
        config.add("load-module module-native-protocol-unix auth-anonymous=1 auth-cookie-enabled=0 socket=\"" + socketConfig.path + "\"");
        config.add("load-module module-aaudio-sink " + resolveSinkArgs());
        config.add("set-default-sink " + DEFAULT_SINK);
        if (micPipe != null) {
            config.add("load-module module-pipe-source source_name=OrionMic file=\"" + micPipe.getAbsolutePath()
                    + "\" format=s16le rate=" + MicrophoneComponent.SAMPLE_RATE + " channels=1");
            config.add("set-default-source OrionMic");
        }
        FileUtils.writeString(configFile, String.join("\n", config));

        String archName = AppUtils.getArchName();
        File modulesDir = new File(workingDir, "modules/" + archName);
        String systemLibPath = archName.equals("arm64") ? "/system/lib64" : "/system/lib";

        EnvVars daemonEnv = new EnvVars();
        daemonEnv.put("LD_LIBRARY_PATH", systemLibPath + ":" + modulesDir + ":" + workingDir.getAbsolutePath());
        daemonEnv.put("HOME", workingDir.getAbsolutePath());
        daemonEnv.put("TMPDIR", environment.getImageFs().getTmpDir().getAbsolutePath());
        String latency = this.envVars.get("PULSE_LATENCY_MSEC");
        if (!latency.isEmpty()) daemonEnv.put("PULSE_LATENCY_MSEC", latency);

        copyFromLibraryDir(workingDir);

        String command = workingDir.getAbsolutePath() + "/libpulseaudio.so"
                + " --system=false"
                + " --disable-shm=true"
                + " --fail=false"
                + " -n --file=default.pa"
                + " --daemonize=false"
                + " --use-pid-file=false"
                + " --exit-idle-time=-1"
                + " --log-level=info --log-target=file:" + new File(workingDir, "pulse.log").getAbsolutePath();

        return ProcessHelper.exec(command, daemonEnv.toStringArray(), workingDir);
    }
}
