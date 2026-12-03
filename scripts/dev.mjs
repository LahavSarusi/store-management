#!/usr/bin/env node
// One-command launcher for the store server and the Swing client.
//
//   npm run dev                  build what changed, start the server, open one client
//   npm run dev -- --clients 3   open three client windows
//   npm run server               build what changed and run only the server
//   npm run client               build what changed and open one client (server must be running)
//   npm run build                rebuild both jars (skips tests)
//   npm test                     run the unit tests of both projects
//   npm run reset-data           delete the server's data, logs and reports (demo data is re-seeded on next start)
//
// Environment overrides: MVN (path to mvn / mvn.cmd), JAVA_HOME, STORE_PORT (default 5050).
// No npm dependencies: only Node's standard library.

import { spawn, spawnSync } from 'node:child_process';
import { existsSync, readdirSync, rmSync, statSync } from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const SERVER_DIR = path.join(ROOT, 'store-server');
const CLIENT_DIR = path.join(ROOT, 'store-client');
const SERVER_JAR = path.join(SERVER_DIR, 'target', 'store-server.jar');
const CLIENT_JAR = path.join(CLIENT_DIR, 'target', 'store-client.jar');
const PORT = Number(process.env.STORE_PORT || 5050);
const IS_WINDOWS = process.platform === 'win32';

const COLORS = { server: '\x1b[36m', client: '\x1b[35m', build: '\x1b[33m', dev: '\x1b[32m', error: '\x1b[31m' };
const RESET = '\x1b[0m';

function say(tag, message) {
    console.log(`${COLORS[tag] || ''}[${tag}]${RESET} ${message}`);
}

function fail(message) {
    say('error', message);
    process.exit(1);
}

// ---------- tool discovery ----------

function onPath(command) {
    const probe = spawnSync(IS_WINDOWS ? 'where' : 'which', [command], { encoding: 'utf8' });
    return probe.status === 0 ? probe.stdout.split(/\r?\n/)[0].trim() : null;
}

function findMaven() {
    if (process.env.MVN) return process.env.MVN;
    const fromPath = onPath(IS_WINDOWS ? 'mvn.cmd' : 'mvn');
    if (fromPath) return fromPath;
    // Maven bundled with IntelliJ IDEA (any installed version).
    const roots = IS_WINDOWS
        ? ['C:\\Program Files\\JetBrains', path.join(process.env.LOCALAPPDATA || '', 'Programs')]
        : ['/Applications'];
    for (const root of roots) {
        if (!existsSync(root)) continue;
        for (const dir of readdirSync(root).filter(d => /intellij/i.test(d)).sort().reverse()) {
            const base = IS_WINDOWS ? path.join(root, dir) : path.join(root, dir, 'Contents');
            const candidate = path.join(base, 'plugins', 'maven', 'lib', 'maven3', 'bin', IS_WINDOWS ? 'mvn.cmd' : 'mvn');
            if (existsSync(candidate)) return candidate;
        }
    }
    return null;
}

function findJava() {
    const exe = IS_WINDOWS ? 'java.exe' : 'java';
    if (process.env.JAVA_HOME) {
        const candidate = path.join(process.env.JAVA_HOME, 'bin', exe);
        if (existsSync(candidate)) return candidate;
    }
    if (onPath('java')) return 'java';
    if (IS_WINDOWS) {
        const adoptium = 'C:\\Program Files\\Eclipse Adoptium';
        if (existsSync(adoptium)) {
            for (const dir of readdirSync(adoptium).filter(d => d.startsWith('jdk')).sort().reverse()) {
                const candidate = path.join(adoptium, dir, 'bin', exe);
                if (existsSync(candidate)) return candidate;
            }
        }
    }
    return null;
}

// ---------- building ----------

/** Newest modification time of pom.xml and everything under src/main. */
function newestSource(projectDir) {
    let newest = statSync(path.join(projectDir, 'pom.xml')).mtimeMs;
    const walk = dir => {
        for (const entry of readdirSync(dir, { withFileTypes: true })) {
            const full = path.join(dir, entry.name);
            if (entry.isDirectory()) walk(full);
            else newest = Math.max(newest, statSync(full).mtimeMs);
        }
    };
    walk(path.join(projectDir, 'src', 'main'));
    return newest;
}

function isStale(projectDir, jar) {
    return !existsSync(jar) || statSync(jar).mtimeMs < newestSource(projectDir);
}

function runMaven(projectDir, goals) {
    const mvn = findMaven();
    if (!mvn) {
        fail('Maven not found. Install Maven, or set MVN to the full path of mvn / mvn.cmd.');
    }
    say('build', `${path.basename(projectDir)}: mvn ${goals.join(' ')}`);
    // .cmd files can only be started through a shell on Windows; quote the path because it may contain spaces.
    const result = spawnSync(IS_WINDOWS ? `"${mvn}"` : mvn, goals, { cwd: projectDir, stdio: 'inherit', shell: IS_WINDOWS });
    if (result.status !== 0) fail(`Maven failed in ${path.basename(projectDir)}.`);
}

