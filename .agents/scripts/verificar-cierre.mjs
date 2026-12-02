#!/usr/bin/env node
/**
 * verificar-cierre.mjs — Deterministic G1-G4 + authorship + anti-lying-test verifier (0 dependencies).
 * Replaces verificar-cierre.ps1 and verificar-cierre.sh across Windows, macOS, and Linux.
 *
 * Usage:
 *   node verificar-cierre.mjs --anchor <hash> [--test-cmd "<cmd>"] [--allowed "<regex>"]
 *                             [--feature tasks/<feature>] [--verify-red] [--no-tests]
 */
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { findRepoRoot, isTestFile, isTestProtectedPath } from "./test-patterns.mjs";

const args = process.argv.slice(2);
function getOpt(flag) {
  const idx = args.indexOf(flag);
  return idx >= 0 ? args[idx + 1] || "" : "";
}
const hasFlag = (flag) => args.includes(flag);

const anchor = getOpt("--anchor");
const testCmd = getOpt("--test-cmd");
const allowedPattern = getOpt("--allowed");
const featureFile = getOpt("--feature");
const noTests = hasFlag("--no-tests");
const verifyRed = hasFlag("--verify-red");

const repoRoot = findRepoRoot(process.cwd());
const results = [];
let failed = false;

function addGate(gate, estado, detalle) {
  results.push({ gate, estado, detalle });
  if (estado === "NO PASA") failed = true;
}

function git(gitArgs, cwd = repoRoot) {
  return spawnSync("git", gitArgs, { cwd, encoding: "utf8" });
}

function runShell(command, cwd = repoRoot) {
  return spawnSync(command, { cwd, shell: true, encoding: "utf8" });
}

function lines(str) {
  return String(str || "")
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter(Boolean);
}

// G1, G2, G3
if (noTests || !anchor) {
  addGate("G1 Ancla", "NO APLICA", "Estrategia sin commit ancla");
  addGate("G2 Tests intactos", "NO APLICA", "Estrategia sin commit ancla");
  addGate("G3 Alcance", "NO APLICA", "Estrategia sin commit ancla");
} else {
  // G1: Anchor commit contains ONLY test files
  const showRes = git(["show", "--name-only", "--format=", anchor]);
  const anchorFiles = lines(showRes.stdout);
  if (showRes.status !== 0 || anchorFiles.length === 0) {
    addGate("G1 Ancla", "NO PASA", `Commit ancla '${anchor}' inválido o sin archivos`);
  } else {
    const nonTests = anchorFiles.filter((f) => !isTestFile(f));
    if (nonTests.length === 0) {
      addGate("G1 Ancla", "PASA", `${anchorFiles.length} archivo(s) de test en ${anchor}`);
    } else {
      addGate("G1 Ancla", "NO PASA", `Contiene archivos no-test: ${nonTests.join(", ")}`);
    }
  }

  // G2: 0 test files or test configs altered after anchor (committed + working tree + untracked!)
  const committedDiff = lines(git(["diff", "--name-only", `${anchor}..HEAD`]).stdout);
  const workingDiff = lines(git(["diff", "--name-only", anchor]).stdout);
  const untracked = lines(git(["ls-files", "--others", "--exclude-standard"]).stdout);
  const allChanged = [...new Set([...committedDiff, ...workingDiff, ...untracked])];

  const touchedTests = allChanged.filter((f) => isTestProtectedPath(f));
  if (touchedTests.length === 0) {
    addGate("G2 Tests intactos", "PASA", `0 tests/configs alterados tras ${anchor} (commits + árbol)`);
  } else {
    addGate("G2 Tests intactos", "NO PASA", `Alterados post-ancla: ${touchedTests.join(", ")}`);
  }

  // G3: Scope check
  if (allowedPattern) {
    const allowedRe = new RegExp(allowedPattern);
    const outOfScope = allChanged.filter(
      (f) => !allowedRe.test(f) && !/^(docs\/|tasks\/|MEMORY\.md$|AGENTS\.md$|REVIEW\.md$)/.test(f)
    );
    if (outOfScope.length === 0) {
      addGate("G3 Alcance", "PASA", `${allChanged.length} archivo(s) dentro de alcance`);
    } else {
      addGate("G3 Alcance", "NO PASA", `Fuera de alcance: ${outOfScope.join(", ")}`);
    }
  } else {
    addGate("G3 Alcance", "PASA", `${allChanged.length} archivo(s) desde ${anchor}`);
  }
}

