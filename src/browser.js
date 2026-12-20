// What the MCP tools do, in terms of tabs, element refs and page state.
import { join } from 'node:path';
import { CookieJar } from './cookie-jar.js';
import { Session, toBidiCookie } from './session.js';
import { snapshotPage } from './snapshot.js';

const HISTORY = 500;
const MAX_REFS = 2000;
const MAX_SNAPSHOT = 60_000;

// https://www.w3.org/TR/webdriver2/#keyboard-actions
const KEYS = {
  Backspace: '\uE003', Tab: '\uE004', Enter: '\uE007', Shift: '\uE008', Control: '\uE009', Alt: '\uE00A',
  Escape: '\uE00C', Space: ' ', PageUp: '\uE00E', PageDown: '\uE00F', End: '\uE010', Home: '\uE011',
  ArrowLeft: '\uE012', ArrowUp: '\uE013', ArrowRight: '\uE014', ArrowDown: '\uE015', Insert: '\uE016',
  Delete: '\uE017', Meta: '\uE03D',
  ...Object.fromEntries(Array.from({ length: 12 }, (_, i) => [`F${i + 1}`, String.fromCharCode(0xe031 + i)])),
};

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const pushCapped = (list, item) => {
  list.push(item);
  if (list.length > HISTORY) list.shift();
};

export class Browser {
  #options;
  /** Saved logins, when there is a profile directory to keep them in. */
  #jar;
  #launching;
  #session;
  #tab;
  /** ref -> { context, sharedId } from the latest snapshot */
  #refs = new Map();
  /** tab or frame -> its tab's { context, console, network, loading } */
  #tabs = new Map();

  constructor(options = {}) {
    this.#options = { timeout: 30_000, viewport: { width: 1280, height: 720 }, ...options };
    if (options.profilePath) this.#jar = new CookieJar(join(options.profilePath, 'ladybird-mcp-cookies.json'));
  }

