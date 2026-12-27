import { execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../", import.meta.url));
const reports = path.join(root, "AutoVoice/build/reports/architecture");
const policy = "shared/architecture/android-package-cycles.json";
const variants = ["iflytekDebug", "iflytekRelease", "openDebug", "openRelease"];
const initial = "a0165bb62573674a4ecd8d63f626e8a15e1ff02d";
const git = (...args) => execFileSync("git", args, { cwd: root, encoding: "utf8" }).trim();
const read = file => JSON.parse(fs.readFileSync(file, "utf8"));
const arrow = " -> ";
const own = name => name.startsWith("com.autovoice.");
const packageOf = name => name.slice(0, name.lastIndexOf("."));

function requireFour(table) {
  if (Object.keys(table).length !== 4 || variants.some(v => !Array.isArray(table[v]))) {
    throw Error("Exactly four production variants required");
  }
}

export function checkInputs(manifest, commit, buildId) {
  if (!commit || manifest.commit !== commit) throw Error("Stale commit in Android inputs");
  if (!buildId || manifest.buildId !== buildId) throw Error("Stale buildId in Android inputs");
  requireFour(manifest.variants);
  for (const [variant, rows] of Object.entries(manifest.variants)) {
    if (!rows.some(row => row.module === ":app" && row.sourceSet === variant)) {
      throw Error(variant + " missing app production variant");
    }
    const allowed = new Set(["main", variant, variant.endsWith("Debug") ? "debug" : "release"]);
    for (const {module, task, directory, compiler, sourceSet} of rows) {
      if (!task.startsWith(module + ":compile") || !["java", "kotlin"].includes(compiler)
          || !allowed.has(sourceSet) || !path.isAbsolute(directory) || !fs.statSync(directory).isDirectory()) {
        throw Error(variant + " invalid compiler output: " + task);
      }
    }
  }
}

function adjacency(edges) {
  const graph = new Map();
  for (const edge of edges) {
    const [a,b] = edge.split(arrow);
    if (a === b) continue;
    if (!graph.has(a)) graph.set(a, []);
    graph.get(a).push(b);
  }
  return graph;
}

// A non-self edge is internal to an SCC exactly when its target can reach its source.
function returnPath(graph, from, to) {
  const queue = [[from]], seen = new Set([from]);
  for (const route of queue) {
    for (const next of graph.get(route.at(-1)) ?? []) {
      if (next === to) return [...route, next];
      if (!seen.has(next)) queue.push([...route, next]);
      seen.add(next);
    }
  }
}

export function cyclicEdges(edges) {
  const graph = adjacency(edges);
  const result = new Set();
  for (const [a, targets] of graph) {
    for (const b of targets) if (returnPath(graph, b, a)) result.add(a + arrow + b);
  }
  return result;
}

export function checkCycles(variant, edges, candidate, base, sources = new Map()) {
  const actual = cyclicEdges(edges);
  for (const edge of actual) {
    if (candidate.includes(edge) && base.includes(edge)) continue;
    const [a,b] = edge.split(arrow);
    const cycle = [a, ...returnPath(adjacency(edges), b, a)].join(arrow);
    throw Error(variant + " cycle " + cycle + " from " + sources.get(edge) + ". Remediation: cut " + edge);
  }
  for (const edge of candidate) {
    if (!actual.has(edge)) throw Error(variant + " stale cycle baseline: remove " + edge);
  }
  return [...actual].sort();
}

export function parseClasses(output) {
  const sources = new Map();
  for (const [, from, to, owner] of output.matchAll(/^ +(\S+) +-> +(\S+) +(.+)$/gm)) {
    if (!own(to)) continue;
    if (owner.trim() === "not found") throw Error("Missing owned class " + to + " used by " + from);
    if (own(from) && packageOf(from) !== packageOf(to)) {
      sources.set(packageOf(from) + arrow + packageOf(to), from);
    }
  }
  if (!sources.size) throw Error("empty jdeps class graph");
  return sources;
}

// Only the reviewed pre-A23 commit may lack a baseline. Keep its exact edges
// available so subsequent changes in the same PR can remove them independently.
export function loadBase(commit) {
  if (commit !== initial) return JSON.parse(git("show", commit + ":" + policy));
  const initialEdges = [
    ["app","app.health"], ["app","app.navigation"], ["app","app.ui"],
    ["app.health","app.ui"], ["app.navigation","app"], ["app.ui","app"],
    ["app.ui","app.health"], ["app.ui","app.navigation"],
    ["business","business.adapters"], ["business.adapters","business"],
    ["business.climate","business.vehicle"], ["business.vehicle","business.climate"],
  ].map(pair => pair.map(p => "com.autovoice." + p).join(arrow));
  return Object.fromEntries(variants.map(v => [v, initialEdges]));
}

export function checkPolicy(candidate, base) {
  for (const table of [base, candidate]) {
    requireFour(table);
    for (const [v, edges] of Object.entries(table)) {
      if (new Set(edges).size !== edges.length || edges.some(e =>
        typeof e !== "string" || !/^com\.autovoice\.[\w.]+ -> com\.autovoice\.[\w.]+$/.test(e))) {
        throw Error(v + " invalid cycle baseline");
      }
    }
  }
  for (const v of variants) {
    for (const e of candidate[v]) if (!base[v].includes(e)) throw Error(v + " added cycle permission " + e);
  }
}

const jdeps = (...args) => execFileSync("jdeps", ["-J-Duser.language=en", "-J-Duser.country=US", ...args],
  { encoding: "utf8", maxBuffer: 64 * 1024 * 1024 });

function inspect(rows, resources) {
  const directories = rows.map(row => row.directory);
  for (const directory of directories) {
    if (!fs.readdirSync(directory, { recursive: true }).some(file => file.endsWith(".class"))) {
      throw Error("Empty compiler output " + directory);
    }
  }
  // Include the app's generated R classes, not external runtime JARs. jdeps
  // reports unresolved platform libraries too, so check owned symbols first.
  if (!fs.statSync(resources).isFile()) throw Error("Missing generated R.jar");
  const args = ["-filter:none", "-q", ...directories, resources];
  const sources = parseClasses(jdeps("-verbose:class", ...args));
  const edges = new Set();
  for (const line of jdeps("-verbose:package", ...args).split(/\r?\n/)) {
    const [from, op, to] = line.trim().split(/\s+/);
    if (op === "->" && to && own(from) && own(to) && from !== to) edges.add(from + arrow + to);
  }
  if (!edges.size || edges.size !== sources.size || [...edges].some(edge => !sources.has(edge))) {
    throw Error("Empty or inconsistent jdeps package graph");
  }
  return { sources, edges: [...edges].sort() };
}

function main() {
  const commit = git("rev-parse", "HEAD");
  const target = git("rev-parse", "--verify", "--end-of-options", (process.env.ARCH_GUARD_BASE_REF ?? "origin/dev") + "^{commit}");
  const candidate = read(path.join(root, policy)), base = loadBase(target);
  if (process.argv.includes("--policy")) return checkPolicy(candidate, base);
  if (!/^21\./.test(jdeps("--version"))) throw Error("JDK 21 jdeps required");
  const report = path.join(reports, "android-package-graph.json");
  fs.rmSync(report, { force: true });
  const manifest = read(path.join(reports, "android-class-inputs.json"));
  const buildId = process.env.ARCHITECTURE_BUILD_ID ?? manifest.buildId;
  checkInputs(manifest, commit, buildId);
  const results = {};
  for (const v of variants) {
    try {
      const { sources, edges } = inspect(manifest.variants[v], manifest.resources[v]);
      const packages = new Set(edges.flatMap(edge => edge.split(arrow))).size;
      const cycles = checkCycles(v, edges, candidate[v], base[v], sources);
      results[v] = { packages, edges, cyclicEdges: cycles };
      console.log("[ARCH-GUARD-A23]", v, packages, "packages,", edges.length, "edges,", cycles.length, "cycle edges");
    } catch (error) {
      throw Error(v + ": " + error.message);
    }
  }
  checkPolicy(candidate, base);
  fs.writeFileSync(report, JSON.stringify({ commit, buildId, variants: results }, null, 2) + "\n");
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try { main(); } catch (error) {
    console.error("[ARCH-GUARD-A23]", error.message);
    process.exitCode = 1;
  }
}
