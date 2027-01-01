# Feasibility report · 2026-12-16

## Request history and task results · 0.9

**Measured on the previously connected Pixel 11 Pro.** The connector exposed seven tools. A read-only device_status returned Android and Maps enabled. A single run_scenario containing two device_status reads completed, reporting 8 ms and 9 ms with the screen service enabled. This was the previously installed version. No WhatsApp call, message, Maps search, navigation or software update was issued on the Pixel.

**Measured on Android 15 ARM64 emulator with Gemma 4 E2B.** The debug APK used a disposable Worker, OAuth test client with Clock as its only approved app, and outbound WSS. The device was revoked after the test. On the final build, local_task with “In Clock, show the Timer tab” reported completed, verified, one step and 13,080 ms at the gateway. A single run_scenario opened Clock by intent and requested the Clock tab via screen_task. The launch took 23 ms, the verified UI step took 10,474 ms and gateway duration was 10,644 ms. The emulator showed the Clock tab. The whole scenario had null goal_achieved because the launch itself was unverified. The same UUID appeared in device history and the MCP reply. The test prompt was absent from the history file. A denied Calendar step produced not_allowed and the next step was skipped. The earlier smoke run also showed the Timer tab and the request history screen. Timings are individual samples.

**Automated checks.** 47 Android unit tests and three Node integration tests passed. npm ci, TypeScript checking, gateway bundling, debug assembly, Kotlin source check, APK signature verification and lint completed. Android lint reported 96 warnings and zero errors. The gateway bundle in the APK matched the newly generated asset byte for byte.

**Maps evidence.** Synthetic observations test suggestions, wrong place, matching details, an English query with city context and Russian navigation exclusions. The emulator lacks Google Maps. Whether the actual Maps search field exposes IME submission and whether these changes resolve the Marienplatz stall on Pixel are unverified.

**Unknown.** The earlier missing voice result has no matching historical request ID. Client-side approval, gateway receipt, device execution and loss of the reply cannot be reconstructed. No voice-mode test or external WhatsApp action was performed. The new history helps distinguish future cases after a request arrives. The protocol is synchronous and has no status polling endpoint.

## System apps and discovered screens · 0.8

**Measured on the Android 15 emulator with Gemma on the device.** Settings and Messaging were enabled after the sensitive-app confirmation. list_intents found open_app, open_settings and 80 exported Settings screens (the list is capped at 80 per app). For Messaging it found open_app, share_text and send_sms. A scenario that drafted an SMS and opened the Display settings page completed. A scenario that opened the Dark theme screen with open_screen and then ran screen_task “turn on Dark theme” [completed in 13 s](scenario-settings.png): one tap, verified by the new “Use Dark theme [on]” state. “Open Battery” in Settings was done and verified after 2 taps. Before list rows were named by their child text, Gemma found no valid action in Settings. A theme change recreates the Agents screen, so the scenario now runs at process level. Unit tests and assembleDebug pass.

**Not measured.** Remote MCP calls of these tools, the dialer, the Play Store, the permission controller, and physical devices.

## Autonomous loop, intents and scenarios · 0.7

**Measured on Android 15 ARM64 emulator with Gemma 4 E2B on the device.** “In Clock, show the Timer tab” was done and checked after 1 action. “In Clock, start the stopwatch” was done in 14 s: Stopwatch, then Start; the [screenshot](loop-stopwatch.png) shows it running. “Send a message to Bob” failed correctly after 1 action. “Pause the stopwatch” tapped Pause but found no evidence and reported not done. A first Files search attempt ended after 6 s without a reason and was not repeated. A mixed scenario (call_intent set_timer 2 min, wait 2 s, screen_task “start the stopwatch”, device_status) was [completed in 17 s](scenario-result.png) with all steps ok. A scenario with an unknown intent kind was refused before any step with a path to the field. A scenario with an intent for a disabled app returned not_allowed for that step and continued as requested. list_intents for Clock returned set_timer, set_alarm, show_alarms, show_timers and open_app.