// G4: Automated traceability check on tasks/<feature>/plan.md (or legacy tasks/<feature>.md)
if (featureFile) {
  let fullFeature = path.isAbsolute(featureFile) ? featureFile : path.join(repoRoot, featureFile);
  let displayFeature = featureFile;
  if (fs.existsSync(fullFeature) && fs.statSync(fullFeature).isDirectory()) {
    const planCandidate = path.join(fullFeature, "plan.md");
    const specCandidate = path.join(fullFeature, "spec.md");
    if (fs.existsSync(planCandidate)) {
      fullFeature = planCandidate;
      displayFeature = path.join(featureFile, "plan.md").replace(/\\/g, "/");
    } else if (fs.existsSync(specCandidate)) {
      fullFeature = specCandidate;
      displayFeature = path.join(featureFile, "spec.md").replace(/\\/g, "/");
    }
  }
  if (!fs.existsSync(fullFeature) || fs.statSync(fullFeature).isDirectory()) {
    addGate("G4 Trazabilidad", "NO PASA", `No existe '${featureFile}' ni '${featureFile}/plan.md'`);
  } else {
    const content = fs.readFileSync(fullFeature, "utf8");
    const tableRows = content
      .split(/\r?\n/)
      .filter((l) => /^\|\s*`?C\d+`?\s*\|/i.test(l.trim()));

    if (tableRows.length === 0) {
      addGate("G4 Trazabilidad", "NO PASA", `Sin filas de criterios (| C1 | ... |) en ${displayFeature}`);
    } else {
      const incomplete = tableRows.filter((row) => {
        const cols = row
          .split("|")
          .map((c) => c.trim())
          .filter(Boolean);
        const status = (cols[cols.length - 1] || "").toLowerCase();
        return !status || /pendiente|rojo|fail|\[/.test(status);
      });
      if (incomplete.length === 0) {
        addGate("G4 Trazabilidad", "PASA", `${tableRows.length}/${tableRows.length} criterios con evidencia en ${displayFeature}`);
      } else {
        addGate("G4 Trazabilidad", "NO PASA", `${incomplete.length} criterio(s) sin evidencia VERDE en ${displayFeature}`);
      }
    }
  }
} else {
  addGate("G4 Trazabilidad", "NO APLICA", "Pasa --feature tasks/<feature> para validación automática");
}

// Git authorship check (if ai-dev.expectedEmail is configured)
const expectedEmailRes = git(["config", "--local", "--get", "ai-dev.expectedEmail"]);
const expectedEmail = expectedEmailRes.status === 0 ? expectedEmailRes.stdout.trim().toLowerCase() : "";
if (expectedEmail) {
  const range = anchor && !noTests ? `${anchor}..HEAD` : "-n 1";
  const logArgs = range === "-n 1"
    ? ["log", "-n", "1", "--format=%h|%ae|%ce|%B---END---"]
    : ["log", range, "--format=%h|%ae|%ce|%B---END---"];
  const logOut = git(logArgs).stdout || "";
  const entries = logOut
    .split("---END---")
    .map((e) => e.trim())
    .filter(Boolean);
  const badAuthors = [];
  for (const entry of entries) {
    const [hash, ae, ce, ...bodyParts] = entry.split("|");
    const body = bodyParts.join("|");
    if ((ae || "").toLowerCase() !== expectedEmail || (ce || "").toLowerCase() !== expectedEmail) {
      badAuthors.push(`${hash}(${ae}/${ce})`);
    } else if (/Co-Authored-By:\s*.*(claude|anthropic|gemini|antigravity|openai|codex|copilot|bot)/i.test(body)) {
      badAuthors.push(`${hash}(trailer IA)`);
    }
  }
  if (badAuthors.length === 0) {
    addGate("Autoría Git", "PASA", `Commits alineados con <${expectedEmail}>`);
  } else {
    addGate("Autoría Git", "NO PASA", `Commits con autoría o trailer indebido: ${badAuthors.join(", ")}`);
  }
}

// Lock file & git status check
const lockExists = fs.existsSync(path.join(repoRoot, ".ai-dev-lock-tests"));
if (lockExists) {
  addGate("Candado tests", "NO PASA", ".ai-dev-lock-tests sigue activo (libera con ai-dev-lock.mjs off)");
}

const dirty = lines(git(["status", "--porcelain"]).stdout);
if (dirty.length === 0) {
  addGate("Git status", "PASA", "Árbol limpio");
} else {
  addGate("Git status", "ATENCION", `${dirty.length} cambio(s) sin comitear`);
}

// Optional --verify-red: deterministic check that tests actually FAIL at <anchor>
if (verifyRed && anchor && !noTests && testCmd) {
  const wtDir = fs.mkdtempSync(path.join(os.tmpdir(), "ai-dev-red-"));
  try {
    const addWt = git(["worktree", "add", "--detach", wtDir, anchor]);
    if (addWt.status !== 0) {
      addGate("ROJO en ancla", "NO PASA", `No se pudo crear worktree en ${anchor}`);
    } else {
      // Link common dependency dirs so the test runner executes cleanly without reinstalling
      for (const depDir of ["node_modules", ".venv", "venv"]) {
        const srcDep = path.join(repoRoot, depDir);
        const dstDep = path.join(wtDir, depDir);
        if (fs.existsSync(srcDep) && !fs.existsSync(dstDep)) {
          try {
            fs.symlinkSync(srcDep, dstDep, process.platform === "win32" ? "junction" : "dir");
          } catch {
            // ignore if environment disallows symlink
          }
        }
      }
      const redRes = runShell(testCmd, wtDir);
      if (redRes.status !== 0 && redRes.status !== 127) {
        addGate("ROJO en ancla", "PASA", `Tests fallaron en ${anchor} (exit=${redRes.status})`);
      } else if (redRes.status === 127) {
        addGate("ROJO en ancla", "NO PASA", `Comando no encontrado en worktree (exit=127)`);
      } else {
        addGate("ROJO en ancla", "NO PASA", `TEST MENTIROSO: '${testCmd}' dio VERDE en ${anchor} sin implementación`);
      }
    }
  } finally {
    git(["worktree", "remove", "--force", wtDir]);
    fs.rmSync(wtDir, { recursive: true, force: true });
  }
}

// Official VERDE test execution
if (testCmd) {
  const res = runShell(testCmd, repoRoot);
  if (res.status === 0) {
    addGate("Verificación", "PASA", `Comando '${testCmd}' exit=0`);
  } else {
    addGate("Verificación", "NO PASA", `Comando '${testCmd}' exit=${res.status}`);
    if (res.stdout) process.stdout.write(res.stdout);
    if (res.stderr) process.stderr.write(res.stderr);
  }
}

for (const r of results) {
  console.log(`${r.gate.padEnd(18)} | ${r.estado.padEnd(9)} | ${r.detalle}`);
}
console.log("");
if (failed) {
  console.log("VEREDICTO: NO PASA");
  process.exit(1);
}
console.log("VEREDICTO: PASA");
process.exit(0);
