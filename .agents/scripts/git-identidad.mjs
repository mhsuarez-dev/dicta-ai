#!/usr/bin/env node
/**
 * git-identidad.mjs — Deterministic Git authorship & push-account enforcer (0 dependencies).
 * Guarantees every commit and push uses the authenticated GitHub account (gh CLI),
 * overriding default agentic environment identities, GIT_AUTHOR_* and GIT_COMMITTER_* env vars,
 * and stripping AI Co-Authored-By trailers.
 *
 * Usage:
 *   node git-identidad.mjs --check [--expected-name <n> --expected-email <e>]
 *   node git-identidad.mjs --apply [--expected-name <n> --expected-email <e>]
 *   node git-identidad.mjs --commit -m "<msg>" [git commit args...]
 *   node git-identidad.mjs --push [git push args...]
 */
import fs from "node:fs";
import { spawnSync } from "node:child_process";
import { findRepoRoot } from "./test-patterns.mjs";

const rawArgs = process.argv.slice(2);
const repoRoot = findRepoRoot(process.cwd());

const OVERRIDE_ENV_VARS = [
  "GIT_AUTHOR_NAME",
  "GIT_AUTHOR_EMAIL",
  "GIT_COMMITTER_NAME",
  "GIT_COMMITTER_EMAIL",
];

function run(bin, args, opts = {}) {
  return spawnSync(bin, args, {
    cwd: repoRoot,
    encoding: "utf8",
    ...opts,
  });
}

function getFlagValue(args, flag) {
  const idx = args.indexOf(flag);
  return idx >= 0 ? args[idx + 1] || "" : "";
}

function resolveGitHubIdentity() {
  const overrideName = getFlagValue(rawArgs, "--expected-name");
  const overrideEmail = getFlagValue(rawArgs, "--expected-email");
  if (overrideName && overrideEmail) {
    return { name: overrideName, email: overrideEmail, login: "override", source: "flag" };
  }

  const status = run("gh", ["auth", "status"]);
  if (status.status !== 0) {
    console.error("ERROR: GitHub CLI (gh) no está autenticado. Ejecuta `gh auth login` antes de comitear o hacer push.");
    if (status.stderr) console.error(status.stderr.trim());
    process.exit(1);
  }

  const userRes = run("gh", ["api", "user"]);
  if (userRes.status !== 0) {
    console.error("ERROR: No se pudo consultar `gh api user`.");
    process.exit(1);
  }
  const user = JSON.parse(userRes.stdout);
  const login = String(user.login || "").trim();
  const id = String(user.id || "").trim();
  const name = String(user.name || login).trim();
  let email = String(user.email || "").trim();

  if (!email) {
    const emailsRes = run("gh", ["api", "user/emails"]);
    if (emailsRes.status === 0) {
      try {
        const list = JSON.parse(emailsRes.stdout);
        const primary = list.find((e) => e.primary && e.verified) || list.find((e) => e.verified);
        if (primary?.email) email = String(primary.email).trim();
      } catch {
        // fall through to canonical noreply
      }
    }
  }

  if (!email && id && login) {
    email = `${id}+${login}@users.noreply.github.com`;
  }

  if (!name || !email) {
    console.error("ERROR: No se pudo resolver nombre/email desde la cuenta autenticada de GitHub.");
    process.exit(1);
  }

  return { name, email, login, source: "gh" };
}

function getCleanEnv() {
  const clean = { ...process.env };
  for (const k of OVERRIDE_ENV_VARS) delete clean[k];
  return clean;
}

function getActiveEnvOverrides() {
  return OVERRIDE_ENV_VARS.filter((k) => Boolean(process.env[k]));
}

function stripAiTrailers(msg) {
  return String(msg || "")
    .split(/\r?\n/)
    .filter((line) => !/^\s*Co-Authored-By:\s*.*(claude|anthropic|gemini|antigravity|openai|codex|copilot|cursor|bot|noreply@anthropic\.com)/i.test(line))
    .join("\n")
    .trim();
}

function readLocalConfig(key) {
  const r = run("git", ["config", "--local", "--get", key]);
  return r.status === 0 ? r.stdout.trim() : "";
}

function applyIdentity(identity) {
  run("git", ["config", "--local", "user.name", identity.name]);
  run("git", ["config", "--local", "user.email", identity.email]);
  run("git", ["config", "--local", "ai-dev.expectedName", identity.name]);
  run("git", ["config", "--local", "ai-dev.expectedEmail", identity.email]);
  if (identity.source === "gh") {
    const existingHelper = run("git", ["config", "--get", "credential.https://github.com.helper"]);
    if (existingHelper.status !== 0 || !existingHelper.stdout.trim()) {
      run("gh", ["auth", "setup-git"]);
    }
  }
}

