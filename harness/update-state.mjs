#!/usr/bin/env node
/**
 * Harness State & Git Updater (Zero-Dependency Node ESM)
 * Project: PLC Structured Text Tools (2026.3 / Build 4026)
 *
 * Commands:
 *   node harness/update-state.mjs init
 *   node harness/update-state.mjs wp <WP-ID> --status <pending|in_progress|verifying|done|blocked> [--agent "..."] [--note "..."] [--files "a,b"]
 *   node harness/update-state.mjs log --level <info|success|warn|error> --source "..." --message "..."
 *   node harness/update-state.mjs metrics [--compile pass|fail|unknown] [--build pass|fail|unknown] [--verify pass|fail|unknown] [--tests-passed N] [--tests-total N] [--sandbox-status "..."] [--screenshot PATH]
 *   node harness/update-state.mjs sync
 */

import fs from "node:fs";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const __filename = fileURLToPath(import.meta.url);
const HARNESS_DIR = path.dirname(__filename);
const ROOT_DIR = path.resolve(HARNESS_DIR, "..");

const MANIFEST_PATH = path.join(HARNESS_DIR, "work-packages.json");
const STATE_JSON_PATH = path.join(HARNESS_DIR, "state.json");
const STATE_JS_PATH = path.join(HARNESS_DIR, "state.js");

const VALID_STATUSES = new Set(["pending", "in_progress", "verifying", "done", "blocked"]);
const VALID_LEVELS = new Set(["info", "success", "warn", "error"]);
const VALID_CHECK_STATES = new Set(["pass", "fail", "unknown"]);
const MAX_LOGS = 200;
const MAX_COMMITS = 25;
const IGNORED_DIRS = new Set([".git", ".gradle", ".idea", "build", "node_modules", "out", "dist"]);
const BINARY_EXTENSIONS = new Set([
  ".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".bmp",
  ".woff", ".woff2", ".ttf", ".eot", ".otf",
  ".mp3", ".wav", ".ogg", ".mp4", ".webm",
  ".zip", ".gz", ".7z", ".tar", ".pdf", ".bin",
  ".class", ".jar", ".war", ".ear", ".jmod",
  ".exe", ".dll", ".so", ".dylib", ".pdb",
]);

function readJsonSafe(filePath) {
  if (!fs.existsSync(filePath)) return null;
  const raw = fs.readFileSync(filePath, "utf8");
  return JSON.parse(raw);
}

function writeFileAtomic(targetPath, content) {
  const dir = path.dirname(targetPath);
  if (!fs.existsSync(dir)) {
    fs.mkdirSync(dir, { recursive: true });
  }
  const uniqueSuffix = `${process.pid}.${Date.now()}.${Math.random().toString(36).slice(2, 6)}`;
  const tmpPath = `${targetPath}.tmp.${uniqueSuffix}`;
  try {
    fs.writeFileSync(tmpPath, content, "utf8");
    let renamed = false;
    let lastErr = null;
    for (let attempt = 0; attempt < 3; attempt += 1) {
      try {
        fs.renameSync(tmpPath, targetPath);
        renamed = true;
        break;
      } catch (err) {
        lastErr = err;
        if (err && (err.code === "EPERM" || err.code === "EBUSY") && attempt < 2) {
          continue;
        }
        throw err;
      }
    }
    if (!renamed && lastErr) {
      throw lastErr;
    }
  } catch (err) {
    if (fs.existsSync(tmpPath)) {
      try {
        fs.unlinkSync(tmpPath);
      } catch {
        // Ignore cleanup failure
      }
    }
    throw err;
  }
}

function loadManifest() {
  const manifest = readJsonSafe(MANIFEST_PATH);
  if (!manifest) {
    throw new Error(`Manifest nicht gefunden: ${MANIFEST_PATH}`);
  }
  const packages = Array.isArray(manifest) ? manifest : manifest.packages;
  if (!Array.isArray(packages) || packages.length === 0) {
    throw new Error("Manifest enthält keine Work Packages.");
  }
  return {
    project: manifest.project || "PLC Structured Text Tools",
    phases: Array.isArray(manifest.phases) ? manifest.phases : [],
    packages,
  };
}

