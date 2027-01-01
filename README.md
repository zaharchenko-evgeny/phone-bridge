# Android Phone Bridge

A local Android assistant with optional remote MCP access. The same catalog and executor handle a spoken request, a typed request and an authorized remote call. The original two tools remain available to the simulator. Remote Clock timers and local model delegation require phone-approved OAuth scopes. Optional Accessibility runs on the phone for local and separately authorized remote tasks.

**Start with [the feasibility report](docs/feasibility.md).** The prototype works with the MCP SDK. Voice-mode delivery and the new Android build on a physical Pixel remain unverified.

[Request routes and agent access](docs/routing.md) · [Architecture](docs/architecture.md) · [Protocol](docs/protocol.md) · [Threat model](docs/threat-model.md) · [Releasing](docs/releasing.md)

## Use Phone Bridge 0.9

Install the [debug APK](android/build/outputs/apk/debug/PhoneBridge-debug.apk) on Android 9+ (target API 36). The UI is English. No gateway is needed to run local tasks.

1. Open the app once. On Wi-Fi it installs Laya (358 MB) by itself, the fast local model for screen tasks. An interrupted download goes on later. To start at once, tap **Install Laya now**. To prevent it, turn off **Install by itself on Wi-Fi** in **Agents**. Plain requests such as timers need no model. For free-form requests, Phone Bridge uses a ready Gemini Nano with tool calling, or install Gemma 4 E2B on supported 64-bit phones. Allow 4 GB of free space for the [pinned model](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/tree/ee5aff3ceb300961612fa38b314dd4ff8dfabea0) and runtime cache. Keep the app open during installation.
2. In **Apps**, allow **Clock**. The app checks compatible Clock and Google Maps targets. Other eligible launcher apps can use screen controls once you enable Accessibility. Device status is built in. There are no separate timer permissions to configure.
3. Tap the microphone once and say “Set a timer for five minutes.” The Android speech provider returns text. The first valid final result goes directly to the local model. An approved timer needs no send button. Approved direct actions run without a per-action prompt. Clock accepts 1–60 whole minutes. For unsupported speech providers or manual input use **Type instead**. The system speech language and prompts depend on the Android provider.
4. **Drive mode** is a larger touch layout. Configure and test while parked. No steering wheel integration, continuous listening, Android Auto, or voice confirmation is implemented.
5. The optional **Agents** tab hosts the personal gateway connection. No account is needed for local inference. Android speech providers may process audio online, even with offline recognition requested.

## Personal gateway and permissions

Use one Cloudflare Workers Free account per owner. For phone provisioning use Agents → Set up gateway with your own scoped API token. The phone retains a Keystore-sealed token for updates. On reconnect it can update the Worker when its bundled code changes. The following alternative uses a PC. Use a private terminal, configure a workers.dev subdomain, check the selected Free account and run from the project root.

```sh
npm ci
npx wrangler login
npx wrangler whoami
npm run personal
```

The first run deploys a randomly named Worker and SQLite-backed Durable Object. Keep .private/personal private. It contains an administrative secret and the saved endpoint. Later runs issue a fresh two-minute pairing code on the same deployment. Redeeming a code replaces the phone and resets grants. No billing operations are included. A separate disposable preview can be created with `npm run personal -- temporary`.

1. Open **Agents** and enter the HTTPS address and pairing code. The agent connection continues in a foreground service. Use Disconnect in the notification to turn it off. The device credential and replay protection survive restarts.
2. Tap **Copy MCP link** or **Show QR code**. The stable URL contains no credential. Start OAuth from another device within three minutes. The client must support the [implemented OAuth subset](docs/protocol.md). Verify the callback origin and code. The default grants all currently and subsequently allowed apps. Turn that option off and select only the apps this agent should control. Review the disclosure for delegated text requests. Reconnect older clients to grant new scopes.
3. Revoke a client from its entry. To disable the device and all clients at the gateway use `npm run personal -- revoke`. Forgetting the gateway locally leaves the Worker deployed. Delete unwanted Workers in Cloudflare.

## Personal screen controls

1. While stationary, open **Apps → Optional screen access → Open Android settings**. Enable **Phone Bridge · App controls** and return to Apps. The old Clock-only service does not carry over.
2. Allow an app. If you already allowed its direct actions, use **Also allow screen controls**. Turn the app off to revoke both. This grants broad control inside that app, including actions that can change or send data. Use a test account.
3. Speak or type `In Clock, show the Timer tab`. Use the app's display name. The local model can take up to 12 actions for one goal. For text input, quote the exact words to type.

### Let an agent see an app (optional)

