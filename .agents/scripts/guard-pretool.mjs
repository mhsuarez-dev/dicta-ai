#!/usr/bin/env node
/**
 * guard-pretool.mjs — Deterministic PreToolUse guardrail (0 dependencies).
 * Compatible with Antigravity (.agents/hooks.json) and Claude Code (.claude/settings.json).
 *
 * Rules enforced:
 *  1. DENY reading/editing secrets (.env*, secrets/**, .ssh, private keys) except .env.example/sample/template
 *  2. DENY direct tampering with .ai-dev-lock-tests; ASK on ai-dev-lock.mjs off
 *  3. DENY editing test files or test configs (via file tools or shell) while .ai-dev-lock-tests exists
 *  4. DENY destructive git/shell commands (force push incl. +refspec, reset --hard, git clean -f, rm -rf /, Remove-Item)
 *  5. ASK before git push; FORCE_ASK before production deploy commands
 *  6. NEUTRAL pass-through ({} in Antigravity, exit 0 in Claude Code) so user permission settings are never bypassed
 */
import fs from "node:fs";
import path from "node:path";
import {
  findRepoRoot,
  isLockFilePath,
  isSecretPath,
  isTestProtectedPath,
  hasShellSecretReference,
  checkShellLockTampering,
  hasShellTestMutation,
  isDestructiveShellCommand,
} from "./test-patterns.mjs";

const raw = fs.readFileSync(0, "utf8").trim();
if (!raw) process.exit(0);

let payload;
try {
  payload = JSON.parse(raw);
} catch {
  process.exit(0);
}

const isAntigravity = Boolean(payload.toolCall || payload.workspacePaths);
const toolName = String(payload.toolCall?.name || payload.tool_name || "").toLowerCase();
const args = payload.toolCall?.args || payload.tool_input || {};

const startDir =
  (Array.isArray(payload.workspacePaths) && payload.workspacePaths[0]) ||
  process.env.CLAUDE_PROJECT_DIR ||
  payload.cwd ||
  process.cwd();
const repoRoot = findRepoRoot(startDir);

const filePath = String(
  args.TargetFile ||
    args.AbsolutePath ||
    args.file_path ||
    args.Path ||
    args.path ||
    args.target_file ||
    args.absolute_path ||
    ""
).replace(/\\/g, "/");
const cmd = String(args.CommandLine || args.command || args.command_line || "");

function pass() {
  if (isAntigravity) {
    process.stdout.write("{}");
  }
  process.exit(0);
}

function respond(decision, reason) {
  if (isAntigravity) {
    process.stdout.write(JSON.stringify(reason ? { decision, reason } : { decision }));
    process.exit(0);
  }
  if (decision === "deny") {
    process.stderr.write(`BLOCKED: ${reason}\n`);
    process.exit(2);
  }
  if (decision === "ask" || decision === "force_ask") {
    process.stdout.write(
      JSON.stringify({
        hookSpecificOutput: {
          hookEventName: "PreToolUse",
          permissionDecision: "ask",
          permissionDecisionReason: reason,
        },
      })
    );
    process.exit(0);
  }
  process.exit(0);
}

const isFileTool = /read|view|write|edit|replace|multi_replace|create_file|patch/.test(toolName);
const isWriteTool = /write|edit|replace|multi_replace|create_file|patch/.test(toolName);
const isShellTool = /command|bash|shell|terminal|exec/.test(toolName);

// 1. Secret files guard
if (isFileTool && filePath && isSecretPath(filePath)) {
  respond(
    "deny",
    `Acceso bloqueado a archivo sensible (${path.posix.basename(filePath)}). Usa variables de entorno o .env.example.`
  );
}

// 2. Lock-file integrity guard
if (isWriteTool && filePath && isLockFilePath(filePath)) {
  respond(
    "deny",
    "Bloqueado: no edites ni borres .ai-dev-lock-tests manualmente. Usa ai-dev-lock.mjs."
  );
}

// 3. Test-file & test-config lock guard during implementation/fix loop
const lockPath = path.join(repoRoot, ".ai-dev-lock-tests");
const lockActive = fs.existsSync(lockPath);

if (isWriteTool && filePath && lockActive && isTestProtectedPath(filePath)) {
  respond(
    "deny",
    `Tests congelados (.ai-dev-lock-tests activo): no edites '${path.posix.basename(filePath)}'. Corrige el código de producción o pide autorización explícita al usuario.`
  );
}

// 4. Shell guardrails (destructive blocks, secret reads, lock tampering, test mutation, push/prod gates)
if (isShellTool && cmd) {
  const destructiveReason = isDestructiveShellCommand(cmd);
  if (destructiveReason) {
    respond("deny", destructiveReason);
  }

  if (hasShellSecretReference(cmd)) {
    respond("deny", "Bloqueado: no accedas ni expongas archivos de secretos o variables de entorno desde terminal.");
  }

  const lockCheck = checkShellLockTampering(cmd);
  if (lockCheck) {
    respond(lockCheck.decision, lockCheck.reason);
  }

  if (lockActive && hasShellTestMutation(cmd)) {
    respond(
      "deny",
      "Tests congelados (.ai-dev-lock-tests activo): prohibido modificar archivos de test o configuración de tests desde terminal."
    );
  }

  if (/\bgit\s+push\b/i.test(cmd)) {
    respond("ask", "Puerta de publicación: confirma que deseas ejecutar git push.");
  }

  if (
    /\bdeploy\b.*\bprod(uction)?\b/i.test(cmd) ||
    /\b(vercel\s+--prod|wrangler\s+deploy|firebase\s+deploy|fly(?:ctl)?\s+deploy)\b/i.test(cmd)
  ) {
    respond("force_ask", "Puerta de producción: se requiere autorización explícita del usuario antes de desplegar.");
  }
}

pass();
