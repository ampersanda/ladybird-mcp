import { fileURLToPath } from 'node:url';

/** Pass this as `executablePath` when launching Firefox from Playwright or Puppeteer. Needs Babashka. */
export const executablePath = fileURLToPath(new URL('./ladybird-bidi', import.meta.url));
