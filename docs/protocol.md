# Spike protocol v1

Use TLS outside loopback. The routes in the table require a bearer header. OAuth discovery, registration, consent and exchange are described below. Only /authorize accepts a query. Cross-origin browser requests are rejected. JSON responses use no-store. Wrong credentials return 401. Only the device initiates WebSocket connections.

| Method and path | Credential | Result |
|---|---|---|
| POST /admin/pair | ADMIN_TOKEN | New code and expires in epoch milliseconds. Supersedes any unconsumed code for 120 seconds. |
| POST /pair | code | Consume once and return token. Replace prior device and close existing socket. |
| POST /admin/revoke | ADMIN_TOKEN | Remove device and outstanding code and close socket. |
| GET /device with WebSocket upgrade | token | Accept latest socket. Close previous socket with 1000. |
| POST /mcp | OAuth access token or legacy simulator MCP_TOKEN | JSON-RPC 2.0 over stateless Streamable HTTP. |

The admin and MCP tokens are separate random 32-byte hex strings. Each code and device token concatenates two random UUIDs. The object stores their SHA-256 digests.

## MCP subset

Use application/json with Content-Length up to 8192 bytes and Accept covering application/json and text/event-stream. Single JSON responses only. GET returns 405 after authentication. Supports initialize (2025-11-25, 2025-06-18, 2025-03-26), notifications/initialized (202), ping, tools/list and tools/call. No MCP sessions, streaming, progress or cancellation semantics. See [transport specification](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports).

device_status takes an empty object. navigate requires only numeric lat in [-90,90] and lon in [-180,180]. Invalid tools and argument shapes yield -32602. Example device frames follow.

```json
{"agent":"8b7bdaee-3a5a-45ba-a374-cd638d213f01","id":"7bd7cd98-0b58-462b-ae8a-eaba1a613d6b","seq":42,"expires":1800000000000,"name":"navigate","args":{"lat":48.137,"lon":11.575}}
```
```json
{"id":"7bd7cd98-0b58-462b-ae8a-eaba1a613d6b","status":"launched"}
```

The gateway generates a new UUID and increasing sequence per delivery. Expiry is server time plus 20 seconds for direct actions, 30 for view_screen and act_on_screen, 90 for local_task and 120 for run_scenario. Executors reject expired deadlines or deadlines over 5 seconds beyond the tool window, reject seq at or below the high-water mark, then consume seq before acting. Reconnect keeps that mark. New pairing starts a fresh device session. Clocks must agree.

Only the pending socket and command ID can complete a call. The gateway accepts replies up to 16,384 characters, or 1,000,000 for a pending view_screen or act_on_screen. Status success includes status=ok, platform=android or simulator and boolean maps. Navigation returns launched or simulated. Errors include denied, unavailable, replay, expired, disconnected, offline and busy. The MCP response carries JSON in content[0].text and an isError boolean. A timeout or disconnect can leave the actual outcome unknown.

## Personal gateway OAuth subset

Follow [MCP authorization](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization). A 401 points to /.well-known/oauth-protected-resource/mcp. Fetch /.well-known/oauth-authorization-server and POST /register with redirect_uris, optional client_name and token_endpoint_auth_method set to none. Public clients only. Exact HTTPS or loopback redirect match. Up to 64 recently registered clients and 20 active grants. No client metadata documents.

1. An authenticated device sends type=invite. After invited it can display or copy the stable /mcp URL. The invitation expires after 180 seconds or one request.
2. GET /authorize uses response_type=code, client_id, redirect_uri, code_challenge_method=S256, code_challenge, state and resource equal to the full /mcp URL. Scope requires device_status and optionally navigate. Omitting scope requests both.
3. The web page polls POST /decision with a private ticket. The phone receives type=consent, id, name, origin, digits, navigate and expires. It replies with type=answer, id, allow, navigate and days (1 or 30). Pending consent lasts 120 seconds. Approval returns a redirect containing a single-use 60-second code and state. Denial returns access_denied.
4. POST /token is form encoded. Supply grant_type=authorization_code, code, client_id, code_verifier, redirect_uri and resource. Refresh with grant_type=refresh_token, refresh_token, client_id and resource. Access tokens last up to an hour. Refresh rotates both tokens. Only digests persist for access and refresh. Re-pairing resets all grants.
5. The phone sends type=list or type=revoke with the target id for revocation. An agents frame contains id, name, origin, expires and navigate for each grant. tools/list and tools/call enforce scopes independently. The gateway adds agent to device requests. Android checks its own grant and expiry. Static simulator requests omit agent and are rejected by Android.

With DEVICE_HASH configured the device authenticates against that SHA-256 digest directly. Admin, pairing and static MCP credentials are disabled. The personal CLI uses one-time pairing instead.

## 0.5 catalog extension

The original static simulator pair remains device_status and navigate. OAuth also supports set_timer with exactly one integer minutes from 1 to 60 and local_task with one nonempty text string of at most 320 characters. The Android device advertises available keys using a catalog frame on connect and after the availability check. The object attaches this list to the WebSocket for hibernation. A phone-approved extra array limits additional scopes. The local-only open_stopwatch action is excluded. No caller-supplied packages, arbitrary intents or screen data are accepted.

