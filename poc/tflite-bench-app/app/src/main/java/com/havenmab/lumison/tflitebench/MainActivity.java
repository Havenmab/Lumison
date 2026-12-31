package com.havenmab.lumison.tflitebench;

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
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.tensorflow.lite.DataType;
import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;

import java.io.ByteArrayOutputStream;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Standalone LiteRT/TFLite benchmark for the StarryStream v1 TFLite conversion (arm64-v8a). */
public class MainActivity extends Activity {
    private static final String TAG = "StarryTfliteBench";
    private static final String MODEL_FP32 = "starry-stream-v1-fp32.tflite";
    private static final String MODEL_MIXED = "starry-stream-v1-fp32_dyn_bottleneck_int8.tflite";
    private static final String E2E_PCM_ASSET = "e2e_pcm_spleeter_tail2s.f32";
    private static final int E2E_PARITY_CHUNKS = 16;
    private static final String PARITY_CHUNKS_ASSET = "parity_chunks_fp32.bin";
    private static final String NL = System.lineSeparator();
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
    private static final long[] VOCAL_PROB_SHAPE = {1, 1, 2};
    private static final int STATE_COUNT = STATE_NAMES.length;
    private static final int INPUT_COUNT = 1 + STATE_COUNT;
    private static final int OUTPUT_COUNT = 2 + STATE_COUNT;
    private static final int WARMUP = 8;
    private static final int MEASURED = 32;
    private static final double CHUNK_MS = 2048.0 * 1000.0 / 44100.0;
    private static final int[] TEST_THREADS = {1, 2, 3, 4, 6};

    private TextView statusView;
    private TextView resultView;
    private Button runButton;
    private Button copyButton;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile String resultText = "";

    private static final class Config {
        final String name;
        final int threads;
        final String modelKey;

        Config(String name, int threads, String modelKey) {
            this.name = name;
            this.threads = threads;
            this.modelKey = modelKey;
        }
    }

    private static final class ParityOut {
        final float[][] vocals;
        final float[][] probs;
        final float[][] finalStates;

        ParityOut(float[][] vocals, float[][] probs, float[][] finalStates) {
            this.vocals = vocals;
            this.probs = probs;
            this.finalStates = finalStates;
        }
    }

    private static final class IoBuffers implements AutoCloseable {
        final Interpreter interp;
        final ByteBuffer stft;
        final ByteBuffer[] statesA = new ByteBuffer[STATE_COUNT];
        final ByteBuffer[] statesB = new ByteBuffer[STATE_COUNT];
        final ByteBuffer outVocals;
        final ByteBuffer outProb;
        final Object[] inputs = new Object[INPUT_COUNT];
        final Map<Integer, Object> outputs = new HashMap<>();

        IoBuffers(File modelFile, int threads) {
            Interpreter.Options options = new Interpreter.Options();
            options.setNumThreads(threads);
            options.setUseXNNPACK(true);
            interp = new Interpreter(modelFile, options);
            interp.allocateTensors();
            verifyModel();
            stft = directBuffer(count(STFT_SHAPE));
            for (int i = 0; i < STATE_COUNT; i++) {
                int n = count(STATE_SHAPES[i]);
                statesA[i] = directBuffer(n);
                statesB[i] = directBuffer(n);
            }
            outVocals = directBuffer(count(STFT_SHAPE));
            outProb = directBuffer(count(VOCAL_PROB_SHAPE));
        }

        private void verifyModel() {
            if (interp.getInputTensorCount() != INPUT_COUNT) {
                throw new IllegalStateException("input count " + interp.getInputTensorCount() + " != " + INPUT_COUNT);
            }
            if (interp.getOutputTensorCount() != OUTPUT_COUNT) {
                throw new IllegalStateException("output count " + interp.getOutputTensorCount() + " != " + OUTPUT_COUNT);
            }
            for (int i = 0; i < INPUT_COUNT; i++) {
                verifyTensor(interp.getInputTensor(i), expectedInputShape(i), "input " + i);
            }
            for (int i = 0; i < OUTPUT_COUNT; i++) {
                verifyTensor(interp.getOutputTensor(i), expectedOutputShape(i), "output " + i);
            }
        }

