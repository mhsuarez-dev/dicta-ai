#!/usr/bin/env node
/**
 * ai-dev-lock.mjs — Controlled manager for .ai-dev-lock-tests (0 dependencies).
 * Usage:
 *   node ai-dev-lock.mjs on [--anchor <hash>]
 *   node ai-dev-lock.mjs off
 *   node ai-dev-lock.mjs status
 */
import fs from "node:fs";
import path from "node:path";
import { findRepoRoot } from "./test-patterns.mjs";

const args = process.argv.slice(2);
const action = (args[0] || "status").toLowerCase();
const anchorIdx = args.indexOf("--anchor");
const anchor = anchorIdx >= 0 ? args[anchorIdx + 1] || "" : "";

const repoRoot = findRepoRoot(process.cwd());
const lockPath = path.join(repoRoot, ".ai-dev-lock-tests");

if (action === "on") {
  const payload = {
    anchor,
    createdAt: new Date().toISOString(),
  };
  fs.writeFileSync(lockPath, JSON.stringify(payload, null, 2) + "\n", "utf8");
  console.log(`LOCK ACTIVO: ${lockPath}${anchor ? ` (ancla: ${anchor})` : ""}`);
  process.exit(0);
}

if (action === "off") {
  if (fs.existsSync(lockPath)) {
    fs.unlinkSync(lockPath);
    console.log(`LOCK LIBERADO: ${lockPath}`);
  } else {
    console.log("LOCK YA ESTABA INACTIVO.");
  }
  process.exit(0);
}

if (action === "status") {
  if (!fs.existsSync(lockPath)) {
    console.log("LOCK INACTIVO");
    process.exit(0);
  }
  let meta = {};
  try {
    meta = JSON.parse(fs.readFileSync(lockPath, "utf8"));
  } catch {
    meta = {};
  }
  const ageMs = meta.createdAt ? Date.now() - Date.parse(meta.createdAt) : 0;
  const stale = ageMs > 2 * 60 * 60 * 1000;
  console.log(
    `LOCK ACTIVO${meta.anchor ? ` (ancla: ${meta.anchor})` : ""}${
      meta.createdAt ? ` desde ${meta.createdAt}` : ""
    }${stale ? " [ATENCION: candado antiguo > 2h; verifica si quedó de una sesión previa]" : ""}`
  );
  process.exit(0);
}

console.error(`Uso: node ai-dev-lock.mjs <on|off|status> [--anchor <hash>]`);
process.exit(1);