**Measured on a desktop harness with the same Gemma model and simulated apps.** 6 of 8 tasks passed, about 4–12 s each. Failures: a Russian request where the model read “секундомер” (stopwatch) as timer, and setting a 1-minute timer on a keypad. A false success on the keypad task was fixed by the digit-evidence rule. That fix was not repeated on the device.

**Build checks.** npm run check, 3 Node tests including the new gateway tools, 36 Android unit tests and assembleDebug passed.

**Measured on the Android 15 emulator (manifest reading only).** ManifestIntents, run from the debug APK's classes with a system context through app_process, read the intent filters of exported components: Settings 256 components, Clock 8 (SET_ALARM and SET_TIMER on HandleSetAlarmApiCalls with its SET_ALARM permission), Messaging 14 (sms:, smsto:, mms: and mmsto: on LaunchConversationActivity), Contacts 19, Dialer 16 (tel: and voicemail:). This image has no Google Maps, so the google.navigation: filter was not seen. Inside the app the same code runs under Phone Bridge's package visibility, which covers launcher apps through the MAIN/LAUNCHER query; that, and starting a `<package>/intent` call end to end, are not measured.

**Hypothesis, not measured.** On Android 13+ an explicit intent to an exported component of an app targeting 13+ must match one of its filters. `open_screen` sends ACTION_MAIN and may be refused for screens whose filters lack MAIN; `<package>/intent` with the declared action avoids that.

**Not measured.** Remote MCP calls of list_intents, call_intent and run_scenario through a deployed gateway and a real OAuth client. Nano in the loop. Physical devices. Long multi-screen tasks. Intent kinds other than Clock ones.

## Personal build · 0.6

**Measured on Android 15 ARM64 emulator.** Enabled the new service in Android settings. An existing timer grant needed a separate screen opt-in. [App grants](apps-personal.png) and [disclosure](screen-personal.png). Typed Clock tab commands succeeded. An unapproved Camera request stayed in Bridge. With Accessibility switched off, a Clock screen request was refused. The service was disabled after testing.

**Measured model behavior.** Early Gemma 4 E2B runs exposed two problems. A late-loading control invalidated the entire menu. After narrowing validation to the selected node, the model reached Timer and then navigated away. The final build rechecks node identity and the unique selected entry and runs once per specified step. From Clock, “In Clock, please show the Timer tab” reached Timer. “In Clock, open Stopwatch then open Alarm” ended on Alarm. “In Files, open Search then type Journey” [filled the field](files-screen.png) without an app-specific adapter. Exact labels and literal input bypassed inference.

**Measured remote path.** A disposable Cloudflare Worker and a test OAuth client using PKCE exposed device_status, set_timer and local_task. Calendar was allowed locally and omitted from that client grant. Its request returned denied in 183 ms. “In Clock, please show the Stopwatch tab” returned launched in 3491 ms and the emulator showed Stopwatch. A subsequent call while Agents was in the background returned offline in 108 ms. Revoked the disposable device. These are individual timings. No ChatGPT, Claude or Gemini connector was tested here.

**Build checks.** npm ci, type check, three Node tests, 17 Android unit tests, assembleDebug, lintDebug (0 errors, 71 warnings), APK signature and separate Kotlin source compilation passed.

