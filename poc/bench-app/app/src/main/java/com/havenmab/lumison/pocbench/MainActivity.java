package com.havenmab.lumison.pocbench;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Log;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/** Standalone benchmark for the StarryStream v1 FP32 ONNX model on Android (arm64-v8a). */
public class MainActivity extends Activity {
    private static final String TAG = "StarryBench";
    private static final String MODEL_ASSET = "starry-stream-v1-fp32.onnx";
    private static final String[] STATE_NAMES = {
            "in_delay", "s1", "s2", "s3", "bn_conv", "bn_gru", "la_k", "la_v", "la_valid"
    };
    private static final long[][] STATE_SHAPES = {
            {1, 12, 2080},
            {1, 4, 768, 32},
            {1, 4, 352, 64},
            {1, 4, 96, 192},
            {1, 32, 96, 192},
            {1, 8, 96, 192},
            {1, 384, 64, 64},
            {1, 384, 64, 64},
            {1, 1, 1, 64}
    };
    private static final long[] STFT_SHAPE = {1, 4, 2049, 2};
    private static final int STATE_COUNT = STATE_NAMES.length;
    private static final int WARMUP = 8;
    private static final int MEASURED = 32;
    private static final double CHUNK_MS = 2048.0 * 1000.0 / 44100.0;

    private TextView statusView;
    private TextView resultView;
    private Button runButton;
    private Button copyButton;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile String resultText = "";

    private static final class Config {
        final String name;
        final int threads;
        final String ep;

