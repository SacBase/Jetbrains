/**
 * Bundles the JetBrains entry point of the SaC language server into a single file.
 *
 * The heavy lifting (diagnostics, hover, definition, formatter, outline extraction) lives in the
 * VS Code extension sources; this script compiles them together with the small JetBrains entry in
 * `src/` so both editors share one implementation.
 *
 * Usage: node build.mjs [--vscode <path to vscode checkout, default ../vendor/vscode>] [--out <output file>]
 */
import * as esbuild from "esbuild";
import * as fs from "node:fs";
import * as path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));

function readArg(name, fallback) {
  const index = process.argv.indexOf(name);
  return index >= 0 && process.argv[index + 1] ? process.argv[index + 1] : fallback;
}

const vscodeDir = path.resolve(readArg("--vscode", process.env.SAC_VSCODE_DIR ?? path.join(here, "..", "vendor", "vscode")));
const outFile = path.resolve(readArg("--out", path.join(here, "out", "server.js")));
const tsconfig = path.join(vscodeDir, "tsconfig.json");

if (!fs.existsSync(path.join(vscodeDir, "src", "lsp-server", "server.ts"))) {
  console.error(`[build] VS Code extension sources not found at ${vscodeDir}`);
  process.exit(1);
}

await esbuild.build({
  entryPoints: [path.join(here, "src", "server.ts")],
  outfile: outFile,
  bundle: true,
  platform: "node",
  target: "node18",
  format: "cjs",
  sourcemap: false,
  tsconfig,
  // Sources under the vscode checkout resolve their npm dependencies from our node_modules.
  nodePaths: [path.join(here, "node_modules")],
  // A few shared modules import `vscode` for types/classes only; give them a tiny stand-in.
  alias: { vscode: path.join(here, "src", "vscodeShim.ts") },
  logLevel: "info",
});

console.log(`[build] Language server bundled to ${outFile}`);
