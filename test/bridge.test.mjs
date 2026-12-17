import test from "node:test";
import assert from "node:assert/strict";
import { once } from "node:events";
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StreamableHTTPClientTransport } from "@modelcontextprotocol/sdk/client/streamableHttp.js";
import { Miniflare } from "miniflare";
import { build } from "esbuild";
import { execute, post, socket, run } from "../sim.mjs";

test("executor rejects expired, future, repeated and out-of-policy commands", () => {
  const c = {
    id: "a",
    seq: 1,
    expires: 110,
    name: "navigate",
    args: { lat: 1, lon: 2 },
  };
  let disk = { seq: 0 };
  const check = (patch, maps = true) =>
    execute({ ...c, ...patch }, { ...disk }, (s) => (disk = s), maps, 100)
      .status;
  assert.equal(check({ expires: 100 }), "expired");
  assert.equal(check({ expires: 30000 }), "expired");
  assert.equal(check({}), "simulated");
  assert.equal(check({}), "replay");
  assert.equal(check({ seq: 2 }, false), "denied");
  assert.equal(
    check({ seq: 3, args: { ...c.args, package: "other" } }),
    "denied",
  );
});
test(
  "MCP over HTTP and outbound device WebSocket",
  { timeout: 85000 },
  async (t) => {
    let local;
    let url = process.env.DISPOSABLE_BRIDGE;
    let { ADMIN_TOKEN: admin, MCP_TOKEN: mcp } = process.env;
    if (!url) {
      admin = crypto.randomUUID();
      mcp = crypto.randomUUID();
      const built = await build({
        entryPoints: ["gateway.ts"],
        bundle: true,
        external: ["cloudflare:workers"],
        format: "esm",
        write: false,
      });
      const mf = new Miniflare({
        modules: true,
        script: built.outputFiles[0].text,
        compatibilityDate: "2026-06-01",
        durableObjects: { PHONE: { className: "Phone", useSQLite: true } },
        bindings: { ADMIN_TOKEN: admin, MCP_TOKEN: mcp },
      });
      local = mf;
      url = (await mf.ready).origin;
    }
    const endpoint = new URL(url + "/mcp");
    assert.equal((await fetch(endpoint)).status, 401);
    await assert.rejects(post(url, "/admin/pair", mcp), /401/);
    const pair = () => post(url, "/admin/pair", admin);
    const { code } = await pair();
    const { token } = await post(url, "/pair", code);
    t.after(async () => {
      try {
        await post(url, "/admin/revoke", admin);
      } finally {
        await local?.dispose();
      }
    });
    await assert.rejects(post(url, "/pair", code), /401/);
    await assert.rejects(post(url, "/mcp", token), /401/);
    await assert.rejects(once(socket(url, mcp), "open"), /401/);
    const client = new Client({ name: "test", version: "1" });
    await client.connect(
      new StreamableHTTPClientTransport(endpoint, {
        requestInit: { headers: { Authorization: "Bearer " + mcp } },
      }),
    );
    t.after(() => client.close());
    assert.deepEqual(
      (await client.listTools()).tools.map((t) => t.name),
      ["device_status", "navigate"],
    );
    const call = async (name = "device_status", args = {}) =>
      JSON.parse(
        (await client.callTool({ name, arguments: args })).content[0].text,
      );
    assert.equal((await call()).status, "offline");
    await assert.rejects(call("navigate", { lat: 91, lon: 0 }));
    await assert.rejects(
      call("navigate", { lat: 0, lon: 1, package: "other" }),
    );
    await assert.rejects(call("shell"));
    const ac = new AbortController();
    let ready = Promise.withResolvers();
    const task = run(
      { url, token, seq: 0 },
      () => {},
      true,
      ac.signal,
      (ws) => ready.resolve(ws),
    );
    t.after(async () => {
      ac.abort();
      await task;
    });
    const ws = await ready.promise;
    if (!local) await new Promise((resolve) => setTimeout(resolve, 16000));
    const { request_id, task_id, duration_ms, ...body } = await call();
    assert.match(request_id, /^[0-9a-f-]{36}$/);
    assert.equal(task_id, request_id);
    assert.ok(Number.isInteger(duration_ms) && duration_ms >= 0);
    assert.deepEqual(body, {
      platform: "simulator",
      status: "ok",
      maps: true,
      goal_achieved: null,
      delivery: "finished",
      error: null,
    });
    assert.equal(
      (await call("navigate", { lat: 1, lon: 2 })).status,
      "simulated",
    );
    ready = Promise.withResolvers();
    ws.terminate();
    await ready.promise;
    assert.equal((await call()).status, "ok");
    ac.abort();
    await task;
    const raw = socket(url, token);
    raw.on("error", () => {});
    t.after(() => raw.terminate());
    await once(raw, "open");
    const received = once(raw, "message");
    const waiting = call();
    const [msg] = await received;
    const cmd = JSON.parse(msg);
    assert.ok(cmd.seq >= 4);
    raw.send(JSON.stringify({ id: "wrong", status: "denied" }));
    assert.equal((await call()).status, "busy");
    const expired = await waiting;
    assert.equal(expired.status, "expired");
    assert.equal(expired.request_id, cmd.id);
    assert.equal(expired.delivery, "unknown");
    assert.equal(expired.error.code, "timed_out");
    const second = once(raw, "message");
    const pending = call();
    const [next] = await second;
    raw.send(JSON.stringify({ id: cmd.id, status: "denied" }));
    raw.send(
      JSON.stringify({ id: JSON.parse(next).id, status: "unavailable" }),
    );
    assert.equal((await pending).status, "unavailable");
    const replacement = await post(url, "/pair", (await pair()).code);
    await assert.rejects(once(socket(url, token), "open"), /401/);
    const outstanding = await pair();
    await post(url, "/admin/revoke", admin);
    await assert.rejects(post(url, "/pair", outstanding.code), /401/);
    await assert.rejects(once(socket(url, replacement.token), "open"), /401/);
    assert.equal((await call()).status, "offline");
  },
);
