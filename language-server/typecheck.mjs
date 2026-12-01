/**
 * Type-checks the JetBrains server sources. The shared VS Code sources are compiled along (they are
 * imported), but their errors about the real `vscode` API are expected here and not reported.
 */
import { execFileSync } from "node:child_process";
import * as path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
let output = "";
try {
  output = execFileSync(process.execPath, [path.join(here, "node_modules", "typescript", "bin", "tsc"), "-p", here], { encoding: "utf8" });
} catch (error) {
  output = String(error.stdout ?? "");
}

const own = output.split("\n").filter((line) => line.startsWith("src/"));
if (own.length > 0) {
  console.error(own.join("\n"));
  process.exit(1);
}
console.log("[typecheck] src/ is clean");
