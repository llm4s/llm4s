// Every file the converter writes and every folder it (or build.sh) deletes goes through here. The paths come from the
// command line and from docs/ (redirect_from, asset links), so each is normalised and resolved, symbolic links
// included, and checked against the folder it is meant for before anything touches the disk.
import fs from 'node:fs';
import path from 'node:path';

/** `p` resolved, with the symbolic links of its longest existing ancestor followed: where a write or delete would land. */
export function realResolve(p: string): string {
  const abs = path.resolve(p);
  const rest: string[] = [];
  let dir = abs;
  while (!fs.existsSync(dir)) {
    const parent = path.dirname(dir);
    if (parent === dir) break;
    rest.unshift(path.basename(dir));
    dir = parent;
  }
  return path.join(fs.existsSync(dir) ? fs.realpathSync.native(dir) : dir, ...rest);
}

/** True when `inner` is strictly inside `outer` (not equal to it), both already resolved. */
export function strictlyInside(inner: string, outer: string): boolean {
  const rel = path.relative(outer, inner);
  return rel !== '' && rel !== '..' && !rel.startsWith('..' + path.sep) && !path.isAbsolute(rel);
}

/**
 * Checks the converter's folders before any filesystem work: each output (`out`, `public`, `data`) strictly inside
 * `root`, and no two of them or the source equal or containing one another, so a cleanup can never reach docs/ or
 * another output. Returns the problems; empty when the paths are safe.
 */
export function checkPaths(root: string, src: string, outputs: Record<string, string>): string[] {
  const realRoot = realResolve(root);
  const all: Array<[string, string]> = [['src', realResolve(src)], ...Object.entries(outputs).map(([k, v]): [string, string] => [k, realResolve(v)])];
  const errors: string[] = [];
  for (const [name, p] of all.slice(1)) {
    if (!strictlyInside(p, realRoot)) errors.push(`--${name} ${p} is not strictly inside the output root ${realRoot}`);
  }
  for (let i = 0; i < all.length; i++) {
    for (let j = i + 1; j < all.length; j++) {
      const [a, pa] = all[i];
      const [b, pb] = all[j];
      if (pa === pb) errors.push(`--${a} and --${b} are the same folder: ${pa}`);
      else if (strictlyInside(pa, pb)) errors.push(`--${a} ${pa} is inside --${b} ${pb}`);
      else if (strictlyInside(pb, pa)) errors.push(`--${b} ${pb} is inside --${a} ${pa}`);
    }
  }
  return errors;
}

/** Deletes `target` (recursively) only when it resolves strictly inside `allowedRoot`; throws otherwise. */
export function safeRemove(target: string, allowedRoot: string): void {
  const t = realResolve(target);
  const root = realResolve(allowedRoot);
  if (!strictlyInside(t, root)) throw new Error(`refusing to delete ${t}: not strictly inside ${root}`);
  fs.rmSync(t, { recursive: true, force: true });
}

/**
 * Where `rel` lands under `root`, after normalising (`..`, `.`, repeated slashes) and resolving: an error when it is
 * `root` itself, outside it, or in one of the `reserved` top-level folders (compared without case, as macOS does).
 */
export function safeDest(root: string, rel: string, reserved: string[] = []): { path: string } | { error: string } {
  const top = realResolve(root);
  const dest = realResolve(path.resolve(top, rel.replace(/^[\\/]+/, '')));
  if (!strictlyInside(dest, top)) return { error: `${rel} resolves outside ${root}` };
  const first = path.relative(top, dest).split(path.sep)[0].toLowerCase();
  const hit = reserved.find((r) => r.toLowerCase() === first);
  return hit ? { error: `${rel} resolves into the reserved ${hit}/ of ${root}` } : { path: dest };
}

/** Writes `rel` under `root` (a string, or a copy of the file `from`), checked by safeDest. Returns the error, if any. */
export function safeWrite(root: string, rel: string, content: string | { from: string }, reserved: string[] = []): string | null {
  const d = safeDest(root, rel, reserved);
  if ('error' in d) return d.error;
  fs.mkdirSync(path.dirname(d.path), { recursive: true });
  if (typeof content === 'string') fs.writeFileSync(d.path, content);
  else fs.copyFileSync(content.from, d.path);
  return null;
}