        private static void verifyTensor(Tensor t, long[] expected, String label) {
            if (t.dataType() != DataType.FLOAT32) {
                throw new IllegalStateException(label + " dtype " + t.dataType() + " != FLOAT32");
            }
            int[] shape = t.shape();
            if (!shapeMatches(shape, expected)) {
                throw new IllegalStateException(label + " shape " + Arrays.toString(shape) + " expected " + Arrays.toString(expected));
            }
        }

        void setStft(float[] data) {
            // ByteBuffer.asFloatBuffer() derives its limit from remaining bytes; after TFLite reads a
            // direct input buffer, position may sit at the end. Work on a freshly cleared duplicate.
            ByteBuffer dup = stft.duplicate().order(ByteOrder.nativeOrder());
            dup.clear();
            FloatBuffer fb = dup.asFloatBuffer();
            fb.put(data);
        }

        void beginStep(boolean useA) {
            ByteBuffer[] cur = statesForStep(useA);
            ByteBuffer[] next = statesForStep(!useA);
            inputs[0] = rewind(stft);
            for (int i = 0; i < STATE_COUNT; i++) {
                inputs[1 + i] = rewind(cur[i]);
            }
            clear(outVocals);
            clear(outProb);
            outputs.put(0, outVocals);
            outputs.put(1, outProb);
            for (int i = 0; i < STATE_COUNT; i++) {
                outputs.put(2 + i, clear(next[i]));
            }
        }

        ByteBuffer[] statesForStep(boolean useA) {
            return useA ? statesA : statesB;
        }

        void run() {
            interp.runForMultipleInputsOutputs(inputs, outputs);
        }

        float[] readOutput(ByteBuffer buffer, int floats) {
            float[] out = new float[floats];
            readOutputInto(buffer, out);
            return out;
        }

        void readOutputInto(ByteBuffer buffer, float[] out) {
            // After TFLite copies an output into a direct ByteBuffer, its position is at the end.
            // asFloatBuffer() would then yield limit=0, so clear a duplicate first.
            ByteBuffer dup = buffer.duplicate().order(ByteOrder.nativeOrder());
            dup.clear();
            FloatBuffer fb = dup.asFloatBuffer();
            fb.get(out);
        }

