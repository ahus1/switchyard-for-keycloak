// Asks which deck to present, export or build, and runs Slidev on it.
// Usage: node deck.mjs [export|build] [<deck>] [<Slidev options>], for example `npm start`, `npm start -- pitch --port 3031`
// or `npm run export -- conference --dark`.
// The export is dist/switchyard-<deck>-<title>.pdf, the build dist/<deck>/; both show the version in the footer (R-SLD-16).
import { spawnSync } from 'node:child_process';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { dirname } from 'node:path';
import { createInterface } from 'node:readline/promises';
import { fileURLToPath } from 'node:url';

process.chdir(dirname(fileURLToPath(import.meta.url)));
const windows = process.platform === 'win32';

const git = (...gitArgs) => {
  const result = spawnSync('git', gitArgs, { encoding: 'utf8' });
  return result.status === 0 ? result.stdout.trim() : '';
};
// the date and commit of the slides' last change, so a shared PDF tells which version it is
const version = git('log', '-1', '--format=%cs %h', '--', '.') || 'unknown version';
process.env.VITE_SWITCHYARD_SLIDES_VERSION = git('status', '--porcelain', '--', '.') ? `${version} (modified)` : version;
const slug = (text) =>
  text.normalize('NFKD').toLowerCase().replace(/['\u2019]/g, '').replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '');

const decks = readdirSync('.')
  .filter((file) => file.endsWith('.md') && !['README.md', 'LICENSE.md'].includes(file))
  .map((file) => ({
    name: file.slice(0, -3),
    title: readFileSync(file, 'utf8').match(/^title:\s*(.+)$/m)?.[1] ?? '',
  }))
  .sort((a, b) => a.name.localeCompare(b.name));

let args = process.argv.slice(2);
const mode = ['export', 'build'].includes(args[0]) ? args.shift() : 'present';
let deck = decks.find((d) => d.name === args[0]?.replace(/\.md$/, ''));
if (deck) {
  args = args.slice(1);
} else if (args[0] && !args[0].startsWith('-')) {
  console.error(`No deck ${args[0]}; the decks are ${decks.map((d) => d.name).join(', ')}.`);
  process.exit(1);
}

if (!deck) {
  decks.forEach((d, i) => console.log(`${i + 1}) ${d.name.padEnd(16)} ${d.title}`));
  const prompt = createInterface({ input: process.stdin, output: process.stdout });
  const answer = (await prompt.question(`Which deck to ${mode}? `)).trim();
  prompt.close();
  deck = decks[Number(answer) - 1] ?? decks.find((d) => d.name === answer);
  if (!deck) {
    console.error(`No deck ${answer}.`);
    process.exit(1);
  }
}

const run = (command, commandArgs) =>
  spawnSync(command, commandArgs, { stdio: 'inherit', shell: windows }).status ?? 1;

if (!existsSync('node_modules')) {
  const status = run('npm', ['ci']);
  if (status !== 0) {
    process.exit(status);
  }
}
const pdf = `dist/switchyard-${deck.name}-${slug(deck.title)}${args.includes('--dark') ? '-dark' : ''}.pdf`;
const option = (name) => {
  const index = args.findLastIndex(arg => arg === name || arg.startsWith(`${name}=`));
  return index < 0 ? undefined : args[index] === name ? args[index + 1] : args[index].slice(name.length + 1);
};
const base = option('--base') ?? './';
const router = option('--router-mode') === undefined && !/^(?:\/|https?:\/\/)/i.test(base)
  ? ['--router-mode', 'hash']
  : [];
const slidev = {
  present: [`${deck.name}.md`, ...args],
  export: ['export', `${deck.name}.md`, '--output', pdf, ...args],
  build: [
    'build', `${deck.name}.md`,
    ...(option('--out') === undefined ? ['--out', `dist/${deck.name}`] : []),
    ...(option('--base') === undefined ? ['--base', './'] : []),
    ...router, ...args,
  ],
}[mode];
process.exit(run('npx', ['slidev', ...slidev]));
