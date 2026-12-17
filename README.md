> [!NOTE]  
> This repo has been archived because it has been superseded by [SacBase/Devtools](https://github.com/SacBase/Devtools) which merged the [VScode](https://github.com/SacBase/vscode) plugin and the JetBrains plugin into a seperate mono repo with the language server separated out. 


# SaC Language Support for CLion / JetBrains IDEs

JetBrains plugin for [SaC (Single Assignment C)](https://www.sac-home.org), built from the
[SaC VS Code extension](https://github.com/SacBase/vscode), which is included as a git submodule in
`vendor/vscode`. Both editors share the same language server, grammar and docs: nothing is
reimplemented, the plugin bundles them at build time.

![Writing and running a SaC program in CLion](docs/demo.gif)

## Features

| Feature | How |
| --- | --- |
| Syntax highlighting, brackets, comments (`.sac`, `.sac-format`, `.sac-config`) | VS Code TextMate grammar via the bundled TextMate plugin |
| Snippets as Live Templates (`tc` + Tab, `with_gen`, `with_mod`, `with_fold`, `with_gen_block`, `sac_main`, …; Cmd+J lists them) | generated from the extension's `snippets/sac.code-snippets` at build time, with `snippets/sac-overrides.code-snippets` replacing or adding entries (fixed with-loop generators, not upstream yet) |
| sac2c diagnostics (on save, while typing, or off) | language server |
| Completion: locals, functions, structs, typedefs, globals, keywords; struct fields after `.`; a module's symbols inside `use M: { … }` / `import M: { … }`; module names after `use` | language server, `sac2c -libstat` for compiled modules |
| Primitive functions (`_add_SxS_`, `_sel_VxA_`, …): completion once a word starts with `_` (with the argument shape classes and the builtin docs), and their own color, **Primitive function** in Settings → Editor → Color Scheme → SaC (by default the scheme's *Predefined symbol* color; unknown `_names_` keep the grammar's color) | language server (semantic tokens), list generated from sac2c's `prf.def` / `prf_info.mac` |
| `#pragma` completion: typing `#` offers only the pragmas sac2c accepts at that place (top of file, external declarations and types, function definitions, with-loops, generators, blocks, calls), `#pragma ` offers the names, and `wlcomp` / `gpukernel` complete their functions (`Scheduling(Static(), …)`, `GridBlock(1, Gen)`); `#pragma effect` lists global objects | language server, places and names from sac2c's `handle_pragmas` |
| Hover: doc comments, builtin docs, and the type of variables (written, or inferred from literals, constructors and return types) | language server |
| Go to definition: functions (same file and same argument count first), variables, parameters, `objdef` globals, structs, typedefs, Stdlib sources | language server (`sac2c -symbols` when the compiler supports it) |
| Find usages (locals stay within their function) | language server |
| Module names after `use` / `import` and in `Module::f`: go to declaration (a list when several files declare the module) and hover with each module's header comment | language server (workspace and Stdlib sources, `.sac` and `.xsac`) |
| Hover on a call: the doc comments of the overloads it can resolve to. Overloads are ruled out by argument count and, where argument types are known, by the type hierarchy (`int` ⊂ `int[*]`, `int[3]` ⊂ `int[.]` ⊂ `int[+]`) and type patterns (`int[n,n]`, `int[d:shp]`, `int[3:shp]`); current file first, then documented ones, then used modules | language server |
| Import tree: hover and go to declaration only show overloads the file reaches through its `use` / `import` statements (following modules that import and re-export), falling back to all when none is reachable | language server |
| Unused `use` / `import` entries greyed out, with a quick fix to remove them; Alt+Enter on a call to a function the file does not reach offers `use M: { f }` (modules already used first, then project modules, then Stdlib; extends an existing `use M: { … }` list) | language server, `sac2c -libstat` for compiled modules |
| Code lenses above functions: "3 overloads in 2 files" (when there is more than one) and "5 usages"; click to list them | language server |
| Reformat Code (with `.sac-format`) | language server, using the VS Code extension's formatter |
| Structure view, including structs (with fields) and typedefs | language server |
| Spell checking in comments; TODO / FIXME highlighted in comments and listed in the TODO tool window | TextMate plugin (spelling), plugin (comment detection for TODOs) |
| Code folding: function and other brace blocks, whole with-loops (`{ … } : genarray(…)`), block and doc comments, runs of `//` comments, `// region` … `// endregion` | language server |
| SaC run configurations (Run → Edit Configurations → + → SaC): source file, sac2c flags, program arguments, working directory, environment; Run, and Debug with LLDB | `sac2c`; Debug needs Native Debugging Support (bundled with CLion) and the local backend |
| Run and Build (hammer) buttons next to `main` (Run runs or debugs the file's run configuration, creating a temporary one; Build only compiles); a hammer next to Run in the toolbar builds the selected SaC run configuration; Run / Compile SaC file (context menus, Tools → SaC) | `sac2c` with the local, WSL or Docker backend; the sac2c path may be relative to the project root |
| Generate `.sac-format` / `.sac-config` | Tools → SaC |
| sac2c phase viewer: the program as sac2c prints it after any phase, subphase or optimisation cycle pass, in a read-only tab; next / previous phase, diff between phases, save | `sac2c -b<phase>`, phases from `sac2c -h break` (see below) |

### sac2c flags per file

Flags for Run / Compile can live in the file, in the comment block directly above `main`:

```sac
// sac2c: -check tc -noprelude
int main()
{
    return 0;
}
```

A comment line that holds nothing but flags (`// -check sp -b sim:ivs`) counts as well. Lines of
the sac2c test suite (`// SAC_TEST|SAC2C_FLAGS += …`) are picked up too. These flags are
added after the **Extra sac2c arguments** setting; diagnostics do not use them.

These lines complete as you type. Flag names come from `sac2c -h all` of the configured sac2c
(cached per binary), with the help section and first sentence in the list and the whole help text
in Quick Documentation. Values complete too: phases for `-b`, `-printstart` and `-printstop` (from
`sac2c -h break` with the line's other flags, so `-check s` adds `sim:ivs`), the file's functions
for `-printfun`, letters not yet given for `-check`, `-trace`, `-profile` and other masks,
optimisations for `-no` / `-do` (also written onto the flag, `-nocf`), the choices the help lists
(`-mt_bind`, `-specmode`, `-O`, `-d`, …), targets for `-target` and folders for `-I`, `-L`, `-T`.

### Run configurations

A SaC run configuration stores the `.sac` file (absolute or relative to the project root), extra
sac2c flags, program arguments, working directory and environment. Run starts the compiled program;
**Build before run** says when it compiles first: never, only when there is no program yet,
**if source or modules changed** (the default: the `.sac` file, or a module or class library it uses
according to `sac2c -M`, is newer than the program), or always. When Run starts a program older than
its source or modules, the console says so and a balloon offers **Build and run**. Build (the hammer)
recompiles without running. The program and its generated C stay in the output directory (default
`.sac_build/` next to the source file), so Rerun and the debugger can use them.

Debug compiles with `-g` and starts the program under CLion's bundled LLDB. sac2c does not map the
generated C back to `.sac` lines, so breakpoints on `.sac` lines do not stop; you step through the
generated C (`.sac_build/<name>.c`, where you can also set breakpoints), see the stack and inspect
variables, and a crash stops in the debugger.

Settings live in **Settings → Languages & Frameworks → SaC** (node/sac2c paths, backend, extra
arguments, diagnostics mode, formatter options).

### sac2c phase viewer

**Show sac2c Phase Output…** (Find Action, Tools → SaC, the editor's context menu; bind it in
Settings → Keymap) lists the stages from `sac2c -h break` in compile order, grouped by phase. Type
to filter by name or description. A cycle phase (`opt:cyc:cf`) asks for the pass, giving
`-bopt:cyc:cf:2`; the number of passes offered follows `-maxoptcyc` (default 10). The output opens
in a read-only tab named `foo.sac @ opt:cyc:cf:2`, scrolled to the function the caret was in.

The banner above the tab has **Previous** / **Next** (also Ctrl+[ and Ctrl+]), which walk
through the stages in order (cycle phases pass by pass) and keep the same function in view. Hold
Shift and they become **Previous major** / **Next major** (also Ctrl+Shift+[ and Ctrl+Shift+]),
which jump to the first stage of the previous / next major phase; each optimisation cycle counts
as a major phase of its own. The rest of the banner:
**Choose…**; **Regenerate** (ignores the cache); **Diff with previous**; **Diff…**; and **Save**, which
writes `foo.opt_cyc_cf_2.sac` next to the source. **Show Last sac2c Phase Output** reopens the last
chosen phase (remembered per project), and **Compare Two sac2c Phases…** shows any two phases in the
diff viewer.

The phase list comes from `sac2c <flags> -h break` with the file's flags, because the flags decide
which phases run (`-check s` adds `sim:ivs`, for instance). sac2c runs on the saved file with the same flags as Compile (Extra sac2c arguments and the file's
`// sac2c:` flags, without `-b`, `-o` and print options), and writes nothing next to the source.
Results are cached by file contents, flags, sac2c binary and phase, so switching phases is instant;
saving the source runs the phase of an open tab again. The libraries of used modules are not part
of the cache key: use Regenerate after rebuilding one.

IdeaVim leaves tabs that are not backed by a file (like the phase tab) alone by default. To use Vim
motions and `/` search there, add this to `~/.ideavimrc` (editing stays blocked, the tab is read-only):

```vim
set ideaeditor+=main
```

## Requirements

- CLion 2026.3 or another JetBrains IDE of build 263+ (the plugin only uses platform APIs).
- Node.js 18+ on `PATH` (or set its path in the settings) for the language server.
- `sac2c` on `PATH` (or set its path) for diagnostics and compile/run.
  Hover and go-to-definition use `sac2c -symbols` when available; older compilers fall back to
  source-based results (project files, then `Stdlib/src` found next to the project or next to a
  `-L`/`-T` lib folder; functions generated by macros in `.xsac` files are not found).
- A built SaC stdlib that sac2c can find. If it is not registered in `~/.sac2crc`, point sac2c at
  it with **Extra sac2c arguments**: `-L /path/to/Stdlib/lib -T /path/to/Stdlib/lib`.

## Install

Settings → Plugins → ⚙ → **Install Plugin from Disk…** → `build/distributions/sac-jetbrains-<version>.zip`.

## Build

Clone with the submodule:

```bash
git clone --recursive <this repo>
```

In an existing clone, or after the submodule was moved to a newer commit:

```bash
git submodule update --init
```

The build needs Java 25. CLion ships one, so no separate JDK is needed:

```bash
export JAVA_HOME="$HOME/Applications/CLion.app/Contents/jbr/Contents/Home"
```

```bash
./gradlew buildPlugin -PplatformLocalPath="$HOME/Applications/CLion.app"
```

`-PplatformLocalPath` compiles against the installed CLion. Without it, Gradle downloads CLion
2026.3 once. Other useful tasks:

```bash
./gradlew test -PplatformLocalPath="$HOME/Applications/CLion.app"
```

```bash
./gradlew verifyPlugin -PplatformLocalPath="$HOME/Applications/CLion.app"
```

```bash
./gradlew runIde -PplatformLocalPath="$HOME/Applications/CLion.app"
```

Type-check the language server sources (esbuild bundles without checking types):

```bash
npm --prefix language-server run typecheck
```

`npm` and `node` must be on `PATH` for the build, since the language server is bundled with
esbuild. To build against a VS Code extension checkout you are editing instead of the submodule,
pass `-PsacVscodeDir=../vscode`.

### Updating the primitive function list

`language-server/src/primitives.generated.ts` is generated from a sac2c checkout:

```bash
scripts/generate-primitives.py ../sac2c
```

### Updating the VS Code extension

```bash
git -C vendor/vscode pull origin main
```

```bash
git add vendor/vscode
```

Then rebuild and run the tests before committing the new submodule commit.

### Release to the JetBrains Marketplace

Releases are signed, as the Marketplace requires
([plugin signing](https://plugins.jetbrains.com/docs/intellij/plugin-signing.html)). Gradle reads
the secrets only from environment variables: `CERTIFICATE_CHAIN`, `PRIVATE_KEY`,
`PRIVATE_KEY_PASSWORD` and, for uploading, `PUBLISH_TOKEN`. The key and certificate live outside
the repository, in `~/.jetbrains-signing`.

Once, create the key and the self-signed certificate (openssl asks for the passphrase; keep a
backup of the folder):

```bash
scripts/generate-signing-key.sh
```

Optionally store the passphrase and a Marketplace token
([My Tokens](https://plugins.jetbrains.com/author/me/tokens)) in the login keychain, so releases
don't ask for them:

```bash
security add-generic-password -a "$USER" -s jetbrains-plugin-signing -w
```

```bash
security add-generic-password -a "$USER" -s jetbrains-marketplace-token -w
```

For each release:

1. Set `pluginVersion` in `gradle.properties` and describe the release in `CHANGES.html`.
2. Build, sign and check the signature (`scripts/with-signing-env.sh` sets the variables from
   `~/.jetbrains-signing` and the keychain, or asks for the passphrase):

   ```bash
   scripts/with-signing-env.sh ./gradlew verifyPlugin signPlugin verifyPluginSignature -PplatformLocalPath="$HOME/Applications/CLion.app"
   ```

   The signed plugin is `build/distributions/sac-jetbrains-<version>-signed.zip`.
3. Upload it. The first version of a new plugin is uploaded by hand on
   [plugins.jetbrains.com](https://plugins.jetbrains.com/plugin/add); later versions can go up with:

   ```bash
   scripts/with-signing-env.sh ./gradlew publishPlugin -PplatformLocalPath="$HOME/Applications/CLion.app"
   ```

4. Tag the release (`git tag v<version>`) and push the tag.

The certificate is valid for a year (`CERT_DAYS` changes that when generating it). When it
expires, signing fails: move the old files away and run `scripts/generate-signing-key.sh` again.

## Layout

```
vendor/vscode/          git submodule: the SaC VS Code extension (server, grammar, snippets, docs)
language-server/        JetBrains entry point of the language server (TypeScript)
  src/server.ts         upstream server.ts + formatting, documentSymbol, references, completion, fallbacks
  src/sourceModel.ts    regex model of SaC sources (signatures, structs, typedefs, objdefs, use statements)
  src/intelligence.ts   completion, variable types, sac2c -libstat
  src/primitives.ts     primitive functions (prfs): completion and semantic tokens
  src/pragmas.ts        #pragma completion: where pragmas are allowed, their names and wlcomp/gpukernel functions
  src/variables.ts      local variables: definitions, usages, scope
  src/vscodeShim.ts     tiny stand-in for the `vscode` module so shared VS Code code runs in the server
  build.mjs             esbuild bundle of src/ + vendor/vscode/src
src/main/kotlin/        plugin: LSP client descriptor, TextMate bundle provider, settings, actions
  phases/               sac2c phase viewer (-h break parser, cached -b runs, tab, chooser, diff)
  flags/                completion in `// sac2c:` lines (-h all parser, values, documentation)
src/test/kotlin/        headless CLion tests (server start, diagnostics, formatting, hover,
                        definition, structure view, highlighting, compile + run); the stdlib
                        tests use ../Stdlib (or -Dsac.stdlib.dir) and skip when it is not built
```

At build time `prepareSandbox` places `language-server/server.js`, the TextMate bundle
(`textmate/sac`, generated from the extension's `package.json`, grammars and snippets) and the
extension's `docs/` next to the plugin jar.

## Upstream notes

`language-server/src/server.ts` mirrors `vscode/src/lsp-server/server.ts` and adds the capabilities
the VS Code extension implements on the client side (formatting, outline, references, hover and
definition fallbacks). If those move into the upstream server, the JetBrains entry can shrink to
the upstream file, and VS Code would get them over LSP as well.

## License

MIT, see [LICENSE](LICENSE). The plugin bundles code, the grammar, snippets and docs from the
[SaC VS Code extension](https://github.com/SacBase/vscode) (MIT, Luuk Kablan); its license ships in
the plugin under `licenses/`.

## Demo GIF

`docs/demo.gif` (shown in the Marketplace description) is recorded, not drawn:
`scripts/record-demo.sh` starts a sandbox CLion with the plugin and a development-only demo plugin
(`demo/`, never shipped) that types the session, paints each frame of the IDE window to PNG and
joins them with `scripts/frames-to-gif.py` (Pillow). It takes your CLion's theme and license and
needs Stdlib's Array and StdIO built for the sac2c it uses (`SAC2C`, default
`../sac2c/cmake-build-debug/sac2c_d`). `SAC_CHECK` sets the `-check` letters typed into the flags comment (default `sp`, which needs the checks variant of those modules; the current GIF uses `tc`). A CLion window is open for about a minute while it records.

```bash
scripts/record-demo.sh docs/demo.gif
```