function build(projectDir, jar, force) {
    if (force || isStale(projectDir, jar)) {
        runMaven(projectDir, ['-q', 'package', '-DskipTests']);
    } else {
        say('build', `${path.basename(projectDir)} is up to date`);
    }
}

// ---------- running ----------

function portOpen(port) {
    return new Promise(resolve => {
        const socket = net.connect({ host: '127.0.0.1', port });
        socket.once('connect', () => { socket.destroy(); resolve(true); });
        socket.once('error', () => resolve(false));
    });
}

async function waitForPort(port, child, timeoutMs = 30000) {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
        if (child.exitCode !== null) fail('The server stopped while starting (see the output above).');
        if (await portOpen(port)) return;
        await new Promise(r => setTimeout(r, 300));
    }
    fail(`The server did not open port ${port} within ${timeoutMs / 1000}s.`);
}

const children = new Set();

function start(tag, cwd, args) {
    const java = findJava();
    if (!java) fail('Java not found. Install JDK 17 or newer, or set JAVA_HOME.');
    // cwd + relative jar path: java.exe mangles non-ASCII absolute paths passed from some shells.
    const jvmOptions = [
        // UTF-8 console output (JDK 19+; ignored by older JDKs) so non-English locales print readable text.
        '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8',
        // One short line per server log record: "HH:mm:ss LEVEL message".
        '-Djava.util.logging.SimpleFormatter.format=%1$tT %4$s %5$s%6$s%n',
    ];
    const child = spawn(java, [...jvmOptions, ...args], { cwd, stdio: ['ignore', 'pipe', 'pipe'] });
    children.add(child);
    const prefix = line => line && say(tag, line);
    child.stdout.on('data', d => d.toString().split(/\r?\n/).forEach(prefix));
    child.stderr.on('data', d => d.toString().split(/\r?\n/).forEach(prefix));
    child.on('exit', code => {
        children.delete(child);
        say(tag, `exited (code ${code ?? 'signal'})`);
    });
    return child;
}

function startServer() {
    return start('server', SERVER_DIR, ['-jar', path.join('target', 'store-server.jar'), String(PORT)]);
}

function startClient() {
    return start('client', CLIENT_DIR, ['-jar', path.join('target', 'store-client.jar'), 'localhost', String(PORT)]);
}

function stopAll() {
    for (const child of children) child.kill();
}

process.on('SIGINT', () => { say('dev', 'stopping...'); stopAll(); process.exit(0); });
process.on('SIGTERM', () => { stopAll(); process.exit(0); });

// ---------- commands ----------

function option(name, fallback) {
    const i = process.argv.indexOf(`--${name}`);
    return i > 0 && process.argv[i + 1] ? process.argv[i + 1] : fallback;
}

async function ensureServer() {
    if (await portOpen(PORT)) {
        say('dev', `a server is already listening on port ${PORT}; using it`);
        return null;
    }
    const server = startServer();
    await waitForPort(PORT, server);
    say('server', `listening on port ${PORT}`);
    return server;
}

async function dev() {
    build(SERVER_DIR, SERVER_JAR, false);
    build(CLIENT_DIR, CLIENT_JAR, false);
    const server = await ensureServer();
    const count = Math.max(1, Number(option('clients', 1)));
    const clients = Array.from({ length: count }, startClient);
    say('dev', `${count} client window(s) opening. Close them, or press Ctrl+C here, to stop.`);
    say('dev', 'logins: admin / Admin1234, tlv.manager / Store1234, tlv.cashier / Store1234');
    await Promise.all(clients.map(c => new Promise(r => c.on('exit', r))));
    if (server) {
        say('dev', 'all clients closed; stopping the server');
        server.kill();
    }
}

async function serverOnly() {
    build(SERVER_DIR, SERVER_JAR, false);
    const server = await ensureServer();
    if (server) say('dev', 'press Ctrl+C to stop');
}

async function clientOnly() {
    build(CLIENT_DIR, CLIENT_JAR, false);
    if (!(await portOpen(PORT))) say('dev', `warning: nothing is listening on port ${PORT}; start the server first (npm run server)`);
    startClient();
}

function resetData() {
    for (const dir of ['data', 'logs', 'reports']) {
        rmSync(path.join(SERVER_DIR, dir), { recursive: true, force: true });
    }
    say('dev', 'server data, logs and reports removed; demo data is created again on the next start');
}

const commands = {
    dev,
    server: serverOnly,
    client: clientOnly,
    build: () => { build(SERVER_DIR, SERVER_JAR, true); build(CLIENT_DIR, CLIENT_JAR, true); },
    test: () => { runMaven(SERVER_DIR, ['test']); runMaven(CLIENT_DIR, ['test']); },
    'reset-data': resetData,
};

const command = process.argv[2] || 'dev';
if (!commands[command]) fail(`Unknown command "${command}". Use one of: ${Object.keys(commands).join(', ')}`);
await commands[command]();
