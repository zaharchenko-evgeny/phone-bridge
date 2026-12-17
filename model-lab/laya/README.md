# Laya Android · offline next-action probe

Install [LayaProbe-debug.apk](android/build/outputs/apk/debug/LayaProbe-debug.apk) on ARM64 Android 12 or later. Open **Laya Probe** to start. **Run again** repeats all 14 cases with a fresh ONNX Runtime session. Allow about 1 GB of free storage for the APK, cache and installation. There is no network, Accessibility or account requirement. The app has no connection to Phone Bridge and performs no device actions.

## Measurement

[Android 15 ARM64 emulator run](../../docs/laya-android.png). The 334 MB INT8 graph runs on four CPU threads. Load time excludes copying weights to cache. Timings cover session.run on precomputed tensors, excluding tokenization, screen capture, candidate preparation and host decoding. Each input has two questions, padded to 208 tokens and 12 marker slots. The test compares operation and target argmax with separately stored labels. The typing case checks INPUT_TEXT with a single editing field and does not require the target head. PyTorch agreement counts both output heads for all examples. The emulator does not predict physical Pixel latency.

The [fixture generator](../../test/loop/src/main/kotlin/CompareUi.kt) constructs synthetic Clock, Files, Settings, Maps and Books states. Gemma receives the existing Kotlin action prompt, visible text, controls, back and a short action history. Laya receives the goal, a short history and indexed accessibility-style options following the [reference serialization](https://github.com/Byun11/laya-android/blob/main/src/serialization.py). The two adapters have different inputs and runtimes. Each desktop time includes its own host-side decision call, excluding model initialization. This is a small comparison of next actions. It measures neither full task success nor the quality of a multi-step plan.

| Case | Expected | Laya CPU | Laya Android INT8 | Gemma CPU |
|---|---|---|---|---|
| Stopwatch EN | Stopwatch | ✓ | ✓ | ✓ |
| Stopwatch RU | Stopwatch | ✓ | ✓ | Timer |
| Timer tab | Timer | ✓ | ✓ | ✓ |
| Start | Start | ✓ | ✓ | ✓ |
| Pause | Pause | ✓ | ✓ | ✓ |
| Files | Search | Wait | ✓ | ✓ |
| Enter query | Input text | ✓ | ✓ | ✓ |
| Settings | Display | ✓ | ✓ | ✓ |
| Theme | Dark theme | ✓ | ✓ | ✓ |
| Maps EN | Search here | ✓ | ✓ | ✓ |
| Maps RU | Search here | ✓ | ✓ | ✓ |
| Place | Marienplatz, Munich | ✓ | Station | ✓ |
| Book RU | Play | ✓ | ✓ | ✓ |
| Book EN | Play | Library | Library | ✓ |

## Reproduce from the project root

Use JDK 25 for the JVM inference process, Gradle, Python 3.12, uv and Android SDK 36. Provide the existing Gemma 4 E2B LiteRT-LM file at the path below. The private directory holds downloaded weights and generated artifacts. The Android Gradle project packages only policy.onnx and probes.json from that directory.

```sh
mkdir -p .private/laya/encoder .private/laya/tokenizer
(
  cd .private/laya
  uv venv --python 3.12 .venv
  uv pip install laya==0.3.28 torch==2.15.0 transformers==5.27.1 onnx==1.23.2 onnxruntime==1.32.0
  base=https://huggingface.co/ByunByun/laya-android/resolve/5a03b2bc4220ec786a00a87eacdaa75cb844bd6b
  for f in model.safetensors rl_agent_config.json encoder/config.json tokenizer/tokenizer.json tokenizer/tokenizer_config.json tokenizer/special_tokens_map.json; do
    curl -fsSL --retry 2 "$base/$f" -o "$f" || exit 1
  done
)
gradle -p test/loop compareUi --args="../../.private/spike/gemma-4-E2B-it.litertlm ../../.private/laya/trials.tsv"
.private/laya/.venv/bin/python model-lab/laya/compare.py .private/laya
(cd .private/laya && .venv/bin/python ../../model-lab/laya/export_probe.py)
gradle -p model-lab/laya/android assembleDebug lintDebug
```

[ByunByun/laya-android](https://huggingface.co/ByunByun/laya-android) publishes the specialized Apache-2.0 weights. The export checks their SHA-256, uses the pinned Python package's internal batch hook, verifies padded PyTorch decisions and exports a fixed ONNX graph with MatMul and Gather quantization. It omits the confidence head. The Android app includes model notices under assets. The separate [multilingual LiteRT checkpoint](https://huggingface.co/litert-community/Laya-Multilingual-LiteRT) has different weights.

Before using this inside Phone Bridge, implement dynamic tokenization and candidate mapping, measure actual device memory and latency, evaluate ambiguous and unsupported goals, and keep the existing permissions and independent goal checks. A classifier choice is never permission to act.