        @Override
        public void close() {
            interp.close();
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
        intro.setText("StarryStream v1 TFLite 端到端基准（LiteRT 2.5.0 / XNNPACK）" + NL
                + "模型：FP32 + 混合 INT8（仅 bottleneck 卷积动态 int8，encoder/decoder 保持 FP32）；单块 2048 样本 = 46.44 ms。" + NL
                + "1) 仅模型：STFT 域对齐 + 耗时；2) 端到端流式：真实 44.1 kHz PCM -> native kissfft STFT -> 模型 -> iSTFT -> PCM，输出 STFT/模型/iSTFT 分项耗时。" + NL
                + "依次测 1/2/3/4/6 线程；请保持前台、勿切换应用（全程约 1–2 分钟）。");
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
        buttons.addView(runButton, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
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
        resultView.setTextSize(11f);
        resultView.setTextColor(Color.rgb(20, 20, 25));
        resultView.setTextIsSelectable(true);
        scroll.addView(resultView);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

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
        new Thread(this::benchmarkThread, "starry-tflite-bench").start();
    }

    private void benchmarkThread() {
        String text;
        try {
            text = runBenchmark();
        } catch (Throwable t) {
            Log.e(TAG, "benchmark failed", t);
            text = "测试失败:" + NL + Log.getStackTraceString(t);
        }
        String savedPath = saveResult(text);
        if (savedPath != null) {
            text = text + NL + "Result file: " + savedPath;
        }
        final String finalText = text;
        resultText = finalText;
        for (String line : finalText.split(NL)) {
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
        setStatus("复制模型到缓存...");
        Map<String, File> models = new LinkedHashMap<>();
        models.put("FP32", prepareModel(MODEL_FP32));
        models.put("MIXED_INT8", prepareModel(MODEL_MIXED));
        StringBuilder out = new StringBuilder();
        out.append("=== StarryStream v1 TFLite benchmark (LiteRT 2.5.0, XNNPACK, arm64-v8a) ===").append(NL);
        out.append("Device: ").append(deviceLine()).append(NL);
        for (Map.Entry<String, File> entry : models.entrySet()) {
            out.append(String.format(Locale.US, "Model %-9s: %d bytes, sha256=%s", entry.getKey(), entry.getValue().length(), sha256(entry.getValue()))).append(NL);
        }
        out.append(String.format(Locale.US, "Chunk: 2048 samples @ 44.1 kHz = %.2f ms; warmup=%d measured=%d", CHUNK_MS, WARMUP, MEASURED)).append(NL);
        out.append("Timing includes runForMultipleInputsOutputs plus state I/O buffers; excludes STFT/iSTFT/playback.").append(NL);
        out.append("XNNPACK enabled on all runs; state feedback in NCHW layout; thread priority default.").append(NL).append(NL);

        float[] stftData = buildTestStft();
        float[][] parityChunks = null;
        try {
            parityChunks = readParityChunks();
            out.append("Parity chunks loaded: " + parityChunks.length + " real-audio STFT chunks (zero initial state).").append(NL);
        } catch (Throwable t) {
            Log.e(TAG, "parity chunks unavailable", t);
            out.append("Parity chunks unavailable: " + t).append(NL);
        }
        if (parityChunks != null) {
            setStatus("数值对齐检查...");
            try {
                ParityOut ref = runParity(models.get("FP32"), parityChunks);
                for (String key : models.keySet()) {
                    if ("FP32".equals(key)) {
                        continue;
                    }
                    out.append(parityLine(key + " vs FP32", ref, runParity(models.get(key), parityChunks), parityChunks.length)).append(NL);
                }
            } catch (Throwable t) {
                Log.e(TAG, "parity check failed", t);
                out.append("Parity check FAILED: " + Log.getStackTraceString(t)).append(NL);
            }
        }
        out.append(NL);

        List<Config> configs = new ArrayList<>();
        for (String key : models.keySet()) {
            for (int threads : TEST_THREADS) {
                configs.add(new Config(key + " t" + threads, threads, key));
            }
        }
        for (Config cfg : configs) {
            setStatus("正在测试 " + cfg.name + " ...");
            try {
                String line = benchOne(models.get(cfg.modelKey), cfg, stftData);
                out.append(line).append(NL);
                Log.i(TAG, line);
            } catch (Throwable t) {
                String err = cfg.name + ": FAILED " + t;
                out.append(err).append(NL);
                Log.e(TAG, err, t);
            }
        }
        // End-to-end streaming: real 44.1 kHz PCM -> native STFT -> TFLite model -> native iSTFT -> PCM.
        out.append(NL).append("=== E2E streaming (real 44.1 kHz PCM, native kissfft STFT/iSTFT + TFLite) ===").append(NL);
        float[] e2ePcm = null;
        try {
            e2ePcm = readE2ePcm();
            int chunksAvailable = e2ePcm.length / StarryDsp.PCM_SAMPLES;
            out.append(String.format(Locale.US, "E2E PCM: %d full 2048-frame chunks available; warmup=%d measured=%d, parity=%d", chunksAvailable, WARMUP, MEASURED, E2E_PARITY_CHUNKS)).append(NL);
            if (chunksAvailable < WARMUP + MEASURED || chunksAvailable < E2E_PARITY_CHUNKS) {
                throw new IllegalStateException("E2E PCM too short: " + chunksAvailable + " chunks");
            }
        } catch (Throwable t) {
            Log.e(TAG, "e2e pcm unavailable", t);
            out.append("E2E PCM unavailable: " + t).append(NL);
        }
        if (e2ePcm != null) {
            setStatus("端到端对齐检查...");
            try {
                float[][] e2eRef = runE2ePcm(models.get("FP32"), e2ePcm, E2E_PARITY_CHUNKS, 2);
                for (String key : models.keySet()) {
                    if ("FP32".equals(key)) {
                        continue;
                    }
                    float[][] e2eTest = runE2ePcm(models.get(key), e2ePcm, E2E_PARITY_CHUNKS, 2);
                    out.append(e2eParityLine(key + " vs FP32", e2eRef, e2eTest, E2E_PARITY_CHUNKS)).append(NL);
                }
            } catch (Throwable t) {
                Log.e(TAG, "e2e parity failed", t);
                out.append("E2E parity FAILED: " + Log.getStackTraceString(t)).append(NL);
            }
            for (Config cfg : configs) {
                setStatus("端到端测试 " + cfg.name + " ...");
                try {
                    String line = benchOneE2e(models.get(cfg.modelKey), cfg, e2ePcm);
                    out.append(line).append(NL);
                    Log.i(TAG, line);
                } catch (Throwable t) {
                    String err = "E2E " + cfg.name + ": FAILED " + t;
                    out.append(err).append(NL);
                    Log.e(TAG, err, t);
                }
            }
        }
        out.append(NL).append("Done.").append(NL);
        return out.toString();
    }

    private float[] readE2ePcm() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream in = getAssets().open(E2E_PCM_ASSET)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
        }
        byte[] data = bos.toByteArray();
        if (data.length % Float.BYTES != 0) {
            throw new IllegalStateException("e2e PCM asset length not a multiple of 4: " + data.length);
        }
        if (data.length < (WARMUP + MEASURED) * StarryDsp.PCM_SAMPLES * Float.BYTES) {
            throw new IllegalStateException("e2e PCM asset too short: " + data.length + " bytes");
        }
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        FloatBuffer fb = bb.asFloatBuffer();
        float[] pcm = new float[data.length / Float.BYTES];
        fb.get(pcm);
        return pcm;
    }

