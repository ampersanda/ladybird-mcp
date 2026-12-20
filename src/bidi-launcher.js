#!/usr/bin/env node
// Looks like a Firefox executable to Playwright and Puppeteer: takes the same flags, prints the same
// "WebDriver BiDi listening on" line, and serves BiDi from a Ladybird it starts itself.
import { randomUUID } from 'node:crypto';
import { parseArgs } from 'node:util';
import { WebSocketServer } from 'ws';
import { Session } from './session.js';
import { translate } from './translate.js';

const { values } = parseArgs({
  strict: false,
  allowPositionals: true,
  // Firefox flags may have one dash; parseArgs wants two.
  args: process.argv.slice(2).map(arg => (/^-[a-z]{2}/.test(arg) ? `-${arg}` : arg)),
  options: {
    headless: { type: 'boolean' },
    profile: { type: 'string' },
    'remote-debugging-port': { type: 'string' },
  },
});

const session = await Session.launch({ headless: Boolean(values.headless), profilePath: values.profile });

const shutdown = async () => {
  await session.close();
  process.exit(0);
};
session.once('close', () => process.exit(0));
process.on('SIGINT', shutdown).on('SIGTERM', shutdown).on('SIGHUP', shutdown);

// Whoever can open this socket controls the browser. The random path keeps out other local users,
// and refusing an Origin header keeps out web pages.
const path = `/${randomUUID()}`;
const server = new WebSocketServer({
  host: '127.0.0.1',
  port: Number(values['remote-debugging-port'] ?? 0),
  maxPayload: 256 * 1024 * 1024,
  verifyClient: ({ req }) => !req.headers.origin && req.url === `${path}/session`,
});

server.on('connection', socket => {
  const client = translate(session, message => socket.send(JSON.stringify(message)));
  socket.on('message', async data => {
    const { id, method, params } = JSON.parse(data);
    try {
      client.reply({ type: 'success', id, result: await client.handle(method, params) });
    } catch (error) {
      client.reply({ type: 'error', id, error: error.code ?? 'unknown error', message: error.detail ?? error.message });
    }
    if (method === 'browser.close' || method === 'session.end') await shutdown();
  });
  socket.on('close', shutdown);
});

server.on('listening', () => {
  console.error(`WebDriver BiDi listening on ws://127.0.0.1:${server.address().port}${path}`);
});
