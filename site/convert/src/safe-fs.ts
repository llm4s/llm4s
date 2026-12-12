// Every file the converter writes and every folder it (or build.sh) deletes goes through here. The paths come from the
// command line and from docs/ (redirect_from, asset links), so each is normalised and resolved, symbolic links
// included, and checked against the folder it is meant for before anything touches the disk.
import fs from 'node:fs';
import path from 'node:path';

/** The entry at `p` itself, a symbolic link included (dangling or not), or null when there is none. */
function lstatOrNull(p: string): fs.Stats | null {
  return fs.lstatSync(p, { throwIfNoEntry: false }) ?? null;
}

/**
 * `p` resolved, every symbolic link in it followed, dangling ones included (a dangling link is where a write would
 * land, not a missing name): where a write or delete through `p` would end up.
 */
export function realResolve(p: string, depth = 0): string {
  const abs = path.resolve(p);
  const rest: string[] = [];
  let dir = abs;
  while (!lstatOrNull(dir)) {
    const parent = path.dirname(dir);
    if (parent === dir) break;
    rest.unshift(path.basename(dir));
    dir = parent;
  }
  let real = dir;
  try {
    real = fs.realpathSync.native(dir);
  } catch {
    // A dangling link (or a chain ending in one): follow it by hand.
    const st = lstatOrNull(dir);
    if (st?.isSymbolicLink() && depth < 40) real = realResolve(path.resolve(path.dirname(dir), fs.readlinkSync(dir)), depth + 1);
  }
  return path.join(real, ...rest);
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

/**
 * Deletes the entry `target` only when it lies strictly inside `allowedRoot` (its parent folders resolved, links
 * followed). The entry itself is never followed: a symbolic link is unlinked, never recursed through, so a link to
 * public/site/ or outside the root takes nothing with it. Throws when the entry is not inside the root.
 */
export function safeRemove(target: string, allowedRoot: string): void {
  const abs = path.resolve(target);
  const entry = path.join(realResolve(path.dirname(abs)), path.basename(abs));
  const root = realResolve(allowedRoot);
  if (!strictlyInside(entry, root)) throw new Error(`refusing to delete ${entry}: not strictly inside ${root}`);
  const st = lstatOrNull(entry);
  if (!st) return;
  if (st.isSymbolicLink()) fs.unlinkSync(entry);
  else fs.rmSync(entry, { recursive: true, force: true });
}

/**
 * Where `rel` lands under `root`, after normalising (`..`, `.`, repeated slashes): an error when it is `root` itself,
 * outside it, in one of the `reserved` top-level folders (compared without case, as macOS does), or reached through a
 * symbolic link, dangling or not. The converter never writes through a link.
 */
export function safeDest(root: string, rel: string, reserved: string[] = []): { path: string } | { error: string } {
  const top = realResolve(root);
  const dest = path.resolve(top, rel.replace(/^[\\/]+/, ''));
  if (!strictlyInside(dest, top)) return { error: `${rel} resolves outside ${root}` };
  const parts = path.relative(top, dest).split(path.sep);
  const hit = reserved.find((r) => r.toLowerCase() === parts[0].toLowerCase());
  if (hit) return { error: `${rel} resolves into the reserved ${hit}/ of ${root}` };
  let cur = top;
  for (const part of parts) {
    cur = path.join(cur, part);
    const st = lstatOrNull(cur);
    if (!st) break;
    if (st.isSymbolicLink()) return { error: `${rel} goes through the symbolic link ${cur}` };
  }
  return { path: dest };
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