const mode =
  rawArgs.includes("--commit")
    ? "commit"
    : rawArgs.includes("--push")
      ? "push"
      : rawArgs.includes("--apply")
        ? "apply"
        : "check";

const identity = resolveGitHubIdentity();
const activeOverrides = getActiveEnvOverrides();

if (mode === "check") {
  const localName = readLocalConfig("user.name");
  const localEmail = readLocalConfig("user.email");
  const effectiveAuthor = run("git", ["var", "GIT_AUTHOR_IDENT"]).stdout.trim();
  const effectiveCommitter = run("git", ["var", "GIT_COMMITTER_IDENT"]).stdout.trim();

  const okLocal = localName === identity.name && localEmail.toLowerCase() === identity.email.toLowerCase();
  const okEffective =
    effectiveAuthor.toLowerCase().includes(`<${identity.email.toLowerCase()}>`) &&
    effectiveCommitter.toLowerCase().includes(`<${identity.email.toLowerCase()}>`);

  console.log(`Cuenta GitHub esperada : ${identity.name} <${identity.email}> (${identity.source})`);
  console.log(`Config local actual    : ${localName || "(vacío)"} <${localEmail || "(vacío)"}>`);
  console.log(`Autor efectivo git     : ${effectiveAuthor}`);
  console.log(`Committer efectivo git : ${effectiveCommitter}`);

  if (activeOverrides.length > 0) {
    console.error(`ATENCION: Variables de entorno sobreescriben git config: ${activeOverrides.join(", ")}`);
  }

  if (!okLocal || !okEffective) {
    console.error("ESTADO: DESALINEADO — ejecuta `node git-identidad.mjs --apply` o comitea vía `--commit`.");
    process.exit(1);
  }
  console.log("ESTADO: OK (autoría alineada con cuenta autenticada de GitHub)");
  process.exit(0);
}

if (mode === "apply") {
  applyIdentity(identity);
  console.log(`IDENTIDAD FIJADA: ${identity.name} <${identity.email}> (local + ai-dev.expectedEmail)`);
  if (activeOverrides.length > 0) {
    console.log(
      `AVISO: Este shell tiene ${activeOverrides.join(", ")} definidas. Usa \`node git-identidad.mjs --commit -m "..."\` para limpiar esas variables al comitear.`
    );
  }
  process.exit(0);
}

if (mode === "commit") {
  applyIdentity(identity);
  const passArgs = [];
  for (let i = 0; i < rawArgs.length; i++) {
    const a = rawArgs[i];
    if (a === "--commit") continue;
    if (a === "--expected-name" || a === "--expected-email") {
      i++;
      continue;
    }
    if ((a === "-m" || a === "--message") && i + 1 < rawArgs.length) {
      passArgs.push(a, stripAiTrailers(rawArgs[++i]));
      continue;
    }
    if (a.startsWith("-m") && a.length > 2) {
      passArgs.push("-m", stripAiTrailers(a.slice(2)));
      continue;
    }
    if (a.startsWith("--message=")) {
      passArgs.push("--message=" + stripAiTrailers(a.slice("--message=".length)));
      continue;
    }
    if ((a === "-F" || a === "--file") && i + 1 < rawArgs.length) {
      const msgPath = rawArgs[++i];
      if (fs.existsSync(msgPath)) {
        fs.writeFileSync(msgPath, stripAiTrailers(fs.readFileSync(msgPath, "utf8")) + "\n", "utf8");
      }
      passArgs.push(a, msgPath);
      continue;
    }
    passArgs.push(a);
  }

  const res = run("git", ["commit", ...passArgs], { env: getCleanEnv() });
  if (res.stdout) process.stdout.write(res.stdout);
  if (res.stderr) process.stderr.write(res.stderr);
  if (res.status !== 0) process.exit(res.status ?? 1);

  const last = run("git", ["log", "-1", "--format=%an <%ae> | committer: %cn <%ce>"]).stdout.trim();
  console.log(`COMMIT VERIFICADO: ${last}`);
  process.exit(0);
}

if (mode === "push") {
  applyIdentity(identity);
  const passArgs = [];
  for (let i = 0; i < rawArgs.length; i++) {
    const a = rawArgs[i];
    if (a === "--push") continue;
    if (a === "--expected-name" || a === "--expected-email") {
      i++;
      continue;
    }
    passArgs.push(a);
  }
  const res = run("git", ["push", ...passArgs], { env: getCleanEnv() });
  if (res.stdout) process.stdout.write(res.stdout);
  if (res.stderr) process.stderr.write(res.stderr);
  process.exit(res.status ?? 1);
}
