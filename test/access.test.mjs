import test from "node:test";
import assert from "node:assert/strict";
import { once } from "node:events";
import { createHash, randomBytes } from "node:crypto";
import { Miniflare } from "miniflare";
import { build } from "esbuild";
import { socket } from "../sim.mjs";

test(
  "personal gateway: OAuth approval, scopes, rotation and revocation",
  { timeout: 30000 },
  async (t) => {
    const token = randomBytes(32).toString("hex");
    const mf = new Miniflare({
      modules: true,
      script: (
        await build({
          entryPoints: ["gateway.ts"],
          bundle: true,
          external: ["cloudflare:workers"],
          format: "esm",
          write: false,
        })
      ).outputFiles[0].text,
      compatibilityDate: "2026-06-01",
      durableObjects: { PHONE: { className: "Phone", useSQLite: true } },
      bindings: {
        DEVICE_HASH: createHash("sha256").update(token).digest("hex"),
      },
    });
    t.after(() => mf.dispose());
    const url = (await mf.ready).origin;
    const resource = url + "/mcp";
    const send = (path, body, access) =>
      fetch(url + path, {
        method: "POST",
        headers: {
          "Content-Type":
            body instanceof URLSearchParams
              ? "application/x-www-form-urlencoded"
              : "application/json",
          ...(access ? { authorization: "Bearer " + access } : {}),
        },
        body: body instanceof URLSearchParams ? body : JSON.stringify(body),
      });
    const rpc = (access, method = "tools/list", params) =>
      send("/mcp", { jsonrpc: "2.0", id: 12, method, params }, access);
    assert.match(
      (await rpc()).headers.get("www-authenticate"),
      /resource_metadata/,
    );
    assert.equal(
      (
        await (
          await fetch(url + "/.well-known/oauth-protected-resource/mcp")
        ).json()
      ).resource,
      resource,
    );
    assert.equal(
      (
        await (
          await fetch(url + "/.well-known/oauth-authorization-server")
        ).json()
      ).registration_endpoint,
      url + "/register",
    );
    assert.equal((await send("/admin/pair", {}, token)).status, 401);
    assert.equal((await rpc(token)).status, 401);
    assert.equal(
      (await send("/register", { redirect_uris: ["http://example.org/cb"] }))
        .status,
      400,
    );
    const redirect_uri = "https://client.example/callback";
    const { client_id } = await (
      await send("/register", {
        client_name: "Test Client",
        redirect_uris: [redirect_uri],
      })
    ).json();
    const ws = socket(url, token);
    t.after(() => ws.terminate());
    await once(ws, "open");
    async function next() {
      return JSON.parse((await once(ws, "message"))[0]);
    }
    const control = (type, props = {}) =>
      ws.send(JSON.stringify({ type, ...props }));
    const code_verifier = randomBytes(32).toString("base64url");
    const query = {
      response_type: "code",
      client_id,
      redirect_uri,
      resource,
      state: "state",
      code_challenge: createHash("sha256")
        .update(code_verifier)
        .digest("base64url"),
      code_challenge_method: "S256",
    };
    const authorize = (extra = {}) =>
      fetch(url + "/authorize?" + new URLSearchParams({ ...query, ...extra }));
    assert.equal((await authorize()).status, 403);
    assert.equal(
      (await authorize({ redirect_uri: "https://bad.example" })).status,
      400,
    );
    assert.equal((await authorize({ resource: url })).status, 400);
    assert.equal(
      (await authorize({ code_challenge_method: "plain" })).status,
      400,
    );
    async function request(allow, navigate, extra = [], scope) {
      let p = next();
      control("invite");
      assert.equal((await p).type, "invited");
      p = next();
      const html = await (await authorize(scope ? { scope } : {})).text();
      const req = await p;
      assert.equal(req.type, "consent");
      assert.ok(html.includes(req.digits));
      const ticket = /ticket:'([^']+)'/.exec(html)[1];
      const check = () => send("/decision", { ticket });
      assert.deepEqual(await (await check()).json(), { wait: true });
      control("answer", { id: req.id, allow, navigate, extra });
      let callback;
      for (let i = 0; i < 10 && !callback; i++)
        callback = (await (await check()).json()).redirect;
      const dest = new URL(callback);
      assert.equal(dest.searchParams.get("state"), "state");
      assert.equal(dest.origin, "https://client.example");
      assert.equal((await check()).status, 400);
      if (!allow)
        return assert.equal(dest.searchParams.get("error"), "access_denied");
      const data = {
        grant_type: "authorization_code",
        code: dest.searchParams.get("code"),
        client_id,
        redirect_uri,
        resource,
        code_verifier,
      };
      const exchange = (extra = {}) =>
        send("/token", new URLSearchParams({ ...data, ...extra }));
      assert.equal(
        (await exchange({ code_verifier: "z".repeat(43) })).status,
        400,
      );
      assert.equal(
        (await exchange({ resource: "https://other.invalid" })).status,
        400,
      );
      p = next();
      const tokens = await (await exchange()).json();
      assert.ok(tokens.access_token);
      assert.equal((await p).agents[0].id, req.id);
      assert.equal((await exchange()).status, 400);
      return { ...tokens, id: req.id };
    }
    await request(false, false);
    const read = await request(true, false);
    const tools = async (key) =>
      (await (await rpc(key)).json()).result.tools.map((t) => t.name);
    assert.deepEqual(await tools(read.access_token), ["device_status"]);
    assert.ok(
      (
        await (
          await rpc(read.access_token, "tools/call", {
            name: "navigate",
            arguments: { lat: 1, lon: 2 },
          })
        ).json()
      ).error,
    );
    const write = await request(true, true);
    assert.deepEqual(await tools(write.access_token), [
      "device_status",
      "navigate",
    ]);
    const refresh = () =>
      send(
        "/token",
        new URLSearchParams({
          client_id,
          grant_type: "refresh_token",
          resource,
          refresh_token: read.refresh_token,
        }),
      );
    let p = next();
    const rotated = await (await refresh()).json();
    assert.equal((await p).agents.length, 2);
    assert.equal((await refresh()).status, 400);
    assert.equal((await rpc(read.access_token)).status, 401);
    p = next();
    const result = rpc(rotated.access_token, "tools/call", {
      name: "device_status",
      arguments: {},
    });
    const cmd = await p;
    assert.equal(cmd.agent, read.id);
    ws.send(
      JSON.stringify({
        id: cmd.id,
        status: "ok",
        platform: "android",
        maps: false,
      }),
    );
    assert.equal((await (await result).json()).result.isError, false);
    p = next();
    control("revoke", { id: read.id });
    assert.equal((await p).agents.length, 1);
    assert.equal((await rpc(rotated.access_token)).status, 401);
    assert.deepEqual(await tools(write.access_token), [
      "device_status",
      "navigate",
    ]);
    const supported = ["device_status", "set_timer", "local_task"];
    control("catalog", { tools: [...supported, "shell"] });
    const timer = await request(true, true, [
      "set_timer",
      "local_task",
      "shell",
      "open_stopwatch",
    ]);
    assert.deepEqual(await tools(timer.access_token), supported);
    const limited = await request(
      true,
      true,
      ["set_timer", "local_task"],
      "device_status local_task",
    );
    assert.deepEqual(await tools(limited.access_token), [
      "device_status",
      "local_task",
    ]);
    const call = (token, name, args) =>
      rpc(token, "tools/call", { name, arguments: args });
    const bodyOf = async (response) => {
      const { result } = await (await response).json();
      const body = JSON.parse(result.content[0].text);
      assert.deepEqual(result.structuredContent, body);
      return { result, body };
    };
    for (const [key, name, args] of [
      [limited.access_token, "set_timer", { minutes: 5 }],
      [write.access_token, "local_task", { text: "start a timer" }],
      [timer.access_token, "local_task", { text: " " }],
      [timer.access_token, "local_task", { text: "x".repeat(321) }],
      [timer.access_token, "local_task", { text: "x", tools: ["shell"] }],
      [timer.access_token, "set_timer", { minutes: 5, package: "other" }],
      ...[0, 61, 1.5, "5"].map((minutes) => [
        timer.access_token,
        "set_timer",
        { minutes },
      ]),
      [timer.access_token, "open_stopwatch", {}],
    ]) {
      const { error } = await (await call(key, name, args)).json();
      assert.equal(error.code, -32602);
      assert.match(error.data.request_id, /^[0-9a-f-]{36}$/);
      assert.equal(error.data.task_id, null);
      assert.equal(error.data.delivery, "not_sent");
      assert.ok(["invalid", "denied"].includes(error.data.error.code));
    }
    for (const [name, args] of [
      ["set_timer", { minutes: 5 }],
      ["local_task", { text: "Таймер на пять минут" }],
    ]) {
      const pending = next();
      const response = call(timer.access_token, name, args);
      const frame = await pending;
      assert.equal(frame.agent, timer.id);
      assert.equal(frame.name, name);
      assert.deepEqual(frame.args, args);
      ws.send(JSON.stringify({ id: frame.id, status: "launched" }));
      const out = await bodyOf(response);
      assert.equal(out.result.isError, false);
      assert.equal(out.body.request_id, frame.id);
      assert.equal(out.body.task_id, frame.id);
      assert.equal(out.body.status, "launched");
      assert.equal(out.body.goal_achieved, null);
      assert.equal(out.body.delivery, "finished");
    }
    for (const [status, deviceResult, expectedResult, expectedStatus] of [
      [
        "completed",
        {
          goal_achieved: true,
          steps: 2,
          duration_ms: 17,
          reason: "verified",
          screen: "sensitive label",
          text: "private input",
        },
        { goal_achieved: true, steps: 2, duration_ms: 17, reason: "verified" },
      ],
      [
        "failed",
        {
          goal_achieved: false,
          steps: 1,
          duration_ms: 100,
          reason: "completion_not_confirmed",
        },
        {
          goal_achieved: false,
          steps: 1,
          duration_ms: 100,
          reason: "completion_not_confirmed",
        },
      ],
      [
        "timed_out",
        {
          goal_achieved: true,
          steps: -1,
          reason: "sensitive_label",
        },
        { goal_achieved: null },
      ],
      ["cancelled", undefined, { goal_achieved: null }],
      [
        "ok",
        { goal_achieved: null, reason: "status_read" },
        { goal_achieved: null, reason: "status_read" },
      ],
      ["completed", { goal_achieved: null }, undefined, "bad_device_result"],
    ]) {
      const pending = next();
      const response = call(timer.access_token, "local_task", {
        text: "In Clock, open Timer",
      });
      const frame = await pending;
      assert.equal(frame.result_version, 1);
      ws.send(
        JSON.stringify({
          id: frame.id,
          status,
          result: deviceResult,
          ...(status === "ok" ? { platform: "android", maps: false } : {}),
        }),
      );
      const { body, result } = await bodyOf(response);
      assert.equal(body.request_id, frame.id);
      assert.equal(body.task_id, frame.id);
      assert.equal(body.status, expectedStatus ?? status);
      assert.equal(body.delivery, expectedStatus ? "unknown" : "finished");
      assert.equal(body.goal_achieved, expectedResult?.goal_achieved ?? null);
      assert.equal(
        result.isError,
        !!expectedStatus || !["completed", "ok"].includes(status),
      );
      assert.deepEqual(body.result, expectedResult);
      assert.ok(Number.isInteger(body.duration_ms) && body.duration_ms >= 0);
      if (status === "ok") {
        assert.equal(body.platform, "android");
        assert.equal(body.maps, false);
      }
    }
    // Typed intents and scenarios: strict arguments, a separate grant, structured results.
    const structured = ["list_intents", "call_intent", "run_scenario"];
    control("catalog", { tools: [...supported, ...structured] });
    assert.deepEqual(await tools(timer.access_token), supported);
    const flows = await request(true, true, structured);
    assert.deepEqual(await tools(flows.access_token), [
      "device_status",
      ...structured,
    ]);
    for (const [key, name, args] of [
      [timer.access_token, "run_scenario", { scenario: "steps: []" }],
      [flows.access_token, "list_intents", { app: "x".repeat(65) }],
      [flows.access_token, "list_intents", { package: "com.x" }],
      [flows.access_token, "call_intent", {}],
      [flows.access_token, "call_intent", { intent: "a/b", args: [1] }],
      [flows.access_token, "call_intent", { intent: "a/b", extra: 1 }],
      [
        flows.access_token,
        "call_intent",
        { intent: "a/b", args: { q: "x".repeat(2000) } },
      ],
      [flows.access_token, "run_scenario", { scenario: " " }],
      [flows.access_token, "run_scenario", { scenario: "x".repeat(8001) }],
      [flows.access_token, "run_scenario", { scenario: "a", shell: "ls" }],
    ])
      assert.ok((await (await call(key, name, args)).json()).error);
    for (const [name, args, status, body, isError] of [
      [
        "list_intents",
        {},
        "ok",
        { intents: [{ id: "com.c/set_timer" }] },
        false,
      ],
      [
        "call_intent",
        { intent: "com.c/set_timer", args: { minutes: 2 } },
        "launched",
        { status: "launched", app: "com.c" },
        false,
      ],
      // Any intent of an enabled app reaches the phone unchanged; the phone pins it to the package.
      [
        "call_intent",
        {
          intent: "com.google.android.apps.maps/intent",
          args: {
            action: "android.intent.action.VIEW",
            data: "google.navigation:q=Berlin",
            extras: { a: 1, b: ["x"] },
            flags: ["FLAG_ACTIVITY_CLEAR_TOP"],
          },
        },
        "launched",
        { status: "launched", app: "Maps", target: "activity" },
        false,
      ],
      [
        "call_intent",
        { intent: "com.c/shell" },
        "error",
        { code: "not_found", message: "no such intent" },
        true,
      ],
      [
        "run_scenario",
        { scenario: "steps:\n  - tool: device_status" },
        "completed",
        { status: "completed", steps: [{ status: "ok" }] },
        false,
      ],
      [
        "run_scenario",
        { scenario: "steps: 1" },
        "invalid",
        { problems: [{ code: "bad_steps", path: "steps" }] },
        true,
      ],
    ]) {
      const pending = next();
      const response = call(flows.access_token, name, args);
      const frame = await pending;
      assert.equal(frame.agent, flows.id);
      assert.equal(frame.name, name);
      assert.deepEqual(frame.args, args);
      if (name === "run_scenario")
        assert.ok(frame.expires - Date.now() > 60000);
      ws.send(JSON.stringify({ id: frame.id, status, result: body }));
      const out = await bodyOf(response);
      assert.equal(out.result.isError, isError);
      assert.equal(out.body.status, status);
      assert.equal(out.body.request_id, frame.id);
      assert.deepEqual(out.body.result, body);
    }
    // Screens: only after the phone approved the scope, strict actions, and a picture only as a JPEG.
    const seeing = ["view_screen", "act_on_screen"];
    control("catalog", { tools: [...supported, ...structured, ...seeing] });
    assert.ok(!(await tools(flows.access_token)).includes("view_screen"));
    const viewer = await request(true, false, seeing);
    assert.deepEqual(await tools(viewer.access_token), [
      "device_status",
      ...seeing,
    ]);
    const hello = async (key) =>
      (
        await (
          await rpc(key, "initialize", { protocolVersion: "2025-11-25" })
        ).json()
      ).result;
    assert.match((await hello(viewer.access_token)).instructions, /clear yes/);
    assert.equal((await hello(flows.access_token)).instructions, undefined);
    const act = (...actions) => ({ app: "Chat", view: "ab12", actions });
    const back = { action: "back" };
    for (const [key, name, args] of [
      [flows.access_token, "view_screen", { app: "Chat" }],
      [flows.access_token, "act_on_screen", act(back)],
      [viewer.access_token, "view_screen", { app: " " }],
      [viewer.access_token, "view_screen", { app: "Chat", package: "x" }],
      [viewer.access_token, "view_screen", { screenshot: "yes" }],
      [viewer.access_token, "act_on_screen", { app: "Chat", actions: [back] }],
      [viewer.access_token, "act_on_screen", act()],
      [viewer.access_token, "act_on_screen", act(...Array(11).fill(back))],
      ...[
        { action: "shell" },
        { action: "back", component: "x" },
        { action: "tap" },
        { action: "tap", element: 0 },
        { action: "tap", element: 1, x: 1, y: 1 },
        { action: "tap", x: -1, y: 1 },
        { action: "type", element: 1 },
        { action: "type", element: 1, text: "x".repeat(1001) },
        { action: "scroll", direction: "left" },
        { action: "swipe", x: 1, y: 1, to_x: 1 },
        { action: "wait", seconds: 6 },
      ].map((bad) => [viewer.access_token, "act_on_screen", act(back, bad)]),
    ])
      assert.ok(
        (await (await call(key, name, args)).json()).error,
        JSON.stringify(args),
      );
    const jpeg = "/9j/" + "A".repeat(700000);
    const steps = act(
      { action: "tap", element: 3 },
      { action: "tap", x: 10, y: 20 },
      { action: "type", element: 1, text: "Привет", submit: true },
      { action: "scroll", direction: "down" },
      { action: "swipe", x: 1, y: 2, to_x: 3, to_y: 4 },
      back,
      { action: "wait", seconds: 2 },
    );
    const view = { app: "Chat", view: "cd34", elements: [], text: ["Hi"] };
    for (const [name, args, answer, status, pictures] of [
      [
        "view_screen",
        {},
        { status: "ok", result: { apps: ["Chat"] } },
        "ok",
        0,
      ],
      [
        "view_screen",
        { app: "Chat" },
        { status: "ok", result: view, image: jpeg },
        "ok",
        1,
      ],
      ["act_on_screen", steps, { status: "ok", result: view }, "ok", 0],
      [
        "act_on_screen",
        steps,
        { status: "error", result: { ...view, done: 1 }, image: jpeg },
        "error",
        1,
      ],
      [
        "view_screen",
        { app: "Chat" },
        { status: "ok", result: view, image: "<svg/>" },
        "bad_device_result",
        0,
      ],
      ["act_on_screen", steps, { status: "denied" }, "denied", 0],
    ]) {
      const pending = next();
      const response = call(viewer.access_token, name, args);
      const frame = await pending;
      assert.equal(frame.agent, viewer.id);
      assert.deepEqual(frame.args, args);
      ws.send(JSON.stringify({ id: frame.id, ...answer }));
      const { body, result } = await bodyOf(response);
      assert.equal(body.status, status);
      assert.equal(result.isError, status !== "ok");
      const images = result.content.filter((c) => c.type === "image");
      assert.equal(images.length, pictures);
      if (pictures) {
        assert.equal(images[0].data, jpeg);
        assert.equal(images[0].mimeType, "image/jpeg");
      }
      // The picture is never repeated in the JSON part.
      assert.ok(JSON.stringify(body).length < 2000);
      if (["ok", "error"].includes(status))
        assert.deepEqual(body.result, answer.result);
    }
    // Older Android builds included screen control labels in scenario reports.
    {
      const pending = next();
      const response = call(flows.access_token, "run_scenario", {
        scenario:
          "steps:\n  - tool: screen_task\n    args: {app: Clock, goal: Open Timer}",
      });
      const frame = await pending;
      ws.send(
        JSON.stringify({
          id: frame.id,
          status: "completed",
          result: {
            steps: [
              {
                id: "one",
                tool: "screen_task",
                status: "ok",
                outcome: "completed",
                goal_achieved: true,
                duration_ms: 10,
                result: {
                  status: "done_verified",
                  steps: 1,
                  goal_achieved: true,
                  reason: "verified",
                  actions: ["TAP private label", "TYPE private text"],
                  goal: "private goal",
                },
              },
            ],
          },
        }),
      );
      const { body } = await bodyOf(response);
      assert.deepEqual(body.result.steps[0], {
        id: "one",
        tool: "screen_task",
        status: "ok",
        outcome: "completed",
        goal_achieved: true,
        duration_ms: 10,
        result: {
          status: "done_verified",
          steps: 1,
          goal_achieved: true,
          reason: "verified",
        },
      });
    }
    // A structured tool without a result record is not passed through.
    {
      const pending = next();
      const response = call(flows.access_token, "list_intents", {});
      const frame = await pending;
      ws.send(JSON.stringify({ id: frame.id, status: "ok", result: "text" }));
      const out = call(flows.access_token, "list_intents", {});
      assert.equal(
        JSON.parse((await (await out).json()).result.content[0].text).status,
        "busy",
      );
      ws.send(JSON.stringify({ id: frame.id, status: "denied" }));
      assert.equal(
        JSON.parse((await (await response).json()).result.content[0].text)
          .status,
        "denied",
      );
    }
    control("catalog", { tools: ["device_status"] });
    p = next();
    control("list");
    await p;
    assert.deepEqual(await tools(timer.access_token), ["device_status"]);
    assert.equal(
      JSON.parse(
        (
          await (
            await call(timer.access_token, "set_timer", { minutes: 5 })
          ).json()
        ).result.content[0].text,
      ).status,
      "unavailable",
    );
    p = next();
    const waiting = call(timer.access_token, "device_status", {});
    const frame = await p;
    ws.close();
    const { body } = await bodyOf(waiting);
    assert.equal(body.request_id, frame.id);
    assert.equal(body.status, "disconnected");
    assert.equal(body.delivery, "unknown");
    assert.match(body.error.message, /may have taken effect/);
  },
);
