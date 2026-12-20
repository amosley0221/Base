#!/usr/bin/env node
/* ===========================================================
   BASE — budget feed for the Android Rojo
   Run by the scheduled Claude check that reads the Budget
   sheet. It encrypts the summary + alerts to the phone's public
   key (budget-feed/phone-key.txt) and force-pushes it as the
   only file on the "budget-feed" branch, where the phone
   downloads it. Only the phone's private key can read it.

     node scripts/budget-feed.mjs check            key present?
     node scripts/budget-feed.mjs publish <file>   encrypt + push
     node scripts/budget-feed.mjs placeholder      push "waiting for key"
     node scripts/budget-feed.mjs encrypt <file>   print encrypted feed (no push)

   Format (matches FeedCrypto.java): ECDH P-256 with a fresh key
   pair, HKDF-SHA256 (salt 32 zero bytes, info "BASE budget feed
   v1"), AES-256-GCM, tag appended to the ciphertext.
   =========================================================== */
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const KEY_FILE = process.env.BUDGET_FEED_KEY_FILE || path.join(ROOT, "budget-feed", "phone-key.txt");
const BRANCH = "budget-feed";
const INFO = Buffer.from("BASE budget feed v1");

function fail(msg) { console.error("budget-feed: " + msg); process.exit(1); }

function phoneKey() {
  if (!fs.existsSync(KEY_FILE)) return null;
  const b64 = fs.readFileSync(KEY_FILE, "utf8").replace(/\s+/g, "");
  if (!b64) return null;
  const der = Buffer.from(b64, "base64");
  const key = crypto.createPublicKey({ key: der, format: "der", type: "spki" });
  if (key.asymmetricKeyDetails?.namedCurve !== "prime256v1") fail("phone key isn't a P-256 key");
  return { der, key, kid: crypto.createHash("sha256").update(der).digest("hex").slice(0, 12) };
}

const str = (v, max) => typeof v === "string" && v.trim() && v.length <= max;
const money = (v) => v == null || (typeof v === "number" && isFinite(v));

/** Only the expected shape goes out; anything else is refused. */
function validate(feed) {
  if (!feed || typeof feed !== "object") fail("feed isn't a JSON object");
  if (!str(feed.summary, 1500)) fail("summary must be text up to 1500 characters");
  const n = feed.numbers || {};
  for (const k of ["left", "income", "bills", "spent", "due7", "tripLeft", "tripPerCheck", "tripSaved"]) if (!money(n[k])) fail(`numbers.${k} must be a number`);
  if (!Array.isArray(feed.alerts) || feed.alerts.length > 20) fail("alerts must be a list of at most 20");
  const ids = new Set();
  for (const a of feed.alerts) {
    if (!str(a.id, 80) || !/^[a-z0-9._-]+$/i.test(a.id)) fail("each alert needs an id of letters, digits, . _ -");
    if (ids.has(a.id)) fail("duplicate alert id " + a.id);
    ids.add(a.id);
    if (!str(a.at, 40) || isNaN(Date.parse(a.at))) fail(`alert ${a.id}: "at" must be a date-time`);
    if (!str(a.title, 60)) fail(`alert ${a.id}: title up to 60 characters`);
    if (!str(a.text, 240)) fail(`alert ${a.id}: text up to 240 characters`);
    if (a.ask != null && !str(a.ask, 400)) fail(`alert ${a.id}: ask up to 400 characters`);
  }
  return {
    v: 1,
    at: new Date().toISOString(),
    summary: feed.summary.trim(),
    numbers: Object.fromEntries(Object.entries(n).filter(([k, v]) => typeof v === "number")),
    nextBill: str(feed.nextBill, 80) ? feed.nextBill : null,
    nextDue: str(feed.nextDue, 20) ? feed.nextDue : null,
    alerts: feed.alerts.map((a) => ({ id: a.id, at: new Date(a.at).toISOString(), title: a.title.trim(), text: a.text.trim(), ...(a.ask ? { ask: a.ask.trim() } : {}) })),
  };
}

function encrypt(plain, pk) {
  const eph = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const shared = crypto.diffieHellman({ privateKey: eph.privateKey, publicKey: pk.key });
  const key = Buffer.from(crypto.hkdfSync("sha256", shared, Buffer.alloc(32), INFO, 32));
  const iv = crypto.randomBytes(12);
  const c = crypto.createCipheriv("aes-256-gcm", key, iv);
  const ct = Buffer.concat([c.update(Buffer.from(JSON.stringify(plain), "utf8")), c.final(), c.getAuthTag()]);
  return {
    v: 1,
    at: plain.at,
    kid: pk.kid,
    epk: eph.publicKey.export({ format: "der", type: "spki" }).toString("base64"),
    iv: iv.toString("base64"),
    ct: ct.toString("base64"),
  };
}

const git = (args, input) => execFileSync("git", args, { cwd: ROOT, input, encoding: "utf8", stdio: ["pipe", "pipe", "inherit"] }).trim();

/** One commit holding only feed.json, force-pushed so the branch never grows. */
function push(outer) {
  const env = { GIT_AUTHOR_NAME: "BASE budget feed", GIT_AUTHOR_EMAIL: "budget-feed@users.noreply.github.com" };
  Object.assign(process.env, env, { GIT_COMMITTER_NAME: env.GIT_AUTHOR_NAME, GIT_COMMITTER_EMAIL: env.GIT_AUTHOR_EMAIL });
  const blob = git(["hash-object", "-w", "--stdin"], JSON.stringify(outer) + "\n");
  const tree = git(["mktree"], `100644 blob ${blob}\tfeed.json\n`);
  const commit = git(["commit-tree", tree, "-m", "Budget feed update"]);
  let wait = 2000;
  for (let i = 1; ; i++) {
    try { git(["push", "--force", "origin", `${commit}:refs/heads/${BRANCH}`]); break; }
    catch (e) {
      if (i >= 5) fail("push failed");
      console.error(`push failed, retrying in ${wait / 1000}s`);
      execFileSync("sleep", [String(wait / 1000)]);
      wait *= 2;
    }
  }
  console.log(`pushed ${BRANCH} (${commit.slice(0, 7)})`);
}

const [cmd, file] = process.argv.slice(2);
if (cmd === "check") {
  const pk = phoneKey();
  if (!pk) { console.log("no phone key yet"); process.exit(3); }
  console.log("phone key ok, id " + pk.kid);
} else if (cmd === "placeholder") {
  push({ v: 1, at: new Date().toISOString(), waiting: true });
} else if (cmd === "publish" || cmd === "encrypt") {
  const pk = phoneKey();
  if (!pk) fail("no phone key yet: run 'check' first");
  if (!file) fail("give the feed JSON file");
  let feed;
  try { feed = JSON.parse(fs.readFileSync(file, "utf8")); } catch (e) { fail("can't read " + file + ": " + e.message); }
  const outer = encrypt(validate(feed), pk);
  if (cmd === "encrypt") console.log(JSON.stringify(outer));
  else { push(outer); console.log(`${feed.alerts.length} alert(s) sent`); }
} else {
  console.log("usage: budget-feed.mjs check | publish <file> | placeholder | encrypt <file>");
  process.exit(2);
}
