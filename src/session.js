// One Ladybird browser, driven through the `ladybird-driver` binary that ships with it.
//
// WebDriver BiDi does most of the work. `send()` fills in the BiDi commands Ladybird does not
// implement yet (cookies, dialogs, file inputs) with WebDriver Classic on the same session,
// so callers can speak plain BiDi.
import { spawn } from 'node:child_process';
import { EventEmitter, once } from 'node:events';
import { accessSync, constants } from 'node:fs';
import { homedir } from 'node:os';
import { delimiter, join } from 'node:path';

const START_TIMEOUT = 30_000;
const DIALOG_POLL = 100;

/** Commands that do not return while the page has a dialog open. */
const BLOCKED_BY_DIALOG = new Set([
  'input.performActions',
  'script.evaluate',
  'script.callFunction',
  'browsingContext.navigate',
  'browsingContext.reload',
  'browsingContext.traverseHistory',
  'browsingContext.close',
  'browsingContext.captureScreenshot',
]);

export class LadybirdError extends Error {
  constructor(code, message) {
    super(`${code}: ${message}`);
    this.code = code;
    this.detail = message;
  }
}

export function findDriver(explicit = process.env.LADYBIRD_DRIVER) {
  if (explicit) return explicit;
  const app = 'Ladybird.app/Contents/MacOS/ladybird-driver';
  const candidates = [
    join('/Applications', app),
    join(homedir(), 'Applications', app),
    ...(process.env.PATH ?? '').split(delimiter).map(dir => join(dir, 'ladybird-driver')),
  ];
  const found = candidates.find(path => {
    try {
      accessSync(path, constants.X_OK);
      return true;
    } catch {
      return false;
    }
  });
  if (found) return found;
  throw new Error('ladybird-driver not found. Install Ladybird, or set LADYBIRD_DRIVER (or --driver) to its path.');
}

/**
 * Emits every BiDi event under its method name, `event` for all of them, and `close` once.
 */
export class Session extends EventEmitter {
  #driver;
  #base;
  #ws;
  #nextId = 0;
  #pending = new Map();
  #classicQueue = Promise.resolve();
  #closing;
  #killDriver = () => this.#driver?.kill();
  /** The open dialog, if one has been seen: { context, message }. */
  dialog = null;

  static async launch({ driver, headless = true, profile, profilePath } = {}) {
    const session = new Session();
    try {
      await session.#start({ driver, headless, profile, profilePath });
    } catch (error) {
      await session.close();
      throw error;
    }
    return session;
  }

