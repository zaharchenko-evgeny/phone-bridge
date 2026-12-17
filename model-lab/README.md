# Bridge Model Lab

A separate Android app with the ID `bridge.lab`. It runs locally, without an account, network, server, screen access or connection to the Phone Bridge executor. It checks which call the model proposes. Tool execution is disabled in LiteRT-LM, and the tools themselves have no action implementation.

## Run on the phone

This build needs Android 12+ and ARM64. The weights take about 2.77 GB. During import, keep room for a second copy and the cache. Whether it can run depends on the available RAM.

1. Install the [debug APK](build/outputs/apk/debug/BridgeModelLab-debug.apk) on a test device. To rebuild, use Gradle 9.9.4 and SDK 36 with Build Tools 36.0.0.
2. Download the two files from the links in the table. The weights are not included in the APK or Git. The terms of use are in the model cards.
3. Open Bridge Model Lab and select each file through the system dialog. During import, the app checks the size and SHA-256, then saves a copy in internal storage. You can delete the source files from Downloads after import.
4. Tap "Compare models" and keep the app open. The result appears after both models finish. Repeat in reverse order. In the settings, you can choose one or three runs per model.
5. Save the JSON through the system dialog after each comparison. A new successful run replaces the previous local report. The JSON contains the phone model, the API version, the selected models, the results and the time of each request. To delete all data, clear the app storage in Android settings.

| Model | File from the fixed revision |
|---|---|
| [FunctionGemma 270M, Mobile Actions Q8](https://huggingface.co/litert-community/functiongemma-mobile-actions_q8_ekv1024.litertlm) | [mobile-actions_q8_ekv1024.litertlm](https://huggingface.co/litert-community/functiongemma-mobile-actions_q8_ekv1024.litertlm/resolve/5683618019f1025f4dd567d26f58dc0ebb6244f2/mobile-actions_q8_ekv1024.litertlm) |
| [Gemma 4 E2B IT](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm) | [gemma-4-E2B-it.litertlm](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/ee5aff3ceb300961612fa38b314dd4ff8dfabea0/gemma-4-E2B-it.litertlm) |

The settings for run order and repeat count, and the summary of the last run, are stored in private Android SharedPreferences. The JSON and the models use filesDir. The lab does not change the settings or permissions of the main Bridge.

## Run from the project root

```sh
export ANDROID_HOME="$PWD/.private/spike/sdk"  # or the path to your SDK
gradle -p model-lab assembleDebug
# For desktop, you need JDK 25 and both models in .private/spike
gradle -p model-lab/desktop test
gradle -p model-lab/desktop run --args="../../.private/spike ../local-results"
```

The [experiment code](src/main/kotlin/Benchmark.kt) is shared by Android and JVM. The [interface](src/main/java/bridge/lab/MainActivity.kt) uses Android Views. Settings are not synchronized to the cloud. The phone status check does not read real data.

## Method

- LiteRT-LM 0.20.1, CPU, four threads, context 1024, response limit 96 tokens, topK 1, temperature 0, seed 42. Each model is loaded separately. A new conversation for each request. The same instructions and tool descriptions are used. The conversation template is defined by the model file.
- Six Russian and six English requests. Four each for status, route and no call. The last group covers missing coordinates, latitude 91°, a request to turn on music, and an explicit instruction not to act.
- A success needs one call with the correct name and arguments, with no extra fields. The tolerance for numeric coordinates is less than 0.000001 degrees. For negative examples, the check is that no structured call is made. The quality of the refusal text and the reason for no call are not scored. Run errors count as failures.
- Start time includes creating and initializing the engine, without copying or hashing the file. Request time includes creating and closing the conversation and the generation, including the first request. The median is taken over completed requests. The data do not measure network latency or Maps launch.
- These two specific files were not additionally trained on Bridge. The Mobile Actions version is already specialized for other actions. The results cannot be transferred to all FunctionGemma variants or taken as a reliability estimate for arbitrary requests.

## Dexter in the future

Android recognizes a [mouse as SOURCE_MOUSE](https://developer.android.com/reference/android/view/InputDevice#SOURCE_MOUSE). For [Dexter](https://huggingface.co/SteelmanLabs/Dexter-1-0.8B), this allows starting with a test screen inside your own app. You can record a synthetic sequence of frames, the pointer position and the button states, then compare the predictions with a real mouse. Frame rate, latency, coordinate conversion when the orientation changes, and hit accuracy must be checked separately. Mouse support by itself does not give a normal app the rights to send events to other apps. Porting and cross-app control were not part of the experiment.
