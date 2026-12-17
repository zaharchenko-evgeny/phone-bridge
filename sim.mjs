import WebSocket from "ws";
import { readFileSync, writeFileSync, mkdirSync, renameSync } from "node:fs";
import { setTimeout as delay } from "node:timers/promises";
export function execute(c, state, save, maps = false, now = Date.now()) {
  const answer = (status) => ({ id: c.id, status });
  if (
    !Number.isSafeInteger(c.expires) ||
    c.expires <= now ||
    c.expires > now + 25000
  )
    return answer("expired");
  if (!Number.isSafeInteger(c.seq) || c.seq <= state.seq)
    return answer("replay");
  state.seq = c.seq;
  save(state);
  const a = c.args;
  if (!a || typeof a !== "object" || Array.isArray(a)) return answer("denied");
  if (c.name === "device_status" && !Object.keys(a).length)
    return { ...answer("ok"), platform: "simulator", maps };
  if (
    maps &&
    c.name === "navigate" &&
    Object.keys(a).length === 2 &&
    Number.isFinite(a.lat) &&
    Math.abs(a.lat) <= 90 &&
    Number.isFinite(a.lon) &&
    Math.abs(a.lon) <= 180
  )
    return answer("simulated");
  return answer("denied");
}
export function socket(url, token) {
  return new WebSocket(url.replace(/^http/, "ws") + "/device", {
    headers: { authorization: "Bearer " + token },
    maxPayload: 4096,
    handshakeTimeout: 10000,
  });
}
export async function post(url, path, token) {
  const r = await fetch(url + path, {
    method: "POST",
    headers: { authorization: "Bearer " + token },
    redirect: "error",
  });
  if (!r.ok) throw Error(path + " HTTP " + r.status);
  return r.json();
}
export async function run(state, save, maps, signal, onOpen = () => {}) {
  let retry = 500;
  while (!signal.aborted) {
    const ws = socket(state.url, state.token);
    const stop = () => ws.terminate();
    signal.addEventListener("abort", stop);
    let revoked = false;
    ws.on("error", (e) => {
      revoked = e.message.includes("401");
    });
    ws.on("open", () => {
      retry = 500;
      onOpen(ws);
    });
    ws.on("message", (raw) =>
      ws.send(
        JSON.stringify(execute(JSON.parse(raw.toString()), state, save, maps)),
      ),
    );
    const code = await new Promise((resolve) => ws.once("close", resolve));
    signal.removeEventListener("abort", stop);
    if (signal.aborted || revoked || code === 1000) return;
    await delay(retry);
    retry = Math.min(15000, retry * 2);
  }
}
if (import.meta.main) {
  const url = process.env.BRIDGE_URL ?? "http://127.0.0.1:8787";
  if (
    !/^https:\/\/[a-zA-Z0-9.-]+$/.test(url) &&
    !/^http:\/\/127\.0\.0\.1:\d+$/.test(url)
  )
    throw Error("Use an HTTPS origin or loopback");
  mkdirSync(".private", { recursive: true, mode: 0o700 });
  const file = ".private/sim.json";
  function save(s) {
    writeFileSync(file + ".tmp", JSON.stringify(s), { mode: 0o600 });
    renameSync(file + ".tmp", file);
  }
  if (process.argv[2] === "code" || process.argv[2] === "revoke") {
    if (!process.env.ADMIN_TOKEN) throw Error("Missing admin token");
    console.log(
      await post(
        url,
        process.argv[2] === "code" ? "/admin/pair" : "/admin/revoke",
        process.env.ADMIN_TOKEN,
      ),
    );
  } else {
    if (process.env.PAIR_CODE)
      save({
        url,
        seq: 0,
        ...(await post(url, "/pair", process.env.PAIR_CODE)),
      });
    const state = JSON.parse(readFileSync(file));
    if (state.url !== url) throw Error("Wrong origin");
    await run(
      state,
      save,
      process.env.ALLOW_MAPS === "1",
      new AbortController().signal,
      () => console.log("Simulator connected"),
    );
  }
}
