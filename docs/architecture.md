# Architecture

[Request routes and available functions](routing.md)

```text
MCP client ── HTTPS POST /mcp ──▶ Worker ──▶ Phone Durable Object
Operator   ── HTTPS /admin/* ──▶   │               │
Phone      ── HTTPS /pair ─────▶   │               ├─ SQLite-backed storage.kv
Phone      ── outbound WSS ────▶   └──────────────▶├─ accepted socket
                                                   └─ one waiting HTTP call
```

The Worker gates routes by credential and method. The single object named owner serializes pairing, token replacement and sequence assignment using synchronous SQLite-backed storage. No external database, phone listener, VPS, public phone address or LLM API is needed. The MCP adapter translates validated requests into small JSON commands. Both executors speak only the device protocol. The simulator returns synthetic outcomes.

The object uses acceptWebSocket, getWebSockets and webSocketMessage/Close/Error. Idle sockets survive object hibernation. A live HTTP call holds a timer and a resolver for 20, 30, 90 or 120 seconds depending on the tool. Loss of transient state can lose the result. There is no offline queue or automatic command retry. Reconnection restores transport only. Android uses OkHttp ping frames and exponential backoff while the owner's AgentLink service is active. The simulator retries abnormal closures.

The Android catalog pairs supported installed apps with fixed Kotlin adapters. A second path enumerates eligible launcher apps and binds local screen grants to package, signing certificate digest and first install time. The catalog announces tool IDs. Explicit intent discovery also returns the granted apps and their intent descriptions. App approvals are private Android preferences. Per-client OAuth grants limit remote access further. The gateway cannot enable an app. A direct Maps request uses the standing grant. Clock uses ACTION_SET_TIMER with minutes converted to seconds and a fixed, approved package. Intent dispatch alone does not establish that the target app fulfilled the request.

Cloudflare documents [WebSocket Hibernation](https://developers.cloudflare.com/durable-objects/best-practices/websockets/) and [SQLite availability on Free](https://developers.cloudflare.com/durable-objects/platform/pricing/). Requests, active duration and storage consume quotas. No always-on compute or paid upgrade was configured. Sustained capacity has not been measured.

## Input and execution

LocalActivity starts the standard Android recognition UI once per button tap. VoiceRequest accepts a single nonempty final candidate up to 320 characters within 60 seconds. On return the resumed, unlocked activity uses the same submit path as typed input. The system provider controls endpointing, language, microphone access and audio processing. No recorded audio or transcript history is stored by Bridge. Drive mode changes presentation only.

The shared definitions in android/src/main/assets/tools.json supply the model and MCP schemas. The remote adapter restricts direct action requests to a single proposal from the intersection of live app approvals and that client's grant. It rechecks expiry, session and rights before execution. The local model cannot delegate recursively. The internal choose_control tool stays on device.

## Local model selection

The launcher is LocalActivity. Its LocalAgent checks the system ML Kit client for AVAILABLE and FUNCTION_CALLING. It also checks the Fast preview if the default client cannot provide tools. This does not enroll the user in previews. A compatible runtime takes priority over an installed Gemma model. The probe runs again on resume and before a request. Missing support, a failed availability probe, or loss of the runtime before it returns a decision allows local fallback. No refusal, malformed proposal or permission denial is retried through a different model.

Gemma uses a verified LiteRT-LM file in private storage. Installation requires a tap and streams the fixed model over HTTPS. Only a verified file is promoted by rename. Inference uses a fresh conversation, disables automatic tool execution and releases the engine after the request to limit idle memory use. Starting the engine again costs latency.

The two providers produce the same Proposal type. The model gets declarations filtered by the current local grants. The executor checks proposals separately. Each model decision can propose one action. The optional local stopwatch experiment is isolated from MCP. The Android executor and the remote protocol have no model dependency. AgentLink owns the socket independently of the pairing activity. Client-scoped local tasks and scenario steps can request model inference. No AppFunctions publishing or integration with the Gemini assistant is implied.

## Personal screen tasks

A request starting with In or В (Russian for "In") resolves one app label against current local grants, intersected with screen grants for the requesting OAuth client. The phone launches its foreground activity and reads available Accessibility nodes. The local open_stopwatch shortcut uses the same service with an exact label. Screen tasks operate without per-app adapters.

ScreenService builds a temporary menu from up to 240 nodes with about 24 actions. It skips marked passwords and sensitive nodes on supported Android versions. It offers click, forward or backward scroll and text replacement from a requester-supplied literal. An explicit matching label can dispatch directly. Otherwise Nano or Gemma receives menu labels and prior choices and proposes a single numbered item. A changed target node, ambiguous choice, grant loss, lock, expired deadline or observed package mismatch stops the operation. Other menu entries may finish loading without invalidating the selected node.

After an action the phone waits for the accessibility events of the target app: 120 ms of quiet after the last event, 250 ms without any event, and at most 1.2 s for a screen that never rests ([Settle](../android/src/main/java/bridge/phone/Settle.kt)). A screen without any change gets up to 0.9 s before it counts as "no visible change", and an app that shows no controls yet gets up to 3 s. If the screen changes while the model is choosing, the phone does nothing, reads it again and asks again. Laya loads while the target app opens and stays in memory for 3 minutes after the last task, or until Android asks for memory.

An agent can also work in an app itself. `view_screen` and `act_on_screen` go to [ScreenService](../android/src/main/java/bridge/phone/ScreenService.kt) without any local model; [RemoteScreen](../android/src/main/java/bridge/phone/RemoteScreen.kt) holds the argument checks, coordinates and size limits. Each call is a session of its own with the same target, grant, lock and deadline checks. The service keeps the last view in memory for one agent and one app. Element numbers and coordinates refer to that view, and an action stops when the element or the place under the point changed. [Screenshot](../android/src/main/java/bridge/phone/Screenshot.kt) cuts the app's window out of the display, blacks out what does not belong to it and sends a JPEG with a long side of at most 1280 pixels. The gateway passes it on as MCP image content and stores nothing.

The phone runs a plan, action and verification loop for up to 12 actions per screen goal. Scenarios contain at most 12 steps. The phone observes the overall deadline and checks grants again before acting. Remote screen tasks use a 90-second deadline, scenarios share 120 seconds and local screen execution is capped at 180 seconds. Direct intents can run while locked. UI interaction still requires an unlocked phone. With the optional Always on setting, an accessibility overlay keeps the screen on during the agent connection, and a screen task first wakes the screen and dismisses an insecure keyguard (see the threat model).

AgentLink records the incoming UUID and final device outcome in private preferences. TaskReceipt converts the in-memory loop result to a count, safe reason code and verification flag. The gateway correlates one response by socket and UUID. It returns an uncertainty warning if delivery or completion cannot be determined. The device history does not assert that the client received the reply.

The separate Android 14+ diagnostic requests MediaProjection through the system picker, starts a mediaProjection foreground service, creates one virtual display, closes incoming images and tears down the session after ten seconds or system cancellation. No model receives frames. A new session always requires user consent. Accessibility does not need projection for node actions.