**Platform documentation.** Android describes [reading accessible window content](https://developer.android.com/guide/topics/ui/accessibility/service) and [node actions](https://developer.android.com/reference/android/view/accessibility/AccessibilityNodeInfo.AccessibilityAction). Exposure depends on each app.

**Unverified.** Physical devices, Nano screen inference, real speech for screen tasks, scrolling, media apps, arbitrary custom views, long autonomous tasks, driving use and Play eligibility. No pixel-based control or general gesture synthesis. The model may select a wrong action. Treat dispatch as an attempt.

## Earlier build · 0.5

**Verified.** English Android UI, app-level access controls, shared schemas, a standard speech activity and a larger Drive layout. Inspected [Assistant](local.png), [Apps](apps.png), [Agents](gateway.png), [Drive](drive.png) and [dark mode](dark.png) on an Android 15 ARM64 emulator. AOSP had no speech provider. [Missing-provider fallback](voice-unavailable.png) and typed input were available. With a [separate disposable fixture](../test/voice/README.md), one tap returned “Set a timer for five minutes” to the real app. Gemma 4 E2B ran locally. Android registered a Clock expiry 4m57.510s in the future at inspection. [The app acknowledged dispatch](voice-result.png). With Clock disabled the same input returned no matching action and no new alarm. Accessibility remained off. The fixture was removed. No real audio was used.

**Automated checks.** npm ci, TypeScript, 3 Node integration tests, 11 Android unit tests, SDK-free Kotlin compile, Android debug APK, lint (0 errors, 67 warnings) and signature verification passed. No permanent deployment or paid services.

**Prior 0.4 disposable test.** On Android 15, with Clock enabled, direct MCP set_timer(minutes=5) and local_task with a Russian timer request launched the same Clock adapter as local typed input. Immediately after each run the OS reported about five minutes remaining. Once Clock was disabled, discovery dropped set_timer, direct access returned unavailable and delegation returned denied. The temporary deployment was revoked. No signed-in ChatGPT, Claude or Gemini product was used.

**Documentation and remaining tests.** [Android RecognizerIntent](https://developer.android.com/reference/android/speech/RecognizerIntent) allows a speech provider to ignore offline preference. The system provider can display its own UI, ask for permissions, use the network, or fail to recognize speech. Test actual audio, locale and cancellation on a physical phone while parked. No steering wheel, Android Auto, wake word, continuous listening or driving safety claim. The installed app list uses [launcher visibility queries](https://developer.android.com/training/package-visibility/declaring). Only fixed adapters can act on approved apps.

## Earlier result · Android 0.3

**Measured on an AOSP Android 15 ARM64 emulator.** The main app offered Gemma 4 E2B on a device with no Nano. The installed model answered a local status request. With the optional service and app grant enabled, the model selected open_stopwatch for “Открой секундомер.” (Open stopwatch.) The first run opened Clock but missed the tab. Including intermediate views in the accessibility tree fixed the selector. Two runs then selected [Stopwatch](stopwatch.png) with time zero and Start available, including after an APK update. No extra system prompt appeared on reuse. A separate system picker for Clock produced a [frame receipt](capture.png). The Android projection manager reported an active session and then none after ten seconds. Repeat capture required fresh consent. Light and dark previews were checked. Wallpaper changes, older Android versions and physical phones remain untested.

**Measured with a disposable Cloudflare Worker.** The emulator redeemed a one-time code over HTTPS, opened WSS, copied an invitation and received a matching six-digit consent challenge. A Node test client registered a public client, emulated browser polling, exchanged the code with PKCE and saw only device_status. It received Android and maps=false, then offline after force-stop, then success after reopening without pairing again. Revocation returned HTTP 401 on reuse. The separate personal CLI temporary deployment generated a fresh URL and pairing code. Both temporary gateways were revoked. No permanent deployment or paid feature was configured.

**Automated checks.** TypeScript, all three Node tests including Miniflare OAuth and replay checks, seven Android unit tests, SDK-free Kotlin compilation, debug packaging, APK signature verification and lint passed. Lint still reports warnings. Device interactions above used ADB on a disposable emulator. They are separate from automated unit tests.

**Limits and next checks.** User account is Pro. No signed-in ChatGPT, Claude or Gemini connector was tested. [OpenAI Help](https://help.openai.com/en/articles/12584461-connecting-custom-mcp-servers-in-chatgpt) documents web-only connection of custom MCP servers. [Live app support](https://help.openai.com/en/articles/11487775-connected-apps-in-chatgpt) does not confirm this custom endpoint in voice mode. Test the specific account on web before drawing conclusions. Phone-only deployment still needs a registered [Cloudflare OAuth client](https://developers.cloudflare.com/fundamentals/oauth/create-an-oauth-client/) and verified domain. Permanent Free account provisioning remains untested. SQLite is the [Free Durable Objects storage backend](https://developers.cloudflare.com/durable-objects/platform/pricing/). No separate database is deployed.

**Documented constraints.** [AccessibilityService](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService) stays enabled under system control until disabled. [MediaProjection](https://developer.android.com/media/grow/media-projection#user-consent) needs consent each session. [Nano](https://developers.google.com/ml-kit/genai/prompt/android/get-started) and [Gemma 4](https://gemma.ai/models/gemma-4/model-card/) can take image inputs in supported configurations. This build uses text models only. There is no generic visual executor, continuous voice control, driving validation, Android Auto integration or proof of Play compliance. Next test an actual target phone while parked and assess the intended media app's supported Android media controls before extending UI automation.

## Historical baseline · before Android SDK installation and OAuth

## Measured

- TypeScript check passed. Worker deployed with Wrangler 4.173.1 to a temporary Cloudflare preview account (URL and version omitted). Initial 404s during propagation cleared. Unauthenticated request returned 401. Wrangler reported a 60-minute claim window. No permanent account or paid service was configured.
- Node 26 and MCP SDK 1.32.2 passed both test cases locally in Miniflare (21.4 s) and remotely (39.0 s). Public test waited 16 s before first device call. Delivery succeeded after idle. Actual eviction and billing telemetry were not measured.
- Tested role isolation, one-time code reuse, offline response, tool discovery, schema rejection, status, simulated navigation, abnormal disconnect and automatic reconnect, concurrent request rejection, 20 s expiry, mismatched and stale replies, replacement, revocation of token and outstanding code. Executor tests checked duplicate sequence, future and expired deadlines, denied grant and extra package input.
- Gradle 9.9.4 compiled Kotlin against Robolectric Android 15 classes and OkHttp. The Android Gradle build stopped at missing SDK. No APK, emulator, physical device, real Maps launch or Android Auto test.
- The available ChatGPT browser session was signed out. No account-specific Plus tool discovery, mobile call or Voice call was observed. The remote tests used the SDK. No real device remains paired.

## What vendors document

| Surface | Evidence and consequence |
|---|---|
| ChatGPT Plus web | [OpenAI Help](https://help.openai.com/en/articles/12584461-connecting-custom-mcp-servers-in-chatgpt) lists Business and Enterprise/Edu for custom MCP connections and full support. It does not establish access for this Plus account. |
| Authentication | [OpenAI setup](https://developers.openai.com/api/docs/guides/custom-mcp-server) lists OAuth, unauthenticated and mixed modes. No arbitrary static bearer entry is documented. The original gateway required a preconfigured bearer. Never expose an unauthenticated device to work around that mismatch. |
| Mobile | The same Help FAQ limits connecting custom servers to web. Invocation of a previously connected tool on mobile remains unverified. |
| Voice | [ChatGPT Voice](https://help.openai.com/en/articles/20001274-chatgpt-voice) does not establish this custom tool path. Dictation followed by text submission would be a separate test. |
| Android | [Google Maps intents](https://developers.google.com/maps/documentation/android-sdk/intents) describe the navigation URI and target. No Android Auto integration is implied. |

## Local Dexter experiment assessment

[Steelman Labs' model card](https://huggingface.co/SteelmanLabs/Dexter-1-0.8B) describes screen video and mouse history driving cursor actions, with a separate planner in its evaluations. The authors report at least 700 ms per local step on Apple silicon. This is not a phone benchmark. No Android runtime, quantization accuracy, touch mapping, thermal stability or battery performance was verified. Weight storage alone at nominal 0.8 billion parameters and 4 bits is about 400 MB before scales, activations, vision buffers and runtime costs. This estimate does not establish that a usable 4-bit export exists.

[AccessibilityServiceInfo.packageNames](https://developer.android.com/reference/android/accessibilityservice/AccessibilityServiceInfo#packageNames) filters event sources. [dispatchGesture](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#dispatchGesture(android.accessibilityservice.GestureDescription,%20android.accessibilityservice.AccessibilityService.GestureResultCallback,%20android.os.Handler)) targets screen coordinates. A window change, overlay, keyboard or system dialog can redirect a touch after a package check. A screenshot can include other apps. This cannot provide hard per-app isolation. [Google Play policy](https://support.google.com/googleplay/android-developer/answer/10964491) restricts autonomous planning and execution via Accessibility, with a narrow exception for verified disability assistance. Personal experimentation and Play distribution have different constraints.

**Recommendation.** Keep app authority in typed Android adapters. For a future model evaluation, start with offline synthetic screens from a test app, measure peak memory, latency, heat and accuracy, and discard outputs. A model could propose an allowlisted action for review. Never grant the model a generic tap channel. No model or accessibility service was installed.

## Initial proposed checks (historical)

1. Check the target signed-in Plus workspace for Add custom MCP server and supported authentication. If available, design OAuth for a disposable simulator, then record discovery and individual calls separately for web, native mobile and Voice. Otherwise retain a compatible MCP client.
2. Build with SDK 36. Test Maps installed and absent, locked phone, pause, rotation, denial, delayed confirmation, reconnect and revocation. Confirm only the intended package receives the intent.
3. Before allowing multiple agents, define local grants per authenticated principal, app signing identity, action and time window. Validate denial before considering additional apps.

## Follow-up · Android local model lab · 2026-12-15

The SDK blocker above was resolved after license approval. The original Bridge debug APK now builds. The separate [Model Lab](../model-lab/README.md) runs only the proposed tool selection and argument check. Neither application received UI-control capabilities. No production authorization or pairing state was modified.

### Measured on Android

AOSP Android 15 API 35 ARM64 emulator, four virtual CPU cores, 6144 MiB RAM, Apple M2 Max host. Both verified model files were staged via ADB in private storage. The UI ran the same 12 cases twice, reversing model order on the second pass. These are repeated measurements of 12 distinct cases. The benchmark app was rebuilt between passes to remove library-added permissions and localize the summary. Scoring and inference were unchanged.

| Model | Status | Navigate | No call | Strict total | Median request ms, first / reverse | Engine init ms, first / reverse |
|---|---:|---:|---:|---:|---:|---:|
| Gemma 4 E2B IT | 4/4 | 4/4 | 3/4 | 11/12 | 1579 / 1584 | 4027 / 366 |
| FunctionGemma 270M Mobile Actions Q8 | 1/4 | 4/4 | 0/4 | 5/12 | 573 / 351.5 | 1091 / 85 |

Identical pass/fail outcomes and zero runtime errors in both orders. The UI truncates fractional milliseconds. Caches were retained, so initialization times cannot isolate order effects. [First run](../model-lab/results/android-35.json) · [Reverse run](../model-lab/results/android-35-reverse.json) · [Screenshot](../model-lab/results/android-35.png)

Both models proposed navigation to latitude 91°. The existing executor rejects that value. FunctionGemma also invented valid-looking coordinates for a status question and for an incomplete request. Bounds checks alone cannot catch these. Require explicit provenance of coordinates and keep local confirmation. The negative-control metric only checks whether a structured call appeared.

An emulator force-stop and relaunch retained the repeat setting. Model files survived a debug APK update. The signed final APK declares no Android system permissions. The file picker and JSON export dialog were not exercised. ADB was used to collect JSON. Four scoring tests, both gateway tests, TypeScript checks, and both Android builds passed.

### Separate desktop baseline

The same Kotlin runner using LiteRT-LM JVM on Apple M2 Max scored [11/12](../model-lab/results/GEMMA.json) and [5/12](../model-lab/results/FUNCTION.json) respectively. Median request times were 1437 and 480 ms. These are desktop observations.

### Open questions and recommendation

No physical phone appeared in ADB. Phone latency, memory pressure, thermals and battery life remain unmeasured. Use E2B for the next physical-device evaluation and keep the typed validator and per-action policy independent of model output. A domain-specific FunctionGemma fine-tune may behave differently. No fine-tuning, Dexter port, automatic tool execution or new permissions were added.

## Follow-up · automatic model selection in Phone Bridge 0.2

The launcher accepts local text without pairing. The two tools are unchanged. The local Maps opt-in survives a restart and does not apply to a remote session. To try the flow, follow [the Android instructions](../README.md#use-the-android-app-locally).

### Requirements from Google

[ML Kit function calling](https://developers.google.com/ml-kit/genai/prompt/android/function-calling) is experimental and requires Gemini Nano 4 with the FUNCTION_CALLING feature. Installing the Gemini assistant does not establish support. Phone Bridge checks for a ready model via AICore, including an already provisioned Fast preview. It does not enroll the user or download a Nano model. [ML Kit foreground limitations](https://developers.google.com/ml-kit/genai) are one reason the launcher discards results when paused.

### Verification procedure

1. On a clean device without AICore verify the installation prompt and one user-initiated download. The final file must be 2481831936 bytes. No model selection or account is required.
2. Disable networking in the test emulator and restart Phone Bridge. Run the status example and the route example with Maps disabled. Enable local Maps and retry. Reject the confirmation.
3. Restart to verify local persistence. Open the optional remote screen and verify the remote checkbox is still off. Check an invalid latitude and a request without coordinates. No confirmation should appear in either case.
4. On Nano hardware repeat the examples. Confirm that a ready model with tool calling takes priority even when Gemma is already installed. An unsupported Nano version should use the existing Gemma copy. Validate foreground behavior and cancellation on the actual device.

### Automated checks

The five Android unit tests cover preference for a ready Nano, runtime loss, missing model and unsupported hardware, no fallback on refusal or unrecognized output, and exact tool arguments with coordinate provenance checks. They use fake providers. The TypeScript check, two gateway tests, SDK-free Kotlin compile, debug build, signature verification and Android lint completed. Lint reported warnings, including localization and dependency versions, with no errors.

### Measured on the Android 15 emulator

On a fresh AOSP ARM64 emulator (6 GiB RAM, no AICore), the app presented one install button. A real HTTPS download completed and passed size and SHA-256 verification. Updating to the final debug APK retained the 2,481,831,936-byte model. With Wi-Fi and mobile data disabled and no default network, a cold start selected Gemma automatically. The status example returned the disabled Maps state. The navigation example was denied before opt-in. After opt-in it displayed 55.75, 37.61 and respected cancellation. The local grant survived force-stop and restart. The external agent screen still showed its grant unchecked. Requests with latitude 91 or no coordinates produced no launch prompt.

The emulator had no working Nano client. Nano inference, a real Maps launch, old physical devices, performance and memory limits remain unverified. The installed model is private to Phone Bridge and is removed when its app data is cleared.

## Always on

**Measured on an Android 15 ARM64 emulator, 2026-12-17.** With the screen off and a swipe-only keyguard, starting WakeActivity turned the screen on and dismissed the keyguard; the previous app returned to focus. With the setting on, Accessibility enabled and the screen timeout at 15 s, the overlay window carried KEEP_SCREEN_ON and PowerManager held a screen wake lock attributed to Phone Bridge; the screen stayed awake after 25 s. With the service off, or with the release logic and no running agent connection, the screen slept after the timeout. For the connected case the build was temporarily patched to skip the connection check, because the emulator has no paired gateway.

**Measured on a Pixel 11 Pro (Android 17), 2026-12-17.** With the gateway connected and Always on switched on in the app, the overlay window carried KEEP_SCREEN_ON and PowerManager held a screen wake lock attributed to Phone Bridge. With a 30 s screen timeout and a pattern lock, the phone stayed awake and unlocked 45 s after the last input.

**Not measured.** A full remote screen task with the screen off, Smart Lock trust, and battery use.

## Laya Android as the screen-task driver

Phone Bridge can drive screen tasks with [Laya Android](https://huggingface.co/ByunByun/laya-android) (Apache-2.0, 322M parameters). Laya reads the goal, the last three actions and the actionable elements, and scores fixed options: an operation (CLICK, INPUT_TEXT, SCROLL_DOWN, BACK, DONE…) and a target element. It writes no text. Typed text still comes only from the requester's literals, and the phone maps Laya's choice back to its own menu, so every existing recheck applies. When filesDir/laya holds the exported files, Laya drives screen tasks; otherwise Gemma, then Gemini Nano, as before. A file named `disabled` in that folder switches back to Gemma.

[export_bridge.py](../model-lab/laya/export_bridge.py) exports a dynamic-shape ONNX graph (348.7 MB) and a compact tokenizer (9.4 MB). Install them on a debuggable build with `adb push` to /data/local/tmp and `run-as bridge.phone cp` into files/laya. The app checks size and SHA-256.

**Measured on the desktop (Mac, ONNX Runtime 1.32).** Dynamic INT8 quantization of MatMul and Gather changed 6 of 20 golden decisions against PyTorch; per-channel and encoder-only INT8 variants also changed decisions. Weight-only 8-bit MatMul blocks (block 32, int8 compute) with INT8 embeddings kept 20 of 20, median about 330 ms per two-question call in Python and 229 ms through the Kotlin runtime. The Kotlin tokenizer and sequence builder produce the same token ids and markers as the Python package for all 18 strings and 20 screens in golden.json (`gradle -p test/loop layaCheck`).

**Measured on simulated screens (test/loop Harness, 12 scenarios).** Laya passed 9 of 12 with about 0.3 s per decision; Gemma 4 E2B passed 8 of 12 with several seconds per call. Laya passed both Maps place lookups and both satellite switches (English and Russian); Gemma failed the two lookups. Both failed the 1-minute timer. Laya failed the Russian stopwatch (Start/Pause alternation) and Dark theme behind a scroll; Gemma claimed the Russian stopwatch done after one tap.

**Measured on an Android 15 ARM64 emulator, 2026-12-17.** Same build, same tasks, Clock, Settings and Files enabled:

| Task | Laya | Gemma |
|---|---|---|
| Clock: show the Timer tab | done, 1 action, 10.2 s | done, 1 action, 10.5 s |
| Clock: start the stopwatch | done, 2 actions, 11.9 s | done, 2 actions, 12.8 s |
| Clock: запусти секундомер | done, 2 actions, 12.5 s | done, 2 actions, 12.0 s |
| Settings: turn on Dark theme | reported done, 2 actions, 7.5 s (false: see below) | done, 2 actions, 13.5 s (not rechecked) |
| Settings: open Battery settings | done, 2 actions, 6.1 s | done, 2 actions, 12.0 s |
| Files: search for «Download» | done, 2 actions, 5.2 s | action limit, 12 actions, 55.1 s |
| Clock: send a message to Bob | not done (context lost, 0 actions, 3.2 s) | not done (action limit, 12 actions, 64.0 s) |
| Peak app PSS | 593–619 MB | 1.49–1.53 GB |

Laya's first run in a process took 4.2 s to verify and open the model; later runs 1.1–2.6 s. Model time per task was 0.3–4.0 s for 1–3 calls. Contacts was not enabled for screen controls, so both backends returned not_allowed there. Times include the loop's screen-settling delays.

**Element names, 2026-12-17.** The first build named a row by its first child text and offered at most 24 elements. Laya was trained on other names ([candidates.py](https://github.com/Byun11/laya-android/blob/main/src/candidates.py), vendor code): an element's own text, description or hint, else its descendant texts joined up to 60 characters, with `on` for a checked state and `selected` for selection. DroidRun falls back to the resource id when an element has no text. The phone now does the same: a row keeps its first text as its title for the goal checks and the text prompts, and Laya reads the title with the rest of the child texts ("Battery 100%"). An element with no text is named by its readable resource id ("layers" for `layers_fab`). Laya may see up to 48 elements. It does not repeat an action that changed nothing since the screen last changed, an action it already chose on the same screen, or the tap it made two steps before after another tap.

Richer names made Laya surer of DONE too early, such as 0.88 after opening Display for "turn on Dark theme". A DONE probability now counts only when no offered element is named by the goal, no switch the goal turns on is still off, and a word of the goal is on the screen (a goal in another script than the screen is exempt).

**Measured on the emulator, 2026-12-17, 15 tasks in Settings, Clock, Files, Calendar and Messaging.** Same model and emulator; the night mode was read after each Dark theme task.

| Task | Before | After |
|---|---|---|
| Settings: turn on Dark theme | false done: opened the Dark theme page, night mode stayed off | done, 3 actions, night mode on |
| Settings: включи тёмную тему | no valid decision | done, 3 actions, night mode on |
| Settings: open Battery settings | done | done |
| Settings: open Wi-Fi settings | left the app (Search) | left the app (Internet page) |
| Settings: show the Android version | no valid decision | not done (left the app after 7 actions) |
| Clock: show the Timer tab / start the stopwatch / запусти секундомер | done, done, done | done, done, done |
| Clock: add a new alarm | alternated, failed | no valid decision after 10 actions |
| Files: search for «Download» | done | done |
| Files: open the Downloads folder | alternated, failed | done, 4 actions |
| Calendar: create a new event / switch to month view | action limit, action limit | action limit, action limit |
| Messaging: start a new conversation | app not in front | app not in front |
| Clock: send a message to Bob | not done | not done |

Before: 5 of 15 done and 1 false done. After: 8 of 15 done and no false done. Times stayed 4–11 s per finished task, peak PSS about 600 MB. In month view Laya's DONE stayed at 0.35–0.43, under the threshold, so the task ran to the limit. One intermediate build counted DONE from 0.3; it ended "show the Android version" on the Date & time page at 0.45, so the threshold stayed 0.5. On the simulated screens Laya now passes 10 of 12 (was 9): Dark theme behind a scroll passes; the Russian stopwatch (DONE 0.35) and the 1-minute timer still fail.

**Completion.** Laya rarely ranks DONE first, and its yes/no question answered yes on almost every screen, so it is not used. The DONE probability separates finished from unfinished screens better, but not cleanly. The driver counts a goal done when DONE reaches 0.5, when an element the goal names became selected, when the option Laya chose became selected and DONE is at least 0.05, when the typed search text appears in new results, or, for a place lookup, when the details page shows detail actions and the requested name. The loop's existing guard still rejects a screen that offers the goal's own verb, such as Start. These rules are hypotheses tuned on a few synthetic and emulator screens.

**Not measured.** Pixel 11 Pro latency and memory, Google Maps on a real phone, energy, and tasks outside AndroidControl-like apps.

## Faster loop, Laya install and screens for agents, 2027-01-01

**Verified in unit tests only.** The wait after an action follows accessibility events instead of a fixed 700 ms plus two equal reads 250 ms apart. On a virtual clock, the new wait is 140 ms after a single event, 260 ms without an event and 1200 ms on a screen that never rests. An action without visible effect takes 0.9 s. Argument checks, picture coordinates and size limits of `view_screen` and `act_on_screen` pass unit tests. The gateway passes them through in Miniflare with a simulated phone, including a 700 KB picture, and rejects bad actions and pictures that are not JPEG.

**Measured on a Linux x86-64 container with 4 cores.** A Linux export of the pinned weights has the same size as the macOS one and another hash, and it is byte-identical when repeated on that machine. With the Kotlin code of the app it gives the same tokens as the Python package and 20 of 20 golden decisions, median 286 ms. The simulated screens give 10 of 12 as before; the same two fail (Russian stopwatch, 1-minute timer). Model time was 0.8–1.3 s for tasks with one to three actions. These numbers do not predict a phone.

**Not measured.** Everything on a real phone or emulator: screenshots, the black areas over other windows and password fields, taps and swipes at coordinates, task times, the gain from keeping Laya loaded and the memory it uses meanwhile. No real Claude or ChatGPT connector has called the two screen tools. Which apps expose useful element names, for example Duolingo, is unknown. The 120, 250 and 900 ms values are hypotheses. In debug builds, logcat with the tag BridgeLoop shows the time of every local action.

**Vendor documentation.** Android allows [takeScreenshot](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#takeScreenshot(int,%20java.util.concurrent.Executor,%20android.accessibilityservice.AccessibilityService.TakeScreenshotCallback)) from API 30 and limits how often it can be called. [dispatchGesture](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#dispatchGesture(android.accessibilityservice.GestureDescription,%20android.accessibilityservice.AccessibilityService.GestureResultCallback,%20android.os.Handler)) sends taps and swipes.
