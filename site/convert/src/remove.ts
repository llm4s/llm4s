// node convert/src/remove.ts <target> <allowed root>
//
// build.sh's only way to delete a folder: safeRemove, which refuses a target not strictly inside the allowed root.
import { safeRemove } from './safe-fs.ts';

const [target, root] = process.argv.slice(2);
if (!target || !root) {
  process.stderr.write('usage: node convert/src/remove.ts <target> <allowed root>\n');
  process.exit(2);
}
try {
  safeRemove(target, root);
} catch (e) {
  process.stderr.write(`build.sh: ${(e as Error).message}\n`);
  process.exit(2);
}
