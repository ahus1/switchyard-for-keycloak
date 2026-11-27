// Asks which deck to present or export, and runs Slidev on it.
// Usage: node deck.mjs [export] [<deck>] [<Slidev options>], for example `npm start`, `npm start -- pitch --port 3031`
// or `npm run export -- conference --dark`.
import { spawnSync } from 'node:child_process';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { dirname } from 'node:path';
import { createInterface } from 'node:readline/promises';
import { fileURLToPath } from 'node:url';

process.chdir(dirname(fileURLToPath(import.meta.url)));
const windows = process.platform === 'win32';

const decks = readdirSync('.')
  .filter((file) => file.endsWith('.md') && !['README.md', 'LICENSE.md'].includes(file))
  .map((file) => ({
    name: file.slice(0, -3),
    title: readFileSync(file, 'utf8').match(/^title:\s*(.+)$/m)?.[1] ?? '',
  }))
  .sort((a, b) => a.name.localeCompare(b.name));

let args = process.argv.slice(2);
const exporting = args[0] === 'export';
if (exporting) {
  args = args.slice(1);
}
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
  const answer = (await prompt.question(`Which deck to ${exporting ? 'export' : 'present'}? `)).trim();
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
const dark = exporting && args.includes('--dark');
const slidev = exporting
  ? ['export', `${deck.name}.md`, '--output', `dist/${deck.name}${dark ? '-dark' : ''}.pdf`, ...args]
  : [`${deck.name}.md`, ...args];
process.exit(run('npx', ['slidev', ...slidev]));