    private float[][] runE2ePcm(File modelFile, float[] pcmAll, int chunkCount, int threads) throws Exception {
        try (IoBuffers io = new IoBuffers(modelFile, threads); StarryDsp dsp = new StarryDsp()) {
            float[] pcmIn = new float[StarryDsp.PCM_SAMPLES];
            float[] stftIn = new float[StarryDsp.TENSOR_SIZE];
            float[] vocOut = new float[StarryDsp.TENSOR_SIZE];
            float[] pcmOut = new float[StarryDsp.PCM_SAMPLES];
            float[][] outputs = new float[chunkCount][];
            boolean useA = true;
            for (int c = 0; c < chunkCount; c++) {
                System.arraycopy(pcmAll, c * StarryDsp.PCM_SAMPLES, pcmIn, 0, StarryDsp.PCM_SAMPLES);
                dsp.analyze(pcmIn, stftIn);
                io.setStft(stftIn);
                io.beginStep(useA);
                io.run();
                io.readOutputInto(io.outVocals, vocOut);
                dsp.synthesize(vocOut, pcmOut);
                outputs[c] = Arrays.copyOf(pcmOut, pcmOut.length);
                useA = !useA;
            }
            return outputs;
        }
    }

    private String e2eParityLine(String label, float[][] ref, float[][] test, int chunkCount) {
        double refSum = 0.0, errSum = 0.0, maxAbs = 0.0;
        boolean finite = true;
        long samples = 0;
        for (int c = 0; c < chunkCount; c++) {
            for (int i = 0; i < ref[c].length; i++) {
                double r = ref[c][i];
                double q = test[c][i];
                double e = q - r;
                if (!Double.isFinite(r) || !Double.isFinite(q)) {
                    finite = false;
                }
                refSum += r * r;
                errSum += e * e;
                maxAbs = Math.max(maxAbs, Math.abs(e));
                samples++;
            }
        }
        double snr = 10.0 * Math.log10(Math.max(refSum, 1e-30) / Math.max(errSum, 1e-30));
        double refRms = Math.sqrt(refSum / Math.max(1.0, (double) samples));
        double errRms = Math.sqrt(errSum / Math.max(1.0, (double) samples));
        return String.format(Locale.US,
                "E2E parity %s (%d chunks real PCM, zero init state): PCM SNR=%.1f dB, err_rms=%.4g, max_abs=%.4g, ref_rms=%.4g, finite=%s",
                label, chunkCount, snr, errRms, maxAbs, refRms, finite);
    }