In **Apps**, turn on **Show screen to agents** for single apps. An agent that you connected can then work in them by itself, with its own model: `view_screen` returns the buttons, texts and a screenshot, and `act_on_screen` taps, types, scrolls and swipes, up to 10 actions at once. Phone Bridge needs no model API key for this.

This works for longer tasks over several messages. For example: `Open my food delivery app and find where I can order rolls`, then `Order the second one`. The agent is told to name the dish, the place and the total and to wait for your yes before it orders. That is an instruction to the agent, not a lock on the phone, so keep the payment confirmation of your bank or app on.

Everything such an app shows goes through your gateway to the agent and its provider. Password fields and other apps' windows are black. The switch is off for every app until you turn it on. Screenshots need Android 11 or newer.

Agents connected before this version do not have these two tools. Connect them again once.

## Did the phone receive my request?

Open **Agents → Request history**. Match the request ID with the MCP result. The phone keeps up to 50 entries. The original task and screen contents are excluded. The history is a snapshot. Reopen it to refresh.

- `not_sent` means the gateway did not dispatch the task. If there is no gateway response, check the MCP client's own approval and connection state.
- `launched` records dispatch. Only `goal_achieved: true` reports a verified goal. Model checks can still be wrong.
- `unknown` means delivery or the final outcome is uncertain. Check the phone before issuing another command, especially for messages and calls.

The new fields require an updated gateway. A phone-provisioned gateway can update on reconnect. For a manually managed gateway, update the existing Worker with the same bindings and credentials. Do not pair again merely to test an update.

[Assistant](docs/local.png) · [Dark](docs/dark.png) · [Drive mode](docs/drive.png) · [Apps](docs/apps-personal.png) · [Screen access](docs/screen-personal.png) · [Agents](docs/gateway.png) · [Speech test](test/voice/README.md)

## Local gateway test

Use Node 26 and npm. No credentials or phone are required for these tests.

```sh
npm ci
npm run check
npm test
```

For a manual run, generate two independent tokens once. Keep the existing file if already present.

```sh
test -e .dev.vars || (umask 077; for k in ADMIN MCP; do echo "${k}_TOKEN=$(openssl rand -hex 32)"; done > .dev.vars)
npm run dev
```

In a second terminal run `node --env-file=.dev.vars sim.mjs code`. Transfer only the returned one-use code. In a separate shell with no admin credentials run the following in zsh.

```sh
read -rs 'PAIR_CODE?Pairing code: '
PAIR_CODE="$PAIR_CODE" ALLOW_MAPS=1 npm run sim
unset PAIR_CODE
```

Omit ALLOW_MAPS to exercise denial. Subsequent runs reuse .private/sim.json. Point a Streamable HTTP client at http://127.0.0.1:8787/mcp with only the MCP_TOKEN as its bearer. The [test](test/bridge.test.mjs) shows the SDK setup. Try device_status with {} and navigate with {"lat":48.137,"lon":11.575}. Revoke with `node --env-file=.dev.vars sim.mjs revoke`.

## Legacy simulator deployment and Android build

Use an isolated Workers Free account with SQLite Durable Objects. Use distinct secrets per deployment. From an authenticated Free account run `npx wrangler deploy --secrets-file .dev.vars` with a fresh project-specific name in wrangler.jsonc. For a disposable preview without login use `npx wrangler deploy --temporary --secrets-file .dev.vars`. Keep the claim link private. No paid features are required. Set BRIDGE_URL to the resulting HTTPS origin without a trailing slash in each shell for the code, simulator and revoke commands.

**Only on an empty disposable deployment**, run the destructive integration test below. It pairs a simulator and revokes all current device access.

```sh
DISPOSABLE_BRIDGE="${BRIDGE_URL:?set HTTPS origin}" node --env-file=.dev.vars --test test/*.test.mjs
```

Open android/ in Android Studio or use Gradle 9.9.4 with Android SDK 36, Build Tools and ANDROID_HOME configured. Run `gradle -p android testDebugUnitTest assembleDebug`. Install android/build/outputs/apk/debug/PhoneBridge-debug.apk on a test phone running API 28+. The optional SDK-free check `gradle -p test/kotlin compileKotlin` compiles against Robolectric Android classes.

## Offline Android model comparison

The independent [Bridge Model Lab](model-lab/README.md) compares Gemma 4 E2B IT and FunctionGemma Mobile Actions on the two tool schemas. [Measured Android emulator results](docs/feasibility.md#measured-on-android) and [raw runs](model-lab/results/) are available. The lab has no connection to the gateway. The original Android debug build also now passes with SDK 36.