function createInitialState(preserveStartedAt = true) {
  const manifest = loadManifest();
  const existing = preserveStartedAt ? readJsonSafe(STATE_JSON_PATH) : null;
  const now = new Date().toISOString();

  return {
    project: manifest.project,
    startedAt: existing?.startedAt || now,
    updatedAt: now,
    phases: manifest.phases,
    packages: manifest.packages.map((wp) => ({
      ...wp,
      status: "pending",
      agent: null,
      note: "",
      files: [],
      startedAt: null,
      completedAt: null,
    })),
    metrics: {
      compile: "unknown",
      build: "unknown",
      verify: "unknown",
      testsPassed: 0,
      testsTotal: 0,
      sourceFiles: 0,
      sourceLoc: 0,
      gitCommits: 0,
      sandboxStatus: null,
      screenshots: [],
    },
    git: [],
    logs: [],
  };
}

function loadOrInitState() {
  const existing = readJsonSafe(STATE_JSON_PATH);
  if (existing && Array.isArray(existing.packages)) {
    return existing;
  }
  return createInitialState(false);
}

function appendLog(state, { level = "info", source = "Harness", message }) {
  if (!message) return;
  const safeLevel = VALID_LEVELS.has(level) ? level : "info";
  const logs = Array.isArray(state.logs) ? state.logs : [];
  logs.push({
    id: `${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
    timestamp: new Date().toISOString(),
    level: safeLevel,
    source: source || "Harness",
    message: String(message),
  });
  state.logs = logs.slice(-MAX_LOGS);
}

function scanGit() {
  // Only query git when the workspace itself has a .git directory or worktree pointer
  if (!fs.existsSync(path.join(ROOT_DIR, ".git"))) {
    return { commits: [], totalCommits: 0 };
  }

  try {
    const raw = execFileSync(
      "git",
      ["log", "-n", String(MAX_COMMITS), "--pretty=format:%H%x1f%h%x1f%s%x1f%aI%x1f%an%x1e"],
      { cwd: ROOT_DIR, stdio: ["ignore", "pipe", "ignore"], encoding: "utf8" }
    );
    const commits = raw
      .split("\x1e")
      .map((entry) => entry.trim())
      .filter(Boolean)
      .map((entry) => {
        const [hash = "", shortHash = "", subject = "", date = "", author = ""] = entry.split("\x1f");
        return { hash, shortHash, subject, date, author };
      });

    let totalCommits = commits.length;
    try {
      const countStr = execFileSync("git", ["rev-list", "--count", "HEAD"], {
        cwd: ROOT_DIR,
        stdio: ["ignore", "pipe", "ignore"],
        encoding: "utf8",
      }).trim();
      const parsed = Number.parseInt(countStr, 10);
      if (Number.isFinite(parsed) && parsed >= 0) {
        totalCommits = parsed;
      }
    } catch {
      // Fallback to commits.length
    }

    return { commits, totalCommits };
  } catch {
    return { commits: [], totalCommits: 0 };
  }
}

function countLines(filePath) {
  const content = fs.readFileSync(filePath, "utf8");
  if (content.length === 0) return 0;
  const lines = content.split(/\r\n|\r|\n/);
  if (lines[lines.length - 1] === "") {
    return lines.length - 1;
  }
  return lines.length;
}

function scanSourceDir(dirPath) {
  if (!fs.existsSync(dirPath)) {
    return { sourceFiles: 0, sourceLoc: 0 };
  }

  let sourceFiles = 0;
  let sourceLoc = 0;

  function walk(currentDir) {
    let entries;
    try {
      entries = fs.readdirSync(currentDir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const entry of entries) {
      if (IGNORED_DIRS.has(entry.name)) continue;
      const fullPath = path.join(currentDir, entry.name);
      if (entry.isDirectory()) {
        walk(fullPath);
      } else if (entry.isFile()) {
        const ext = path.extname(entry.name).toLowerCase();
        if (BINARY_EXTENSIONS.has(ext)) continue;
        sourceFiles += 1;
        try {
          sourceLoc += countLines(fullPath);
        } catch {
          // Skip unreadable files
        }
      }
    }
  }

  walk(dirPath);
  return { sourceFiles, sourceLoc };
}

function syncAndPersist(state) {
  const { commits, totalCommits } = scanGit();
  const { sourceFiles, sourceLoc } = scanSourceDir(path.join(ROOT_DIR, "src"));

  state.git = commits;
  state.metrics = {
    compile: VALID_CHECK_STATES.has(state.metrics?.compile) ? state.metrics.compile : "unknown",
    build: VALID_CHECK_STATES.has(state.metrics?.build) ? state.metrics.build : "unknown",
    verify: VALID_CHECK_STATES.has(state.metrics?.verify) ? state.metrics.verify : "unknown",
    testsPassed: Number.isFinite(state.metrics?.testsPassed) ? state.metrics.testsPassed : 0,
    testsTotal: Number.isFinite(state.metrics?.testsTotal) ? state.metrics.testsTotal : 0,
    sourceFiles,
    sourceLoc,
    gitCommits: totalCommits,
    sandboxStatus: state.metrics?.sandboxStatus ?? null,
    screenshots: Array.isArray(state.metrics?.screenshots) ? state.metrics.screenshots : [],
  };
  state.updatedAt = new Date().toISOString();

  const jsonFormatted = `${JSON.stringify(state, null, 2)}\n`;
  const jsPayload = `window.__HARNESS_STATE__ = ${JSON.stringify(state)};\n`;

  writeFileAtomic(STATE_JSON_PATH, jsonFormatted);
  writeFileAtomic(STATE_JS_PATH, jsPayload);
  return state;
}

function parseFlags(args) {
  const flags = {};
  const positional = [];

  for (let i = 0; i < args.length; i += 1) {
    const token = args[i];
    if (token.startsWith("--")) {
      const eqIdx = token.indexOf("=");
      let key;
      let val;
      if (eqIdx !== -1) {
        key = token.slice(2, eqIdx);
        val = token.slice(eqIdx + 1);
      } else {
        key = token.slice(2);
        const next = args[i + 1];
        if (next !== undefined && !next.startsWith("--")) {
          val = next;
          i += 1;
        } else {
          val = "true";
        }
      }
      if (key in flags) {
        if (Array.isArray(flags[key])) {
          flags[key].push(val);
        } else {
          flags[key] = [flags[key], val];
        }
      } else {
        flags[key] = val;
      }
    } else {
      positional.push(token);
    }
  }

  return { flags, positional };
}

function lastFlag(value) {
  return Array.isArray(value) ? value[value.length - 1] : value;
}

function allFlags(value) {
  if (value === undefined) return [];
  return Array.isArray(value) ? value : [value];
}

function handleInit() {
  const state = createInitialState(true);
  appendLog(state, {
    level: "info",
    source: "Harness",
    message: `Harness initialisiert (${state.packages.length} Work Packages geladen • TwinCAT 3.1.4026 / IntelliJ 2026.3).`,
  });
  const finalState = syncAndPersist(state);
  console.log(`[harness] init complete: ${finalState.packages.length} packages -> state.json & state.js`);
}

function handleWp(args) {
  const { flags, positional } = parseFlags(args);
  const wpId = positional[0]?.toUpperCase();
  if (!wpId) {
    throw new Error("WP-ID fehlt. Beispiel: wp WP-01 --status in_progress");
  }

  const state = loadOrInitState();
  const wp = state.packages.find((item) => item.id.toUpperCase() === wpId);
  if (!wp) {
    throw new Error(`Unbekannte WP-ID: ${wpId}`);
  }

  const status = lastFlag(flags.status);
  if (status !== undefined) {
    if (!VALID_STATUSES.has(status)) {
      throw new Error(`Ungültiger Status "${status}". Erlaubt: ${[...VALID_STATUSES].join(", ")}`);
    }
    const now = new Date().toISOString();
    wp.status = status;
    if (status === "in_progress") {
      if (!wp.startedAt) wp.startedAt = now;
      wp.completedAt = null;
    } else if (status === "verifying") {
      if (!wp.startedAt) wp.startedAt = now;
      wp.completedAt = null;
    } else if (status === "done") {
      if (!wp.startedAt) wp.startedAt = now;
      if (!wp.completedAt) wp.completedAt = now;
    } else if (status === "pending") {
      wp.startedAt = null;
      wp.completedAt = null;
    } else if (status === "blocked") {
      wp.completedAt = null;
    }
  }

  const agent = lastFlag(flags.agent);
  if (agent !== undefined) {
    wp.agent = agent || null;
  }

  const note = lastFlag(flags.note);
  if (note !== undefined) {
    wp.note = note;
  }

  const filesRaw = lastFlag(flags.files);
  if (filesRaw !== undefined) {
    wp.files = filesRaw
      .split(",")
      .map((s) => s.trim())
      .filter(Boolean);
  }

  const levelMap = {
    pending: "warn",
    in_progress: "info",
    verifying: "info",
    done: "success",
    blocked: "error",
  };
  const statusLabel = wp.status;
  const noteSuffix = wp.note ? ` — ${wp.note}` : "";
  appendLog(state, {
    level: levelMap[statusLabel] || "info",
    source: wp.agent || wp.id,
    message: `${wp.id} [${statusLabel}]${noteSuffix}`,
  });

  syncAndPersist(state);
  console.log(`[harness] ${wp.id} updated -> status=${wp.status}`);
}

function handleLog(args) {
  const { flags } = parseFlags(args);
  const level = lastFlag(flags.level) || "info";
  if (!VALID_LEVELS.has(level)) {
    throw new Error(`Ungültiges Log-Level "${level}". Erlaubt: ${[...VALID_LEVELS].join(", ")}`);
  }
  const source = lastFlag(flags.source) || "Coordinator";
  const message = lastFlag(flags.message);
  if (!message) {
    throw new Error('Flag --message "..." ist erforderlich.');
  }

  const state = loadOrInitState();
  appendLog(state, { level, source, message });
  syncAndPersist(state);
  console.log(`[harness] log appended (${level}): ${source}: ${message}`);
}

function handleMetrics(args) {
  const { flags } = parseFlags(args);
  const state = loadOrInitState();
  state.metrics = state.metrics || {};

  const compile = lastFlag(flags.compile);
  if (compile !== undefined) {
    if (!VALID_CHECK_STATES.has(compile)) {
      throw new Error(`Ungültiger compile-Wert "${compile}". Erlaubt: pass, fail, unknown`);
    }
    state.metrics.compile = compile;
  }

  const build = lastFlag(flags.build);
  if (build !== undefined) {
    if (!VALID_CHECK_STATES.has(build)) {
      throw new Error(`Ungültiger build-Wert "${build}". Erlaubt: pass, fail, unknown`);
    }
    state.metrics.build = build;
  }

  const verify = lastFlag(flags.verify);
  if (verify !== undefined) {
    if (!VALID_CHECK_STATES.has(verify)) {
      throw new Error(`Ungültiger verify-Wert "${verify}". Erlaubt: pass, fail, unknown`);
    }
    state.metrics.verify = verify;
  }

  const testsPassed = lastFlag(flags["tests-passed"]);
  if (testsPassed !== undefined) {
    const parsed = Number.parseInt(testsPassed, 10);
    if (!Number.isFinite(parsed) || parsed < 0) {
      throw new Error(`Ungültige Zahl für --tests-passed: ${testsPassed}`);
    }
    state.metrics.testsPassed = parsed;
  }

  const testsTotal = lastFlag(flags["tests-total"]);
  if (testsTotal !== undefined) {
    const parsed = Number.parseInt(testsTotal, 10);
    if (!Number.isFinite(parsed) || parsed < 0) {
      throw new Error(`Ungültige Zahl für --tests-total: ${testsTotal}`);
    }
    state.metrics.testsTotal = parsed;
  }

  const sandboxStatus = lastFlag(flags["sandbox-status"]);
  if (sandboxStatus !== undefined) {
    const trimmed = sandboxStatus.trim();
    state.metrics.sandboxStatus = trimmed === "" || trimmed.toLowerCase() === "none" ? null : trimmed;
  }

  const screenshots = allFlags(flags.screenshot);
  if (screenshots.length > 0) {
    const existing = Array.isArray(state.metrics.screenshots) ? state.metrics.screenshots : [];
    for (const shot of screenshots) {
      const trimmed = shot.trim();
      if (trimmed && !existing.includes(trimmed)) {
        existing.push(trimmed);
      }
    }
    state.metrics.screenshots = existing;
  }

  const m = state.metrics;
  const sandboxSuffix = m.sandboxStatus ? `, Sandbox: ${m.sandboxStatus}` : "";
  appendLog(state, {
    level: "info",
    source: "Telemetry",
    message: `Metriken aktualisiert (Compile: ${m.compile || "unknown"}, Build: ${m.build || "unknown"}, Verify: ${m.verify || "unknown"}, JUnit 5: ${m.testsPassed || 0}/${m.testsTotal || 0}${sandboxSuffix}).`,
  });

  syncAndPersist(state);
  console.log("[harness] metrics updated");
}

function handleSync() {
  const state = loadOrInitState();
  const finalState = syncAndPersist(state);
  console.log(
    `[harness] sync complete: ${finalState.metrics.sourceFiles} files, ${finalState.metrics.sourceLoc} LOC, ${finalState.metrics.gitCommits} commits`
  );
}

function main() {
  const [, , command, ...rest] = process.argv;
  try {
    switch (command) {
      case "init":
        handleInit();
        break;
      case "wp":
        handleWp(rest);
        break;
      case "log":
        handleLog(rest);
        break;
      case "metrics":
        handleMetrics(rest);
        break;
      case "sync":
        handleSync();
        break;
      default:
        console.error(
          "Verwendung: node harness/update-state.mjs <init|wp|log|metrics|sync> [Optionen]"
        );
        process.exit(1);
    }
  } catch (err) {
    console.error(`[harness] Fehler: ${err instanceof Error ? err.message : String(err)}`);
    process.exit(1);
  }
}

main();