    private String benchOneE2e(File modelFile, Config cfg, float[] pcmAll) throws Exception {
        long createStart = System.nanoTime();
        try (IoBuffers io = new IoBuffers(modelFile, cfg.threads); StarryDsp dsp = new StarryDsp()) {
            double createMs = (System.nanoTime() - createStart) / 1e6;
            float[] pcmIn = new float[StarryDsp.PCM_SAMPLES];
            float[] stftIn = new float[StarryDsp.TENSOR_SIZE];
            float[] vocOut = new float[StarryDsp.TENSOR_SIZE];
            float[] pcmOut = new float[StarryDsp.PCM_SAMPLES];
            long[] analyzeNs = new long[MEASURED];
            long[] modelNs = new long[MEASURED];
            long[] synthNs = new long[MEASURED];
            long[] totalNs = new long[MEASURED];
            long[] nativeNs = new long[MEASURED];
            int nativeCount = 0;
            boolean useA = true;
            for (int step = 0; step < WARMUP + MEASURED; step++) {
                System.arraycopy(pcmAll, step * StarryDsp.PCM_SAMPLES, pcmIn, 0, StarryDsp.PCM_SAMPLES);
                long t0 = System.nanoTime();
                dsp.analyze(pcmIn, stftIn);
                long t1 = System.nanoTime();
                io.setStft(stftIn);
                io.beginStep(useA);
                io.run();
                io.readOutputInto(io.outVocals, vocOut);
                Long nativeDuration = io.interp.getLastNativeInferenceDurationNanoseconds();
                long t2 = System.nanoTime();
                dsp.synthesize(vocOut, pcmOut);
                long t3 = System.nanoTime();
                useA = !useA;
                if (step >= WARMUP) {
                    int slot = step - WARMUP;
                    analyzeNs[slot] = t1 - t0;
                    modelNs[slot] = t2 - t1;
                    synthNs[slot] = t3 - t2;
                    totalNs[slot] = t3 - t0;
                    if (nativeDuration != null) {
                        nativeNs[nativeCount++] = nativeDuration;
                    }
                }
            }
            double[] totalMs = toMs(totalNs);
            double meanMs = mean(totalMs);
            double p95Ms = percentile(totalMs, 95);
            String nativeStr = "n/a";
            if (nativeCount > 0) {
                nativeStr = String.format(Locale.US, "%.1f", mean(toMs(Arrays.copyOf(nativeNs, nativeCount))));
            }
            return String.format(Locale.US,
                    "E2E %s: create %.0f ms | total mean %.1f ms | p50 %.1f | p95 %.1f | p99 %.1f | rt(mean) %.2fx | rt(p95) %.2fx | analyze %.1f | model %.1f | synth %.1f | native %s ms",
                    cfg.name, createMs, meanMs, percentile(totalMs, 50), p95Ms, percentile(totalMs, 99),
                    CHUNK_MS / meanMs, CHUNK_MS / p95Ms, mean(toMs(analyzeNs)), mean(toMs(modelNs)), mean(toMs(synthNs)), nativeStr);
        }
    }

