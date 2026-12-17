import { randomBytes } from "node:crypto";
import { mkdirSync, existsSync, readFileSync, writeFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { setTimeout as delay } from "node:timers/promises";
import { post } from "./sim.mjs";

const mode = process.argv[2] || "pair";

// Hand the address and one-time code to a debuggable Phone Bridge on a USB phone. The data goes
// through stdin into the app's private storage (run-as), never into arguments, URLs or logs.
function handover(url, code) {
  const adb = [process.env.ANDROID_HOME, ".private/spike/sdk"]
    .filter(Boolean)
    .map((d) => d + "/platform-tools/adb")
    .find((p) => existsSync(p)) ?? "adb";
  const run = (args, input) =>
    spawnSync(adb, args, { input, encoding: "utf8", timeout: 15000 });
  const devices = run(["devices"]).stdout?.split("\n").filter((l) => /\tdevice$/.test(l)) ?? [];
  const usb = devices.map((l) => l.split("\t")[0]).filter((s) => !s.startsWith("emulator-"));
  if (usb.length !== 1) return false;
  const serial = ["-s", usb[0]];
  const staged = run(
    [...serial, "exec-in", "run-as", "bridge.phone", "sh", "-c", "cat > files/pair.json"],
    JSON.stringify({ url, code }),
  );
  if (staged.status !== 0) return false;
  run([...serial, "shell", "am", "start", "-a", "bridge.phone.OPEN_AGENTS", "-n", "bridge.phone/.LocalActivity"]);
  return true;
}
if (
  !["pair", "revoke", "temporary"].includes(mode) ||
  (!process.stdout.isTTY && mode !== "temporary")
)
  throw Error(
    "Run npm run personal [-- revoke|temporary] in a private terminal",
  );
const dir = mode === "temporary" ? ".private/preview" : ".private/personal";
mkdirSync(dir, { recursive: true, mode: 0o700 });
const file = dir + "/worker.env";
const endpoint = dir + "/origin";
if (!existsSync(file)) {
  if (mode === "revoke") throw Error("No saved deployment");
  writeFileSync(file, "ADMIN_TOKEN=" + randomBytes(32).toString("hex") + "\n", {
    flag: "wx",
    mode: 0o600,
  });
}
const admin = readFileSync(file, "utf8").trim().split("=")[1];
const name = "phone-" + randomBytes(10).toString("hex");
if (!existsSync(endpoint)) {
  if (mode === "revoke") throw Error("No saved origin");
  const args = ["deploy", "--name", name, "--secrets-file", file];
  if (mode === "temporary") args.push("--temporary");
  console.log("Deploying", name);
  const result = spawnSync("node_modules/.bin/wrangler", args, {
    encoding: "utf8",
    env: { ...process.env, NO_COLOR: "1", CI: "1" },
  });
  const output = result.stdout + "\n" + result.stderr;
  const url = output.match(
    new RegExp("https://" + name + "[.][a-z0-9-]+[.]workers[.]dev\\b"),
  )?.[0];
  if (result.status !== 0 || !url)
    throw Error(
      "Check wrangler login, workers.dev and the deployment in your dashboard before retrying.",
    );
  writeFileSync(endpoint, url, { flag: "wx", mode: 0o600 });
}
const url = readFileSync(endpoint, "utf8").trim();
if (!/^https:\/\/phone-[a-f0-9]{20}\.[a-z0-9-]+\.workers\.dev$/.test(url))
  throw Error("Unexpected origin");
console.log(url);
if (mode === "revoke") {
  await post(url, "/admin/revoke", admin);
  console.log("Revoked");
} else {
  for (let i = 0; i < 10; i++) {
    try {
      const { code } = await post(url, "/admin/pair", admin);
      if (mode === "pair" && handover(url, code)) {
        console.log("Paired over USB. Approve on the phone if asked.");
        break;
      }
      if (process.stdout.isTTY)
        console.log("One-time pairing code (120 seconds)", code);
      else console.log("Pairing code received", code.length === 72);
      break;
    } catch (e) {
      if (i === 9) throw e;
      await delay(2000);
    }
  }
}
