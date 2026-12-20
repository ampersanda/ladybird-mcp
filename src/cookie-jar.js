// Cookies kept in a file, because Ladybird saves none while it is automated.
import { mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { dirname } from 'node:path';

const keyOf = ({ name, domain, path }) => [name, domain, path].join('\0');

/** Whether a page at this URL would be sent the cookie. */
function appliesTo({ domain, path = '/', secure, expiry }, url) {
  const { hostname, pathname, protocol } = new URL(url);
  const site = domain.replace(/^\./, '');
  return (hostname === site || hostname.endsWith(`.${site}`)) &&
    (pathname === path || pathname.startsWith(path.endsWith('/') ? path : `${path}/`)) &&
    (!secure || protocol === 'https:') && (!expiry || expiry > Date.now() / 1000);
}

export class CookieJar {
  #file;
  #cookies = new Map();
  /** Saved cookies the browser does not have yet. */
  #waiting = new Map();

  constructor(file) {
    this.#file = file;
    let saved = [];
    try {
      saved = JSON.parse(readFileSync(file, 'utf8'));
    } catch (error) {
      if (error.code !== 'ENOENT') throw new Error(`Could not read ${file}: ${error.message}`);
    }
    for (const cookie of saved) this.#cookies.set(keyOf(cookie), cookie);
  }

  /** A new browser starts with none of them. */
  reset() {
    this.#waiting = new Map(this.#cookies);
  }

  /** The saved cookies to put back at this URL, each once per browser. */
  take(url) {
    const cookies = [...this.#waiting.values()].filter(cookie => appliesTo(cookie, url));
    for (const cookie of cookies) this.#waiting.delete(keyOf(cookie));
    return cookies;
  }

  /** Remembers the cookies a page has now, and forgets the ones it lost (a logout). */
  update(url, cookies) {
    const now = new Map(cookies.map(cookie => [keyOf(cookie), cookie]));
    for (const [key, cookie] of this.#cookies) {
      if (!now.has(key) && !this.#waiting.has(key) && appliesTo(cookie, url)) this.#cookies.delete(key);
    }
    for (const [key, cookie] of now) if (!this.#waiting.has(key)) this.#cookies.set(key, cookie);
    this.#save();
  }

  #save() {
    const json = JSON.stringify([...this.#cookies.values()]);
    if (json === this.#written) return;
    mkdirSync(dirname(this.#file), { recursive: true });
    // Logins: for the owner's eyes only, and never half written.
    writeFileSync(`${this.#file}.tmp`, json, { mode: 0o600 });
    renameSync(`${this.#file}.tmp`, this.#file);
    this.#written = json;
  }
  #written;
}
