import { fileURLToPath } from 'node:url';

export { Session, findDriver } from './session.js';

/** Pass this as `executablePath` when launching Firefox from Playwright (`_bidiFirefox`) or Puppeteer. */
export const executablePath = fileURLToPath(new URL('./bidi-launcher.js', import.meta.url));