    private String parityLine(String label, ParityOut ref, ParityOut test, int chunkCount) {
        double vRef = 0.0, vErr = 0.0, pRef = 0.0, pErr = 0.0;
        double maxVocAbs = 0.0, maxProbAbs = 0.0;
        double sRef = 0.0, sErr = 0.0, stateMaxAbs = 0.0;
        long stateCount = 0;
        boolean finite = true;
        for (int c = 0; c < chunkCount; c++) {
            for (int i = 0; i < ref.vocals[c].length; i++) {
                double r = ref.vocals[c][i];
                double q = test.vocals[c][i];
                double e = q - r;
                if (!Double.isFinite(r) || !Double.isFinite(q)) {
                    finite = false;
                }
                vRef += r * r;
                vErr += e * e;
                maxVocAbs = Math.max(maxVocAbs, Math.abs(e));
            }
            for (int i = 0; i < ref.probs[c].length; i++) {
                double r = ref.probs[c][i];
                double q = test.probs[c][i];
                double e = q - r;
                if (!Double.isFinite(r) || !Double.isFinite(q)) {
                    finite = false;
                }
                pRef += r * r;
                pErr += e * e;
                maxProbAbs = Math.max(maxProbAbs, Math.abs(e));
            }
        }
        for (int s = 0; s < STATE_COUNT; s++) {
            for (int i = 0; i < ref.finalStates[s].length; i++) {
                double r = ref.finalStates[s][i];
                double q = test.finalStates[s][i];
                double e = q - r;
                if (!Double.isFinite(r) || !Double.isFinite(q)) {
                    finite = false;
                }
                sRef += r * r;
                sErr += e * e;
                stateMaxAbs = Math.max(stateMaxAbs, Math.abs(e));
                stateCount++;
            }
        }
        double vSnr = 10.0 * Math.log10(Math.max(vRef, 1e-30) / Math.max(vErr, 1e-30));
        double pSnr = 10.0 * Math.log10(Math.max(pRef, 1e-30) / Math.max(pErr, 1e-30));
        double stateErrRms = Math.sqrt(sErr / Math.max(1.0, (double) stateCount));
        return String.format(Locale.US,
                "Parity %s (%d chunks real STFT, zero init state): vocals SNR=%.1f dB, err_rms=%.4g, max_abs=%.4g | vocal_prob SNR=%.1f dB, max_abs=%.4g | final_state_max_abs=%.4g, state_err_rms=%.4g | finite=%s",
                label, chunkCount, vSnr, Math.sqrt(vErr / Math.max(1.0, (double) chunkCount * count(STFT_SHAPE))), maxVocAbs,
                pSnr, maxProbAbs, stateMaxAbs, stateErrRms, finite);
    }

    private ParityOut runParity(File modelFile, float[][] chunks) throws Exception {
        try (IoBuffers io = new IoBuffers(modelFile, 2)) {
            int count = chunks.length;
            float[][] vocals = new float[count][];
            float[][] probs = new float[count][];
            int stftN = count(STFT_SHAPE);
            int probN = count(VOCAL_PROB_SHAPE);
            boolean useA = true;
            for (int c = 0; c < count; c++) {
                io.setStft(chunks[c]);
                io.beginStep(useA);
                io.run();
                vocals[c] = io.readOutput(io.outVocals, stftN);
                probs[c] = io.readOutput(io.outProb, probN);
                useA = !useA;
            }
            ByteBuffer[] finalBufs = io.statesForStep(useA);
            float[][] finalStates = new float[STATE_COUNT][];
            for (int s = 0; s < STATE_COUNT; s++) {
                finalStates[s] = io.readOutput(finalBufs[s], count(STATE_SHAPES[s]));
            }
            return new ParityOut(vocals, probs, finalStates);
        }
    }

