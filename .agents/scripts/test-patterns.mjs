/**
 * test-patterns.mjs — Shared path & shell detection rules (0 dependencies).
 * Single source of truth for guard-pretool.mjs, verificar-cierre.mjs, and git hooks.
 */
import fs from "node:fs";
import path from "node:path";

export function normalizePath(p) {
  return String(p || "")
    .replace(/\\/g, "/")
    .replace(/^\.\//, "")
    .trim();
}

export function findRepoRoot(startDir) {
  let dir = path.resolve(startDir || process.cwd());
  while (true) {
    if (fs.existsSync(path.join(dir, ".git"))) return dir;
    const parent = path.dirname(dir);
    if (parent === dir) return path.resolve(startDir || process.cwd());
    dir = parent;
  }
}

export function isLockFilePath(filePath) {
  const norm = normalizePath(filePath);
  return path.posix.basename(norm).toLowerCase() === ".ai-dev-lock-tests";
}

export function isSecretPath(filePath) {
  const norm = normalizePath(filePath);
  if (!norm) return false;
  const base = path.posix.basename(norm).toLowerCase();

  // Public SSH keys (.pub) are not secrets
  if (/\.pub$/i.test(base)) return false;

  const isEnvSecret =
    /^\.env(\..+)?$/i.test(base) &&
    !/^\.env\.(example|sample|template|dist)$/i.test(base);

  const isSecretDir = /(^|\/)(secrets|credentials|\.ssh|\.aws|\.gnupg)(\/|$)/i.test(norm);
  const isPrivateKeyExt = /\.(pem|key|p12|pfx|jks|keystore)$/i.test(base);
  const isPrivateSshKey = /^id_(rsa|ed25519|ecdsa|dsa)$/i.test(base);

  return isEnvSecret || isSecretDir || isPrivateKeyExt || isPrivateSshKey;
}

export function isTestFile(filePath) {
  const norm = normalizePath(filePath);
  if (!norm) return false;
  const base = path.posix.basename(norm);

  if (/\.(test|spec)\.[a-z0-9]+$/i.test(base)) return true;
  if (/^test_[^/]+\.py$/i.test(base)) return true;
  if (/_(test|spec)\.(go|py|rs|rb|ts|tsx|js|jsx|mjs|cjs|dart)$/i.test(base)) return true;
  if (/(Test|Spec)\.(java|kt|kts|cs|php|swift|scala)$/i.test(base)) return true;
  if (/(^|\/)(__tests__|__snapshots__|tests?|specs?|e2e|cypress|playwright)\//i.test(norm)) return true;

  return false;
}

export function isTestConfigFile(filePath) {
  const norm = normalizePath(filePath);
  if (!norm) return false;
  const base = path.posix.basename(norm).toLowerCase();
  return /^(vitest|jest|playwright|cypress|karma|ava)\.config\.[a-z0-9]+$/i.test(base) ||
    /^(\.mocharc(\.[a-z0-9]+)?|pytest\.ini|conftest\.py|phpunit\.xml(\.dist)?)$/i.test(base);
}

export function isTestProtectedPath(filePath) {
  return isTestFile(filePath) || isTestConfigFile(filePath);
}

export function hasShellSecretReference(cmd) {
  const s = String(cmd || "");
  if (!s) return false;

  // Match .env or .env.<anything> except .env.example / .env.sample / .env.template / .env.dist
  const envTokenRe = /(?:^|[\s"'`(=:/\\])(\.env(?:\.[A-Za-z0-9_-]+)?)(?=$|[\s"'`),;:|&<>])/gi;
  for (const m of s.matchAll(envTokenRe)) {
    const token = m[1].toLowerCase();
    if (!/^\.env\.(example|sample|template|dist)$/i.test(token)) {
      return true;
    }
  }

  // Private keys, credential folders, SSH keys
  if (/(?:^|[\s"'`(=:/\\])([^/\s"'`]+\.(pem|key|p12|pfx|jks)|id_(rsa|ed25519|ecdsa|dsa))(?=$|[\s"'`),;:|&<>])/i.test(s)) {
    return true;
  }
  if (/(?:^|[\s"'`(=])(\.ssh|\.aws|\.gnupg|secrets|credentials)[/\\]/i.test(s)) {
    return true;
  }

  // Dumping all environment variables
  if (/(?:^|[;&|]\s*)(printenv|env\s*($|[|;&>])|get-childitem\s+env:|gci\s+env:|dir\s+env:|ls\s+env:)/i.test(s)) {
    return true;
  }

  return false;
}

export function checkShellLockTampering(cmd) {
  const s = String(cmd || "");
  if (!s) return null;

  if (/ai-dev-lock\.mjs\s+off\b/i.test(s)) {
    return {
      decision: "ask",
      reason: "Desbloqueo de tests (.ai-dev-lock-tests): confirma que la implementación terminó antes de liberar el candado.",
    };
  }
  if (/ai-dev-lock\.mjs\s+(on|status)\b/i.test(s)) {
    return null;
  }
  if (/\.ai-dev-lock-tests\b/i.test(s)) {
    return {
      decision: "deny",
      reason: "Bloqueado: no manipules .ai-dev-lock-tests directamente. Usa ai-dev-lock.mjs.",
    };
  }
  return null;
}

export function hasShellTestMutation(cmd) {
  const s = String(cmd || "");
  if (!s) return false;

  // Extract candidate file-like tokens from command
  const tokens = s.match(/[A-Za-z0-9_./\\-]+\.[A-Za-z0-9]+|[A-Za-z0-9_./\\-]*\/[A-Za-z0-9_./\\-]+/g) || [];
  const touchesTestPath = tokens.some((tok) => isTestProtectedPath(tok));
  if (!touchesTestPath) return false;

  // Allow read-only test runners if no mutation operator is present
  const hasMutationOp =
    /(^|[^0-9])>>?(?!\s*&)/.test(s) ||
    /\b(sed\s+-i|perl\s+-[a-z]*i|rm|del|erase|mv|move|cp|copy|truncate|tee|touch|chmod|remove-item|set-content|add-content|out-file|clear-content|sc|ac|ri|mi)\b/i.test(s) ||
    /\bgit\s+(checkout|restore|rm|mv|reset)\b/i.test(s) ||
    /\b(writeFileSync|writeFile|appendFile|unlinkSync|rmSync|fs\.write|open\([^)]*['"][wa])/i.test(s);

  return hasMutationOp;
}

export function isDestructiveShellCommand(cmd) {
  const s = String(cmd || "");
  if (!s) return null;

  // Forced git push: standalone -f / --force / --force-with-lease / --force-if-includes OR +refspec
  if (/\bgit\s+push\b/i.test(s)) {
    if (/(?:^|\s)(--force(?:-with-lease|-if-includes)?|-f)(?=\s|$|=)/i.test(s)) {
      return "Bloqueado: git push forzado prohibido por política de seguridad.";
    }
    if (/\bgit\s+push\b(?:\s+(?:-[a-zA-Z0-9-]+))*?(?:\s+[^\s]+)?\s+\+[^\s]+/i.test(s)) {
      return "Bloqueado: git push forzado por refspec (+rama) prohibido por política de seguridad.";
    }
  }

  // git reset --hard or git clean -f*
  if (/\bgit\s+reset\s+--hard\b/i.test(s)) {
    return "Bloqueado: git reset --hard es destructivo y requiere ejecución manual del usuario.";
  }
  if (/\bgit\s+clean\b/i.test(s) && /(?:^|\s)-[a-z]*f/i.test(s)) {
    return "Bloqueado: git clean forzado puede borrar archivos sin respaldo.";
  }

  // Unix rm with recursive + force flags in any order targeting dangerous roots/wildcards
  if (/\brm\b/i.test(s)) {
    const hasRecursive = /(?:^|\s)(-[a-zA-Z]*[rR][a-zA-Z]*|--recursive)(?=\s|$)/.test(s);
    const hasForce = /(?:^|\s)(-[a-zA-Z]*f[a-zA-Z]*|--force)(?=\s|$)/.test(s);
    const dangerousTarget = /(?:^|\s)(\/\*?|\~(?:\/\*?)?|\$HOME(?:\/\*?)?|\*|\.\.\/?|[A-Za-z]:\\?)(?=\s|$|[;&|])/.test(s);
    if (hasRecursive && hasForce && dangerousTarget) {
      return "Bloqueado: comando rm recursivo destructivo detectado.";
    }
  }

  // PowerShell Remove-Item / ri / del with -Recurse and -Force targeting root/home/wildcard
  if (/\b(remove-item|ri|del|erase)\b/i.test(s) && /-recurse\b/i.test(s) && /-force\b/i.test(s)) {
    const dangerousPsTarget = /(?:^|\s)(['"]?[A-Za-z]:\\?['"]?|\/|\~|\*|\$HOME|\$env:USERPROFILE)(?=\s|$|[;&|])/i.test(s);
    if (dangerousPsTarget) {
      return "Bloqueado: Remove-Item -Recurse -Force destructivo detectado.";
    }
  }

  return null;
}