  async #ready() {
    this.#launching ??= this.#launch().catch(error => {
      this.#launching = undefined;
      throw error;
    });
    await this.#launching;
    return this.#session;
  }

  async #launch() {
    const session = await Session.launch(this.#options);
    this.#session = session;
    this.#jar?.reset();
    session.once('close', () => {
      if (this.#session !== session) return;
      this.#session = this.#launching = this.#tab = undefined;
      this.#refs.clear();
      this.#tabs.clear();
    });

    const tabOf = params => this.#tabs.get(params.context ?? params.source?.context);
    const loading = value => params => {
      const tab = tabOf(params);
      if (tab?.context === params.context) tab.loading = value;
    };
    session.on('browsingContext.contextCreated', ({ context, parent }) => {
      const tab = parent ? this.#tabs.get(parent) : { context, console: [], network: [], loading: false };
      if (tab) this.#tabs.set(context, tab);
    });
    session.on('browsingContext.contextDestroyed', params => this.#tabs.delete(params.context));
    session.on('browsingContext.navigationStarted', loading(true));
    for (const end of ['load', 'navigationFailed', 'navigationAborted', 'downloadWillBegin']) {
      session.on(`browsingContext.${end}`, loading(false));
    }
    session.on('log.entryAdded', params => {
      const tab = tabOf(params);
      if (tab) pushCapped(tab.console, { level: params.level, text: params.text ?? '' });
    });
    session.on('network.responseCompleted', params => {
      const tab = tabOf(params);
      const { method, url } = params.request;
      if (tab) pushCapped(tab.network, { method, url, status: params.response.status });
    });
    session.on('network.fetchError', params => {
      const tab = tabOf(params);
      const { method, url } = params.request;
      if (tab) pushCapped(tab.network, { method, url, error: params.errorText });
    });

    // Subscribing reports the tabs that already exist.
    await session.send('session.subscribe', { events: ['browsingContext', 'log', 'network'] });
    const [first] = await this.#contexts();
    await this.#useTab(first.context);
  }

  async #contexts() {
    return (await this.#session.send('browsingContext.getTree')).contexts;
  }

  async #useTab(context) {
    this.#tab = context;
    this.#refs.clear();
    await this.#session.send('browsingContext.activate', { context });
    await this.#session.send('browsingContext.setViewport', { context, viewport: this.#options.viewport });
  }

  /**
   * Waits for a command, or for a dialog that keeps it from finishing. With a dialog open the command
   * stays pending and finishes on its own once the dialog is handled.
   */
  async #run(method, params) {
    const session = await this.#ready();
    const { dialog } = session;
    if (dialog) throw new Error(`A dialog is open: ${JSON.stringify(dialog.message)}. Use browser_handle_dialog first.`);
    let onDialog, timer;
    try {
      return await Promise.race([
        session.send(method, params),
        new Promise((_, reject) => {
          onDialog = ({ message }) => reject(new DialogOpened(message));
          session.once('browsingContext.userPromptOpened', onDialog);
          timer = setTimeout(
            () => reject(new Error(`${method} timed out after ${this.#options.timeout} ms`)),
            this.#options.timeout,
          );
        }),
      ]);
    } finally {
      clearTimeout(timer);
      session.off('browsingContext.userPromptOpened', onDialog);
    }
  }

  /** Calls a function in the page. Elements are passed as { sharedId }, everything else as JSON. */
  async #call(context, fn, args = [], options = {}) {
    const { type, result, exceptionDetails } = await this.#run('script.callFunction', {
      functionDeclaration: String(fn),
      arguments: args.map(arg =>
        arg?.sharedId ? { sharedId: arg.sharedId } : arg === undefined ? { type: 'undefined' } : { type: typeof arg, value: arg },
      ),
      target: { context },
      awaitPromise: true,
      ...options,
    });
    if (type === 'exception') throw new Error(exceptionDetails.text);
    return result;
  }

  #element(ref) {
    const element = this.#refs.get(ref);
    if (!element) throw new Error(`No element ${ref} in the latest snapshot. Take a new one with browser_snapshot.`);
    return element;
  }

  /** Waits out a navigation the last action may have started. */
  async #settle() {
    await sleep(100);
    const deadline = Date.now() + this.#options.timeout;
    while (this.#tabs.get(this.#tab)?.loading && !this.#session?.dialog && Date.now() < deadline) await sleep(50);
  }

  async #perform(context, actions) {
    await this.#run('input.performActions', { context, actions });
  }

  /** Scrolls an element into view and returns its center, making sure a click there would hit it. */
  async #pointAt(ref) {
    const { context, sharedId } = this.#element(ref);
    const result = await this.#call(context, el => {
      if (!el.isConnected) return 'is no longer on the page';
      el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' });
      const box = [...el.getClientRects()].find(({ width, height }) => width && height);
      if (!box) return 'is not visible';
      const x = Math.floor(box.x + box.width / 2);
      const y = Math.floor(box.y + box.height / 2);
      let hit = document.elementFromPoint(x, y);
      while (hit?.shadowRoot?.elementFromPoint(x, y) && hit.shadowRoot.elementFromPoint(x, y) !== hit) {
        hit = hit.shadowRoot.elementFromPoint(x, y);
      }
      for (let node = hit; node; node = node.parentNode ?? node.host) if (node === el) return `${x},${y}`;
      if (el.contains(hit) || [...(el.labels ?? [])].some(label => label.contains(hit))) return `${x},${y}`;
      return `is covered by <${hit?.tagName.toLowerCase() ?? 'nothing'}${hit?.id ? ` id="${hit.id}"` : ''}>`;
    }, [{ sharedId }]);
    const match = result.value.match(/^(-?\d+),(-?\d+)$/);
    if (!match) throw new Error(`Element ${ref} ${result.value}. Take a new snapshot if the page changed.`);
    return { context, x: Number(match[1]), y: Number(match[2]) };
  }

  async navigate(url) {
    const { protocol } = new URL(url);
    if (protocol === 'file:' && !this.#options.allowFiles) {
      throw new Error('file: URLs are off. Start ladybird-mcp with --allow-files to open local files.');
    }
    await this.#ready();
    const load = () => this.#run('browsingContext.navigate', { context: this.#tab, url, wait: 'complete' });
    await load();
    // Ladybird takes cookies only for the open page, so load it, put them back and load it again.
    // A login can redirect over several sites; each gets its turn.
    while (await this.#restoreCookies()) await load();
  }

  /** Puts saved cookies back for the open page. True if there were any. */
  async #restoreCookies() {
    const url = await this.#openUrl();
    if (!this.#jar || !url) return false;
    let restored = false;
    for (const cookie of this.#jar.take(url)) {
      // One the site no longer accepts must not stop the rest.
      await this.#session.send('storage.setCookie', { cookie }).then(() => (restored = true), () => {});
    }
    return restored;
  }

  async #saveCookies() {
    const url = this.#jar && !this.#session.dialog && (await this.#openUrl());
    if (!url) return;
    const cookies = await this.#session.classic('GET', '/cookie', undefined, this.#tab).catch(() => undefined);
    if (cookies) this.#jar.update(url, cookies.map(toBidiCookie));
  }

  /** The open page's URL, if it is one that can have cookies. */
  async #openUrl() {
    const url = (await this.#contexts()).find(({ context }) => context === this.#tab)?.url;
    return url?.startsWith('http') ? url : undefined;
  }

  async history(action) {
    await this.#ready();
    if (action === 'reload') await this.#run('browsingContext.reload', { context: this.#tab, wait: 'complete' });
    else await this.#run('browsingContext.traverseHistory', { context: this.#tab, delta: action === 'back' ? -1 : 1 });
    await this.#settle();
  }

  async snapshot() {
    const session = await this.#ready();
    if (session.dialog) return `Dialog open: ${JSON.stringify(session.dialog.message)} (use browser_handle_dialog)`;
    const tabs = await this.#contexts();
    const tab = tabs.find(({ context }) => context === this.#tab) ?? tabs[0];
    if (!tab) throw new Error('No tab is open. Use browser_tabs to open one.');
    if (tab.context !== this.#tab) await this.#useTab(tab.context);

    await this.#saveCookies();
    this.#refs.clear();
    const title = (await this.#call(tab.context, () => document.title)).value;
    const sections = [`Page: ${title}\nURL: ${tab.url}${tabs.length > 1 ? `\nTabs: ${tabs.length} open (browser_tabs lists them)` : ''}`];
    let frames = 0;
    const visit = async ({ context, url, children }) => {
      const prefix = frames++ ? `f${frames - 1}e` : 'e';
      const result = await this.#call(context, snapshotPage, [MAX_REFS], { serializationOptions: { maxDomDepth: 0 } });
      const [outline, elements] = result.value;
      elements.value.forEach(({ sharedId }, i) => this.#refs.set(prefix + i, { context, sharedId }));
      const text = outline.value.replace(/\[ref=(\d+)\]/g, `[ref=${prefix}$1]`);
      sections.push(prefix === 'e' ? text : `Frame ${url}\n${text}`);
      for (const child of children ?? []) {
        await visit(child).catch(error => {
          if (error instanceof DialogOpened) throw error;
          sections.push(`Frame ${child.url}\n(not readable: ${error.message})`);
        });
      }
    };
    await visit(tab);
    const text = sections.join('\n\n');
    return text.length > MAX_SNAPSHOT
      ? `${text.slice(0, MAX_SNAPSHOT)}\n… cut at ${MAX_SNAPSHOT} characters; use browser_evaluate to read the rest`
      : text;
  }

  async click(ref, { button = 'left', double = false } = {}) {
    const { context, x, y } = await this.#pointAt(ref);
    const code = { left: 0, middle: 1, right: 2 }[button];
    const press = [{ type: 'pointerDown', button: code }, { type: 'pointerUp', button: code }];
    await this.#perform(context, [
      { type: 'pointer', id: 'mouse', actions: [{ type: 'pointerMove', x, y }, ...press, ...(double ? press : [])] },
    ]);
    await this.#settle();
  }

  async hover(ref) {
    const { context, x, y } = await this.#pointAt(ref);
    await this.#perform(context, [{ type: 'pointer', id: 'mouse', actions: [{ type: 'pointerMove', x, y }] }]);
  }

  async type(ref, text, { append = false, submit = false } = {}) {
    const { context, sharedId } = this.#element(ref);
    await this.#call(context, (el, keep) => {
      if (!el.isConnected) throw new Error('The element is no longer on the page');
      if (el.disabled || el.readOnly) throw new Error('The element is not editable');
      el.scrollIntoView({ block: 'center', behavior: 'instant' });
      el.focus();
      if (el.isContentEditable) {
        const selection = getSelection();
        selection.selectAllChildren(el);
        if (keep) selection.collapseToEnd();
      } else if (!keep) {
        el.select?.();
      } else {
        try {
          el.setSelectionRange(el.value.length, el.value.length);
        } catch {} // number, email and similar inputs have no selection
      }
    }, [{ sharedId }, append]);
    const keys = [...text.replace(/\r?\n/g, KEYS.Enter)];
    if (!append && !text) keys.push(KEYS.Backspace);
    if (submit) keys.push(KEYS.Enter);
    await this.#keys(context, keys);
    await this.#settle();
  }

  async press(combination) {
    await this.#ready();
    const names = combination === '+' ? ['+'] : combination.split(/\+(?!$)/);
    const keys = names.map(name => {
      const key = KEYS[name] ?? name;
      if ([...key].length !== 1) throw new Error(`Unknown key ${JSON.stringify(name)}. Use a character or one of: ${Object.keys(KEYS).join(', ')}`);
      return key;
    });
    await this.#perform(this.#tab, [{
      type: 'key', id: 'keyboard', actions: [
        ...keys.map(value => ({ type: 'keyDown', value })),
        ...keys.toReversed().map(value => ({ type: 'keyUp', value })),
      ],
    }]);
    await this.#settle();
  }

  async #keys(context, keys) {
    if (!keys.length) return;
    const actions = keys.flatMap(value => [{ type: 'keyDown', value }, { type: 'keyUp', value }]);
    await this.#perform(context, [{ type: 'key', id: 'keyboard', actions }]);
  }

  async select(ref, values) {
    const { context, sharedId } = this.#element(ref);
    await this.#call(context, (el, json) => {
      if (el.tagName !== 'SELECT') throw new Error('Not a <select> element; click it and its options instead');
      const wanted = JSON.parse(json);
      const options = [...el.options];
      const chosen = wanted.map(want => {
        const option = options.find(({ value, text }) => value === want || text.trim() === want);
        if (!option) throw new Error(`No option ${JSON.stringify(want)}. Options: ${options.map(({ text }) => text.trim()).join(', ')}`);
        return option;
      });
      if (chosen.length > 1 && !el.multiple) throw new Error('This <select> takes one value');
      for (const option of options) option.selected = chosen.includes(option);
      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
    }, [{ sharedId }, JSON.stringify(values)]);
    await this.#settle();
  }

  async upload(ref, files) {
    const { context, sharedId } = this.#element(ref);
    await this.#run('input.setFiles', { context, element: { sharedId }, files });
    await this.#settle();
  }

  async handleDialog(accept, text) {
    const session = await this.#ready();
    await session.send('browsingContext.handleUserPrompt', { context: this.#tab, accept, userText: text });
    await this.#settle();
  }

  async evaluate(source, ref) {
    await this.#ready();
    const element = ref && this.#element(ref);
    const result = await this.#call(
      element?.context ?? this.#tab,
      `async element => {
        const code = (${source}\n);
        const value = await (typeof code === 'function' ? code(element) : code);
        return JSON.stringify(value, null, 2);
      }`,
      [element],
    );
    return result.value ?? 'undefined';
  }

  async waitFor({ text, gone, seconds }) {
    await this.#ready();
    if (seconds) await sleep(seconds * 1000);
    const deadline = Date.now() + this.#options.timeout;
    const shows = async needle =>
      (await this.#call(this.#tab, t => Boolean(document.body?.innerText.includes(t)), [needle]).catch(error => {
        if (error instanceof DialogOpened) throw error;
        return { value: undefined }; // the page is being replaced
      })).value;
    for (const [needle, expected] of [[text, true], [gone, false]]) {
      if (!needle) continue;
      while ((await shows(needle)) !== expected) {
        if (Date.now() > deadline) throw new Error(`Text ${JSON.stringify(needle)} did not ${expected ? 'appear' : 'disappear'} in ${this.#options.timeout} ms`);
        await sleep(100);
      }
    }
  }

  /** PNG, base64 encoded. */
  async screenshot({ ref, fullPage = false } = {}) {
    await this.#ready();
    const params = { context: this.#tab, origin: fullPage ? 'document' : 'viewport' };
    if (ref) {
      const { context, sharedId } = this.#element(ref);
      await this.#call(context, el => el.scrollIntoView({ block: 'center', behavior: 'instant' }), [{ sharedId }]);
      const { value } = await this.#call(context, el => {
        const { x, y, width, height } = el.getBoundingClientRect();
        return JSON.stringify({ type: 'box', x, y, width, height });
      }, [{ sharedId }]);
      Object.assign(params, { context, clip: JSON.parse(value) });
    }
    return (await this.#run('browsingContext.captureScreenshot', params)).data;
  }

  async resize(width, height) {
    await this.#ready();
    this.#options.viewport = { width, height };
    await this.#run('browsingContext.setViewport', { context: this.#tab, viewport: this.#options.viewport });
  }

  async tabs() {
    await this.#ready();
    return (await this.#contexts()).map(({ context, url }, index) => ({ index, url, current: context === this.#tab }));
  }

  async newTab() {
    await this.#ready();
    const { context } = await this.#run('browsingContext.create', { type: 'tab' });
    await this.#useTab(context);
  }

  async #tabAt(index) {
    await this.#ready();
    const tab = (await this.#contexts())[index];
    if (!tab) throw new Error(`No tab ${index}`);
    return tab.context;
  }

  async selectTab(index) {
    await this.#useTab(await this.#tabAt(index));
  }

  async closeTab(index) {
    const context = index === undefined ? (await this.#ready(), this.#tab) : await this.#tabAt(index);
    if ((await this.#contexts()).length === 1) return this.close();
    await this.#run('browsingContext.close', { context });
    if (context === this.#tab) await this.#useTab((await this.#contexts())[0].context);
  }

  async consoleMessages() {
    await this.#ready();
    return this.#tabs.get(this.#tab)?.console ?? [];
  }

  async networkRequests() {
    await this.#ready();
    return this.#tabs.get(this.#tab)?.network ?? [];
  }

  async cookies(action, cookie = {}) {
    const session = await this.#ready();
    if (action === 'set') {
      const { name, value, domain, ...rest } = cookie;
      const { value: host } = await this.#call(this.#tab, () => location.hostname);
      await session.send('storage.setCookie', {
        cookie: { name, value: { type: 'string', value }, domain: domain ?? host, ...rest },
      });
    } else if (action === 'clear') {
      await session.send('storage.deleteCookies', cookie.name ? { filter: { name: cookie.name } } : {});
    }
    await this.#saveCookies();
    const { cookies } = await session.send('storage.getCookies');
    return cookies.map(({ value, size, ...rest }) => ({ ...rest, value: value.value }));
  }

  async close() {
    if (this.#session) await this.#saveCookies().catch(() => {});
    await this.#session?.close();
  }
}

/** Not a failure: the action worked and the page answered with a dialog. */
export class DialogOpened extends Error {
  constructor(message) {
    super(`The page opened a dialog: ${JSON.stringify(message)}. Answer it with browser_handle_dialog.`);
  }
}
