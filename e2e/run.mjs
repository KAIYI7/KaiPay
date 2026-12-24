// Runs the browser tests against a disposable copy of KaiPay and removes it again. README.md describes the use.
import { spawn, spawnSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { existsSync, mkdirSync, openSync, readdirSync, rmSync, statSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const backend = resolve(here, '../backend');
const frontend = resolve(here, '../frontend');
const project = 'kaipay-e2e';
const installations = ['accounts', 'demo'];
process.chdir(here);
process.env.PLAYWRIGHT_BROWSERS_PATH ??= join(here, '.browsers');
// No text copy of the page beside a failed test: it would hold a password that is still in the form.
process.env.PLAYWRIGHT_NO_COPY_PROMPT = '1';
// After Ctrl+C the running command ends, and the stack is still removed.
let interrupted = false;
process.on('SIGINT', () => { interrupted = true; });

function run(command, args, options = {}) {
  const result = spawnSync(command, args, { stdio: 'inherit', ...options });
  if (result.error) throw result.error;
  return result;
}
function must(command, args, options) {
  if (run(command, args, options).status !== 0) throw new Error(`Failed: ${command} ${args.slice(0, 3).join(' ')}`);
}
const playwright = (...args) => run(process.execPath, [join(here, 'node_modules/@playwright/test/cli.js'), ...args]).status ?? 1;
const compose = (installation, ...args) => ['compose', '--progress', 'quiet', '-p', project, '-f', join(here, 'compose.yaml'), '--profile', installation, ...args];

function removeStack() {
  // Compose wants every variable of the file, even to remove the stack.
  must('docker', compose('*', 'down', '--volumes', '--remove-orphans', '--timeout', '5'),
    { env: { E2E_DB_PASSWORD: 'unused', KAIPAY_JAR: here, ...process.env } });
}

function refuseExistingStack() {
  const existing = spawnSync('docker', ['ps', '-aq', '--filter', `label=com.docker.compose.project=${project}`], { encoding: 'utf8' });
  if (existing.status !== 0) throw new Error('Docker does not answer.');
  if (existing.stdout.trim()) throw new Error('A test stack exists already. If no other run uses it, remove it with "npm test -- clean".');
}

function findJar() {
  const target = join(backend, 'target');
  const changed = (file) => statSync(file).mtimeMs;
  const [jar] = (existsSync(target) ? readdirSync(target) : []).filter((file) => /^KaiPay-.*\.jar$/.test(file))
    .map((file) => join(target, file)).sort((a, b) => changed(b) - changed(a));
  if (!jar) throw new Error('There is no packaged backend. Run "mvnw -DskipTests clean package" in backend/ first.');
  // Folders count too: a deleted file changes only its folder.
  const source = join(backend, 'src/main');
  const newest = Math.max(...[join(backend, 'pom.xml'), ...readdirSync(source, { recursive: true }).map((file) => join(source, file))].map(changed));
  if (changed(jar) < newest) throw new Error('The packaged backend is older than its source. Run "mvnw -DskipTests clean package" in backend/ again.');
  return jar;
}

async function buildPages(installation) {
  const build = spawn(process.execPath, [join(frontend, 'node_modules/vite/bin/vite.js'), 'build', '--logLevel', 'error',
    '--emptyOutDir', '--outDir', join(here, '.pages', installation)],
  { cwd: frontend, stdio: 'inherit', env: { ...process.env, VITE_PUBLIC_DEMO: String(installation === 'demo') } });
  const status = await new Promise((resolve, reject) => build.on('close', resolve).on('error', reject));
  if (status !== 0) throw new Error('The pages could not be built. Was "npm ci" run in frontend/?');
}

function test(installation, jar, args) {
  const environment = { ...process.env, KAIPAY_JAR: jar, E2E_DB_PASSWORD: randomBytes(24).toString('hex') };
  const results = join(here, 'results', installation);
  rmSync(results, { recursive: true, force: true });
  mkdirSync(results, { recursive: true });
  // Again, because building the pages took a while.
  refuseExistingStack();
  let passed = false;
  try {
    must('docker', compose(installation, 'up', '--detach', '--wait', '--quiet-pull'), { env: environment });
    process.env.E2E_INSTALLATION = installation;
    passed = playwright('test', ...args) === 0;
  } finally {
    try {
      if (!passed) {
        const log = openSync(join(results, 'containers.log'), 'w');
        run('docker', compose(installation, 'logs', '--no-color', '--timestamps'), { env: environment, stdio: ['ignore', log, log] });
      }
    } finally {
      removeStack();
    }
  }
  return passed;
}

async function main([first, ...rest]) {
  if (first === 'browsers') return playwright('install', '--only-shell', ...rest);
  if (first === 'clean') return removeStack();
  const chosen = installations.includes(first) ? [first] : installations;
  const args = chosen.length === 1 ? rest : process.argv.slice(2);
  refuseExistingStack();
  const jar = findJar();
  await Promise.all(chosen.map(buildPages));
  let passed = true;
  for (const installation of chosen) {
    // Lets the handler of a Ctrl+C run, which waits while a command runs.
    await new Promise(setImmediate);
    if (interrupted) return 1;
    passed = test(installation, jar, args) && passed;
  }
  return passed ? 0 : 1;
}

try {
  process.exitCode = await main(process.argv.slice(2)) ?? 0;
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