Refresh tools/list after returning to Agents or changing app permissions. The phone repeats authorization for every call and filters delegated model tools by agent. Legacy direct tools expire after 20 seconds. An accepted launch returns launched, not a guarantee of application state. With no live device the original two tools may be listed from existing grants and execution reports offline. Consent and pairing require an active phone connection.

## Task results in 0.9

The gateway returns the same JSON in structuredContent and content[0].text. It generates a UUID request_id and reuses it as task_id when dispatching. Pre-dispatch rejections have a null task_id. Invalid tool calls and authorization errors may return JSON-RPC error.data. IDs correlate a single synchronous attempt. They do not authorize a retry or provide a polling endpoint.

The envelope contains status, delivery, duration_ms, goal_achieved and error. The delivery values are not_sent, finished and unknown. A timeout, disconnect or invalid final reply can leave the outcome unknown. A client approval before the request reaches the gateway is outside this protocol. Never automatically repeat an uncertain action.

For local_task the gateway asks for result_version 1. The updated phone returns a result with duration_ms, steps, a fixed reason code and nullable goal_achieved. A verified model decision can yield completed. An intent launch yields launched with unknown goal achievement. The gateway still accepts older replies. Without the version field Android uses legacy statuses and omits the detailed result.

## Typed intents and scenarios

With a per-client intent grant the phone also advertises three tools. `list_intents` takes an optional `app` (label or package). It returns standard intent ids `<package>/<kind>` with a JSON schema for each kind. Without `app` it also gives the number of screens per app. With `app` it lists up to 80 screens as `<package>/open_screen:<activity>` with their titles and no arguments. Every enabled app also has `<package>/intent`, which takes any of `target` (activity, service or broadcast; default activity), `action`, `data`, `type`, `categories`, `component` (a class of that app), `extras`, `extra_types` and `flags` (Intent flag names or numbers). With `app` the result also has `filters`: per package, the exported components that declare intent filters, with their actions, categories and data patterns read from the app's manifest. `call_intent` takes `intent` and optional `args`, at most 2000 characters in total. `run_scenario` takes one `scenario` string of JSON or YAML, at most 8000 characters. Example:

```yaml
name: tea
steps:
  - tool: call_intent
    args: {intent: com.android.deskclock/set_timer, args: {minutes: 2, label: tea}}
  - tool: screen_task
    args: {app: Clock, goal: start the stopwatch}
    on_error: continue
  - tool: device_status
```

Navigation by address in Maps, which no standard kind covers:

```yaml
  - tool: call_intent
    args: {intent: com.google.android.apps.maps/intent, args: {action: android.intent.action.VIEW, data: "google.navigation:q=Berlin Hbf"}}
```

Scenario tools: device_status, list_intents, call_intent, screen_task, local_task and wait. The phone replies `{status, result}`. Statuses: ok, launched, completed, completed_with_errors, failed, invalid and error. An error result has `code`, `message` and, for checks, `path`. Each step reports `status` (ok, error, skipped), `result` or `error`, and `ms`. The gateway gives run_scenario 120 s. Each step adds outcome, duration_ms and nullable goal_achieved. Screen and delegated task rows expose only safe diagnostic fields. A completed scenario may have a null goal_achieved when even one launch lacks verification. A partial failure keeps completed_with_errors inside the report and returns failed at the outer level.

## Screens for agents

For an agent with `act_on_screen`, `initialize` also returns `instructions`: work step by step, report choices, and get a clear yes before an order, a payment, a message or a deletion. This is guidance for the model. The phone does not enforce it.

The phone advertises `view_screen` and `act_on_screen` when at least one app has screen controls. Each call also needs the app's own **Show screen to agents** switch, and otherwise returns the code `not_allowed`.

`view_screen` takes optional `app` (name or package) and `screenshot` (default true). Without `app` it returns `{apps: [...]}`. `act_on_screen` takes `app`, `view` (the ID of the agent's latest view of that app), 1 to 10 `actions` and `screenshot` (default false):

```json
{"app":"Clock","view":"1f0c2a9b","actions":[{"action":"tap","element":3},{"action":"type","element":5,"text":"Tea","submit":true},{"action":"tap","x":288,"y":1100},{"action":"swipe","x":288,"y":1000,"to_x":288,"to_y":300}],"screenshot":true}
```

Other actions: `scroll` with `direction` (down or up) and optional `element`, `back`, and `wait` with `seconds` (1 to 5). Both tools return the new view:

```json
{"app":"Clock","view":"77aa01ce","size":[576,1280],"elements":[{"n":1,"name":"Timer","kind":"TextView","can":["tap"],"on":true,"at":[360,1210]}],"text":["00:00"],"done":4}
```

`at` and all coordinates are pixels of the picture, also when no picture was asked for. `shortened` marks a view that left out long parts. After `scroll` or `swipe`, `passed` lists the names and texts that went by and are on neither the first nor the last screen, up to 6000 characters. So several scrolls in one call are enough to read a long list. Actions stop at the first one that does not fit the screen. Then the status is `error`, `done` counts the actions that ran, and `stopped` has the 1-based `action`, a `code` and a `message`. Codes: stale_view, no_such_element, not_supported, changed, outside, unclear, covered, protected, nothing_scrolls, not_submitted, rejected and left_app.

On the device socket the reply is `{id, status, result, image}`. `image` is a Base64 JPEG. The gateway forwards it as MCP image content, keeps it out of structuredContent and rejects anything that is not a JPEG.