  async #start({ driver, headless, profile, profilePath }) {
    const args = ['--port', '0'];
    if (headless) args.push('--headless');
    if (profile) args.push('--profile', profile);
    if (profilePath) args.push('--profile-path', profilePath);
    this.#driver = spawn(findDriver(driver), args, { stdio: ['ignore', 'pipe', 'pipe'] });
    process.once('exit', this.#killDriver);

    const port = await new Promise((resolve, reject) => {
      let log = '';
      const onData = chunk => {
        log += chunk;
        const match = log.match(/Listening on \S+:(\d+)/);
        if (match) resolve(match[1]);
      };
      this.#driver.stdout.on('data', onData);
      this.#driver.stderr.on('data', onData);
      this.#driver.once('error', reject);
      this.#driver.once('exit', code => reject(new Error(`ladybird-driver exited with code ${code}\n${log}`)));
      setTimeout(() => reject(new Error(`ladybird-driver did not start\n${log}`)), START_TIMEOUT).unref();
    });
    this.#driver.once('exit', () => this.close());

    this.#base = `http://127.0.0.1:${port}/session`;
    const { sessionId, capabilities } = await this.#request('POST', '', {
      capabilities: {
        alwaysMatch: { webSocketUrl: true, 'ladybird:headless': headless, unhandledPromptBehavior: 'ignore' },
      },
    });
    this.#base += `/${sessionId}`;
    this.id = sessionId;
    this.capabilities = capabilities;

    this.#ws = new WebSocket(capabilities.webSocketUrl);
    await new Promise((resolve, reject) => {
      this.#ws.onopen = resolve;
      this.#ws.onerror = () => reject(new Error('Could not open the BiDi connection'));
    });
    this.#ws.onmessage = event => this.#receive(JSON.parse(event.data));
    this.#ws.onclose = () => this.close();
  }

  #receive(message) {
    if (message.type === 'event') {
      this.emit(message.method, message.params);
      this.emit('event', message);
      return;
    }
    const pending = this.#pending.get(message.id);
    if (!pending) return;
    this.#pending.delete(message.id);
    if (message.type === 'error') pending.reject(new LadybirdError(message.error, message.message));
    else pending.resolve(message.result);
  }

  emitEvent(method, params) {
    this.#receive({ type: 'event', method, params });
  }

  /** Sends a BiDi command, falling back to WebDriver Classic where Ladybird has no BiDi support. */
  send(method, params = {}) {
    if (Object.hasOwn(polyfills, method)) return polyfills[method](this, params);
    if (this.#closing) return Promise.reject(new LadybirdError('session closed', 'Ladybird is not running'));
    const id = ++this.#nextId;
    const result = new Promise((resolve, reject) => this.#pending.set(id, { resolve, reject }));
    this.#ws.send(JSON.stringify({ id, method, params }));
    if (BLOCKED_BY_DIALOG.has(method)) this.#watchForDialog(id, params.context ?? params.target?.context);
    return result;
  }

  // Ladybird accepts a subscription to browsingContext.userPromptOpened but never sends the event.
  // A command that stays pending is the sign of a dialog, so look for one until it returns.
  async #watchForDialog(id, context) {
    while (true) {
      await new Promise(resolve => setTimeout(resolve, DIALOG_POLL));
      if (!this.#pending.has(id) || this.dialog) return;
      const top = await this.topLevel(context).catch(() => undefined);
      const message = await this.classic('GET', '/alert/text', undefined, top).catch(() => undefined);
      if (message === undefined || this.dialog || !this.#pending.has(id)) continue;
      this.dialog = { context: top ?? context, message };
      // ponytail: Classic does not say which kind of dialog it is, so all are reported as "alert".
      this.emitEvent('browsingContext.userPromptOpened', { ...this.dialog, type: 'alert', handler: 'ignore' });
      return;
    }
  }

  /** The tab that holds a frame. */
  async topLevel(context) {
    if (!context) return undefined;
    const { contexts } = await this.send('browsingContext.getTree');
    const contains = node => node.context === context || node.children?.some(contains);
    return contexts.find(contains)?.context;
  }

  /** Runs a WebDriver Classic command, in the given tab if there is one. */
  classic(method, path, body, tab) {
    // Classic has one "current window" per session, so switching to it and using it must not interleave.
    const run = this.#classicQueue.then(async () => {
      if (tab) await this.#request('POST', '/window', { handle: tab });
      return this.#request(method, path, body);
    });
    this.#classicQueue = run.catch(() => {});
    return run;
  }

  async #request(method, path, body) {
    const response = await fetch(this.#base + path, {
      method,
      headers: body ? { 'content-type': 'application/json' } : {},
      body: body && JSON.stringify(body),
    });
    const { value } = await response.json();
    if (!response.ok) throw new LadybirdError(value?.error ?? 'unknown error', value?.message ?? '');
    return value;
  }

  close() {
    return (this.#closing ??= this.#stop());
  }

  async #stop() {
    for (const { reject } of this.#pending.values()) reject(new LadybirdError('session closed', 'Ladybird closed'));
    this.#pending.clear();
    if (this.id) {
      await fetch(this.#base, { method: 'DELETE', signal: AbortSignal.timeout(3000) }).catch(() => {});
    }
    this.#ws?.close();
    if (this.#driver?.pid && this.#driver.exitCode === null && this.#driver.signalCode === null) {
      const exited = once(this.#driver, 'exit', { signal: AbortSignal.timeout(2000) }).catch(() => {});
      this.#killDriver();
      await exited;
    }
    process.off('exit', this.#killDriver);
    this.emit('close');
  }
}

export const toBidiCookie = cookie => ({
  name: cookie.name,
  value: { type: 'string', value: cookie.value },
  domain: cookie.domain,
  path: cookie.path,
  httpOnly: cookie.httpOnly,
  secure: cookie.secure,
  sameSite: (cookie.sameSite ?? 'none').toLowerCase(),
  expiry: cookie.expiry,
  size: cookie.name.length + cookie.value.length,
});

/** Cookies of every open tab. Classic only exposes those the tab's current document can use. */
async function cookiesByTab(session) {
  const { contexts } = await session.send('browsingContext.getTree', { maxDepth: 0 });
  const tabs = [];
  for (const { context } of contexts) {
    const cookies = await session.classic('GET', '/cookie', undefined, context).catch(() => []);
    tabs.push({ context, cookies: cookies.map(toBidiCookie) });
  }
  return tabs;
}

const matches = (cookie, filter = {}) =>
  Object.entries(filter).every(([key, value]) =>
    key === 'value' ? cookie.value.value === value.value : cookie[key] === value,
  );

const polyfills = {
  async 'browsingContext.handleUserPrompt'(session, { context, accept = true, userText }) {
    const tab = await session.topLevel(context);
    if (accept && userText !== undefined) await session.classic('POST', '/alert/text', { text: userText }, tab);
    await session.classic('POST', accept ? '/alert/accept' : '/alert/dismiss', {}, tab);
    session.dialog = null;
    session.emitEvent('browsingContext.userPromptClosed', { context: tab, accepted: accept, type: 'alert', userText });
    return {};
  },

  async 'input.setFiles'(session, { context, element, files }) {
    const tab = await session.topLevel(context);
    if (tab !== context) throw new LadybirdError('unsupported operation', 'File inputs inside iframes are not supported');
    await session.classic('POST', `/element/${element.sharedId}/value`, { text: files.join('\n') }, tab);
    return {};
  },

  async 'storage.getCookies'(session, { filter } = {}) {
    const unique = new Map();
    for (const { cookies } of await cookiesByTab(session)) {
      for (const cookie of cookies) unique.set([cookie.name, cookie.domain, cookie.path].join('\0'), cookie);
    }
    return { cookies: [...unique.values()].filter(cookie => matches(cookie, filter)), partitionKey: {} };
  },

  async 'storage.setCookie'(session, { cookie }) {
    const { contexts } = await session.send('browsingContext.getTree', { maxDepth: 0 });
    const domain = cookie.domain.replace(/^\./, '');
    const tab = contexts.find(({ url }) => {
      const host = URL.parse(url)?.hostname ?? '';
      return host === domain || host.endsWith(`.${domain}`);
    });
    if (!tab) {
      throw new LadybirdError('unable to set cookie', `Open a page on ${domain} first; Ladybird only sets cookies for an open page`);
    }
    const { name, value, path, httpOnly, secure, expiry, sameSite } = cookie;
    // A __Host- cookie is refused if it names a domain.
    const ownHost = name.startsWith('__Host-');
    const classic = { name, value: value.value, domain: ownHost ? undefined : cookie.domain, path, httpOnly, secure, expiry };
    if (sameSite && sameSite !== 'default') classic.sameSite = sameSite[0].toUpperCase() + sameSite.slice(1);
    await session.classic('POST', '/cookie', { cookie: classic }, tab.context);
    return { partitionKey: {} };
  },

  async 'storage.deleteCookies'(session, { filter } = {}) {
    for (const { context, cookies } of await cookiesByTab(session)) {
      for (const cookie of cookies.filter(candidate => matches(candidate, filter))) {
        await session.classic('DELETE', `/cookie/${encodeURIComponent(cookie.name)}`, undefined, context);
      }
    }
    return { partitionKey: {} };
  },

  async 'browser.getUserContexts'() {
    return { userContexts: [{ userContext: 'default' }] };
  },
};