    private String benchOne(File modelFile, Config cfg, float[] stftData) throws Exception {
        long createStart = System.nanoTime();
        try (IoBuffers io = new IoBuffers(modelFile, cfg.threads)) {
            double createMs = (System.nanoTime() - createStart) / 1e6;
            io.setStft(stftData);
            boolean useA = true;
            long[] totalNs = new long[MEASURED];
            long[] nativeNs = new long[MEASURED];
            int nativeCount = 0;
            for (int step = 0; step < WARMUP + MEASURED; step++) {
                io.beginStep(useA);
                long t0 = System.nanoTime();
                io.run();
                long t1 = System.nanoTime();
                Long nativeDuration = io.interp.getLastNativeInferenceDurationNanoseconds();
                if (step >= WARMUP) {
                    int slot = step - WARMUP;
                    totalNs[slot] = t1 - t0;
                    if (nativeDuration != null) {
                        nativeNs[nativeCount++] = nativeDuration;
                    }
                }
                useA = !useA;
            }
            double[] totalMs = toMs(totalNs);
            double meanMs = mean(totalMs);
            double p95Ms = percentile(totalMs, 95);
            String nativeStr = "n/a";
            if (nativeCount > 0) {
                nativeStr = String.format(Locale.US, "%.1f", mean(toMs(Arrays.copyOf(nativeNs, nativeCount))));
            }
            return String.format(Locale.US,
                    "%s: create %.0f ms | mean %.1f ms | p50 %.1f | p95 %.1f | p99 %.1f | rt(mean) %.2fx | rt(p95) %.2fx | native mean %s ms",
                    cfg.name, createMs, meanMs, percentile(totalMs, 50), p95Ms, percentile(totalMs, 99),
                    CHUNK_MS / meanMs, CHUNK_MS / p95Ms, nativeStr);
        }
    }

    private File prepareModel(String assetName) throws Exception {
        File dest = new File(getCacheDir(), assetName);
        try (InputStream in = getAssets().open(assetName);
             OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
        if (dest.length() < 5_000_000L) {
            throw new IllegalStateException("model asset missing or truncated: " + assetName + " (" + dest.length() + ")");
        }
        return dest;
    }

    private float[][] readParityChunks() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream in = getAssets().open(PARITY_CHUNKS_ASSET)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
        }
        byte[] data = bos.toByteArray();
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (bb.remaining() < 4) {
            throw new IllegalStateException("parity chunks asset too small");
        }
        int count = bb.getInt();
        int n = count(STFT_SHAPE);
        if (count <= 0 || count > 256 || bb.remaining() != (long) count * n * Float.BYTES) {
            throw new IllegalStateException("parity chunks header mismatch: count=" + count + ", remaining=" + bb.remaining());
        }
        float[][] chunks = new float[count][n];
        for (int c = 0; c < count; c++) {
            for (int i = 0; i < n; i++) {
                chunks[c][i] = bb.getFloat();
            }
        }
        return chunks;
    }

    private static float[] buildTestStft() {
        int n = count(STFT_SHAPE);
        float[] values = new float[n];
        for (int i = 0; i < n; i++) {
            double x = i * 0.0137;
            values[i] = (float) (Math.sin(x) * 0.08 + Math.sin(x * 0.173) * 0.05);
        }
        return values;
    }

    private static long[] expectedInputShape(int i) {
        return i == 0 ? STFT_SHAPE : STATE_SHAPES[i - 1];
    }

    private static long[] expectedOutputShape(int i) {
        if (i == 0) {
            return STFT_SHAPE;
        }
        if (i == 1) {
            return VOCAL_PROB_SHAPE;
        }
        return STATE_SHAPES[i - 2];
    }

    private static boolean shapeMatches(int[] got, long[] expected) {
        if (got.length != expected.length) {
            return false;
        }
        for (int i = 0; i < got.length; i++) {
            if (got[i] != expected[i]) {
                return false;
            }
        }
        return true;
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

    private static ByteBuffer directBuffer(int floats) {
        return ByteBuffer.allocateDirect(floats * Float.BYTES).order(ByteOrder.nativeOrder());
    }

    private static ByteBuffer rewind(ByteBuffer buffer) {
        buffer.position(0);
        buffer.limit(buffer.capacity());
        return buffer;
    }

    private static ByteBuffer clear(ByteBuffer buffer) {
        buffer.clear();
        return buffer;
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
            File file = new File(dir, "starry-tflite-bench-result.txt");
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
            clipboard.setPrimaryClip(ClipData.newPlainText("Starry TFLite benchmark", text));
            Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show();
        }
    }
}