        Config(String name, int threads, String ep) {
            this.name = name;
            this.threads = threads;
            this.ep = ep;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        final int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(245, 245, 247));
        root.setPadding(pad, pad, pad, pad);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom);
            return insets;
        });

        TextView intro = new TextView(this);
        intro.setText("StarryStream v1 基准测试\n"
                + "仅测 ONNX FP32 模型单块推理（2048 样本 = 46.44 ms），不含 STFT/iSTFT 与播放管线。\n"
                + "依次测试 CPU 1/2/3/4/6 线程与 XNNPACK；请保持前台、勿切换应用。");
        intro.setTextColor(Color.rgb(40, 40, 45));
        intro.setTextSize(13f);
        root.addView(intro);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        runButton = new Button(this);
        runButton.setText("开始测试");
        runButton.setOnClickListener(v -> startBenchmark());
        copyButton = new Button(this);
        copyButton.setText("复制结果");
        copyButton.setEnabled(false);
        copyButton.setOnClickListener(v -> copyResult());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        buttons.addView(runButton, btnLp);
        buttons.addView(copyButton, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(buttons);

        statusView = new TextView(this);
        statusView.setText("就绪");
        statusView.setTextColor(Color.rgb(60, 60, 70));
        statusView.setTextSize(14f);
        root.addView(statusView);

        ScrollView scroll = new ScrollView(this);
        resultView = new TextView(this);
        resultView.setTypeface(Typeface.MONOSPACE);
        resultView.setTextSize(12f);
        resultView.setTextColor(Color.rgb(20, 20, 25));
        resultView.setTextIsSelectable(true);
        scroll.addView(resultView);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        root.requestApplyInsets();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void setStatus(String text) {
        runOnUiThread(() -> statusView.setText(text));
    }

    private void startBenchmark() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        resultText = "";
        resultView.setText("");
        copyButton.setEnabled(false);
        runButton.setEnabled(false);
        statusView.setText("准备中...");
        new Thread(this::benchmarkThread, "starry-bench").start();
    }

    private void benchmarkThread() {
        String text;
        try {
            text = runBenchmark();
        } catch (Throwable t) {
            Log.e(TAG, "benchmark failed", t);
            text = "测试失败:\n" + Log.getStackTraceString(t);
        }
        String savedPath = saveResult(text);
        if (savedPath != null) {
            text = text + "\nResult file: " + savedPath;
        }
        final String finalText = text;
        resultText = finalText;
        for (String line : finalText.split("\n")) {
            Log.i(TAG, line);
        }
        runOnUiThread(() -> {
            resultView.setText(finalText);
            copyButton.setEnabled(true);
            statusView.setText("测试完成（可复制结果）");
            runButton.setEnabled(true);
            running.set(false);
        });
    }

    private String runBenchmark() throws Exception {
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        setStatus("复制模型到缓存...");
        File modelFile = prepareModel();
        StringBuilder out = new StringBuilder();
        out.append("=== StarryStream v1 benchmark (ONNX FP32, model step only) ===\n");
        out.append("Device: ").append(deviceLine()).append('\n');
        out.append(String.format(Locale.US, "Model: %d bytes, sha256=%s\n",
                modelFile.length(), sha256(modelFile)));
        out.append(String.format(Locale.US, "Chunk: 2048 samples @ 44.1 kHz = %.2f ms; warmup=%d measured=%d\n",
                CHUNK_MS, WARMUP, MEASURED));
        out.append("Note: session.run + state feedback copy only; excludes STFT/iSTFT/playback pipeline.\n");
        out.append("Thread priority: default. Keep app foreground and charging; results may vary with thermals.\n\n");
        List<Config> configs = Arrays.asList(
                new Config("CPU t1", 1, "cpu"),
                new Config("CPU t2", 2, "cpu"),
                new Config("CPU t3", 3, "cpu"),
                new Config("CPU t4", 4, "cpu"),
                new Config("CPU t6", 6, "cpu"),
                new Config("XNNPACK t2", 2, "xnnpack"),
                new Config("XNNPACK t4", 4, "xnnpack")
        );
        for (Config cfg : configs) {
            setStatus("正在测试 " + cfg.name + " ...");
            try {
                String line = benchOne(env, modelFile, cfg);
                out.append(line).append('\n');
                Log.i(TAG, line);
            } catch (Throwable t) {
                String err = cfg.name + ": FAILED " + t;
                out.append(err).append('\n');
                Log.e(TAG, err, t);
            }
        }
        out.append("\nDone.\n");
        return out.toString();
    }

    private String benchOne(OrtEnvironment env, File modelFile, Config cfg) throws Exception {
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        OrtSession session = null;
        OnnxTensor stftTensor = null;
        OnnxTensor[] stateA = new OnnxTensor[STATE_COUNT];
        OnnxTensor[] stateB = new OnnxTensor[STATE_COUNT];
        try {
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            options.setIntraOpNumThreads(cfg.threads);
            options.setInterOpNumThreads(1);
            if ("xnnpack".equals(cfg.ep)) {
                Map<String, String> epOpts = new HashMap<>();
                epOpts.put("intra_op_num_threads", String.valueOf(cfg.threads));
                epOpts.put("inter_op_num_threads", "1");
                options.addXnnpack(epOpts);
            }
            long createStart = System.nanoTime();
            session = env.createSession(modelFile.getAbsolutePath(), options);
            double createMs = (System.nanoTime() - createStart) / 1e6;

            if (!session.getInputNames().contains("stft")) {
                throw new IllegalStateException("missing input stft");
            }
            for (String nm : STATE_NAMES) {
                if (!session.getInputNames().contains("state_" + nm)) {
                    throw new IllegalStateException("missing input state_" + nm);
                }
            }

            int stftFloats = count(STFT_SHAPE);
            FloatBuffer stftBuf = directBuffer(stftFloats);
            for (int i = 0; i < stftFloats; i++) {
                double x = i * 0.0137;
                stftBuf.put((float) (Math.sin(x) * 0.08 + Math.sin(x * 0.173) * 0.05));
            }
            stftBuf.rewind();
            stftTensor = OnnxTensor.createTensor(env, stftBuf, STFT_SHAPE);

            FloatBuffer[] bufA = new FloatBuffer[STATE_COUNT];
            FloatBuffer[] bufB = new FloatBuffer[STATE_COUNT];
            for (int i = 0; i < STATE_COUNT; i++) {
                int n = count(STATE_SHAPES[i]);
                bufA[i] = directBuffer(n);
                bufB[i] = directBuffer(n);
                stateA[i] = OnnxTensor.createTensor(env, bufA[i], STATE_SHAPES[i]);
                stateB[i] = OnnxTensor.createTensor(env, bufB[i], STATE_SHAPES[i]);
            }

            Map<String, OnnxTensor> feeds = new HashMap<>();
            feeds.put("stft", stftTensor);
            boolean useA = true;
            long[] totalNs = new long[MEASURED];
            long[] runNs = new long[MEASURED];
            long[] copyNs = new long[MEASURED];
            for (int step = 0; step < WARMUP + MEASURED; step++) {
                OnnxTensor[] cur = useA ? stateA : stateB;
                FloatBuffer[] next = useA ? bufB : bufA;
                for (int i = 0; i < STATE_COUNT; i++) {
                    feeds.put("state_" + STATE_NAMES[i], cur[i]);
                }
                boolean record = step >= WARMUP;
                int slot = step - WARMUP;
                long t0 = System.nanoTime();
                OrtSession.Result result = session.run(feeds);
                long t1 = System.nanoTime();
                try {
                    for (int i = 0; i < STATE_COUNT; i++) {
                        String outName = "new_" + STATE_NAMES[i];
                        Optional<OnnxValue> maybe = result.get(outName);
                        if (!maybe.isPresent()) {
                            throw new IllegalStateException("missing output " + outName);
                        }
                        OnnxTensor tensor = (OnnxTensor) maybe.get();
                        FloatBuffer src = tensor.getFloatBuffer();
                        src.rewind();
                        FloatBuffer dst = next[i];
                        dst.clear();
                        dst.put(src);
                        dst.rewind();
                    }
                } finally {
                    result.close();
                }
                long t2 = System.nanoTime();
                if (record) {
                    totalNs[slot] = t2 - t0;
                    runNs[slot] = t1 - t0;
                    copyNs[slot] = t2 - t1;
                }
                useA = !useA;
            }

            double[] totalMs = toMs(totalNs);
            double[] runOnlyMs = toMs(runNs);
            double[] copyMs = toMs(copyNs);
            double meanMs = mean(totalMs);
            double p95Ms = percentile(totalMs, 95);
            return String.format(Locale.US,
                    "%s: session %.0f ms | mean %.1f ms | p50 %.1f | p95 %.1f | p99 %.1f | "
                            + "rt(mean) %.2fx | rt(p95) %.2fx | run-only %.1f ms | state-copy %.1f ms",
                    cfg.name, createMs, meanMs, percentile(totalMs, 50), p95Ms, percentile(totalMs, 99),
                    CHUNK_MS / meanMs, CHUNK_MS / p95Ms, mean(runOnlyMs), mean(copyMs));
        } finally {
            for (int i = 0; i < STATE_COUNT; i++) {
                closeQuietly(stateA[i]);
                closeQuietly(stateB[i]);
            }
            closeQuietly(stftTensor);
            closeQuietly(session);
            closeQuietly(options);
        }
    }

    private static int count(long[] shape) {
        long n = 1L;
        for (long d : shape) {
            n *= d;
        }
        if (n > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("tensor too large: " + n);
        }
        return (int) n;
    }

    private static FloatBuffer directBuffer(int floats) {
        return ByteBuffer.allocateDirect(floats * Float.BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
    }

    private static double[] toMs(long[] nanos) {
        double[] out = new double[nanos.length];
        for (int i = 0; i < nanos.length; i++) {
            out[i] = nanos[i] / 1e6;
        }
        return out;
    }

    private static double mean(double[] values) {
        double sum = 0.0;
        for (double v : values) {
            sum += v;
        }
        return values.length == 0 ? 0.0 : sum / values.length;
    }

    private static double percentile(double[] values, double p) {
        if (values.length == 0) {
            return 0.0;
        }
        double[] sorted = Arrays.copyOf(values, values.length);
        Arrays.sort(sorted);
        int idx = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        idx = Math.max(0, Math.min(sorted.length - 1, idx));
        return sorted[idx];
    }

    private File prepareModel() throws Exception {
        File dest = new File(getCacheDir(), MODEL_ASSET);
        try (InputStream in = getAssets().open(MODEL_ASSET);
             OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
        if (dest.length() < 30_000_000L) {
            throw new IllegalStateException("model asset missing or truncated: " + dest.length());
        }
        return dest;
    }

    private static String sha256(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    private String deviceLine() {
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        if (am != null) {
            am.getMemoryInfo(mi);
        }
        return String.format(Locale.US,
                "%s %s (%s, %s, %s) | Android %s (API %d) | %s | cores=%d | RAM %.2f GB (avail %.2f GB)",
                Build.MANUFACTURER, Build.MODEL, Build.DEVICE, Build.HARDWARE, Build.DISPLAY,
                Build.VERSION.RELEASE, Build.VERSION.SDK_INT,
                TextUtils.join(",", Build.SUPPORTED_ABIS),
                Runtime.getRuntime().availableProcessors(),
                mi.totalMem / 1e9, mi.availMem / 1e9);
    }

    private String saveResult(String text) {
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) {
                return null;
            }
            File file = new File(dir, "starry-bench-result.txt");
            try (OutputStream out = new FileOutputStream(file)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            return file.getAbsolutePath();
        } catch (Throwable t) {
            Log.w(TAG, "could not save result", t);
            return null;
        }
    }

    private void copyResult() {
        String text = resultText;
        if (text == null || text.isEmpty()) {
            return;
        }
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("StarryStream benchmark", text));
            Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show();
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
        }
    }
}
