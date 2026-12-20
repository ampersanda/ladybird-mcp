# ladybird-mcp

MCP server for the [Ladybird](https://ladybird.org) browser, headless or headed. Playwright and Puppeteer
scripts can drive it too.

It uses `ladybird-driver`, the WebDriver server that comes with Ladybird. Unofficial project.

## Requirements

- Ladybird. Tested with 2026.51.1 on macOS (Apple silicon).
- [Babashka](https://babashka.org) 1.13.231 or newer: `brew install borkdude/brew/babashka`.

The driver is looked up in `/Applications/Ladybird.app`, `~/Applications/Ladybird.app` and `PATH`.
For your own build, such as [gladybird](https://github.com/ampersanda/gladybird), set `LADYBIRD_DRIVER` or pass `--driver`.

## Install

```sh
git clone https://github.com/ampersanda/ladybird-mcp.git
```

There is nothing to build or download: Babashka has everything it needs built in.

## MCP server

**Claude Code**

```sh
claude mcp add ladybird -- bb /absolute/path/to/ladybird-mcp/ladybird-mcp
```

**Other MCP clients**

```json
{
  "mcpServers": {
    "ladybird": {
      "command": "bb",
      "args": ["/absolute/path/to/ladybird-mcp/ladybird-mcp"]
    }
  }
}
```

Ladybird starts on the first tool call with a temporary profile, headless unless you pass `--headed`.

| Option | |
|---|---|
| `--headless` | No window (the default) |
| `--headed` | Show the browser window |
| `--driver <path>` | Path to `ladybird-driver` |
| `--profile <name>` | Use a named Ladybird profile |
| `--profile-path <path>` | Keep logins (cookies), localStorage and caches in this directory |
| `--viewport <WxH>` | Page size, `1280x720` by default |
| `--timeout <ms>` | Limit for one action, `30000` by default |
| `--output-dir <path>` | Where screenshots go when a filename is given |
| `--allow-files` | Allow `file:` URLs, and uploads from outside the working directory |

### Tools

| Tool | |
|---|---|
| `browser_navigate`, `browser_history` | Open a URL; back, forward, reload |
| `browser_snapshot` | Outline of the page, with a ref for each element that can be acted on |
| `browser_click`, `browser_hover`, `browser_type`, `browser_press_key` | Mouse and keyboard |
| `browser_select_option`, `browser_file_upload` | Form controls |
| `browser_handle_dialog` | Answer `alert`, `confirm` and `prompt` |
| `browser_wait_for` | Wait for text to appear or disappear, or for some seconds |
| `browser_evaluate` | Run JavaScript in the page |
| `browser_take_screenshot` | Viewport, full page or one element |
| `browser_tabs`, `browser_resize`, `browser_close` | Tabs and page size |
| `browser_console_messages`, `browser_network_requests`, `browser_cookies` | Inspect the page |

A snapshot looks like this. Elements in shadow roots and iframes are included.

```
Page: Home
URL: http://127.0.0.1:8080/

- heading "Fixture" [level=1]
- textbox "Name" [ref=e0]
- button "Go" [ref=e2]
- combobox "Size" [ref=e3]: Small

Frame http://127.0.0.1:8080/frame
- button "In frame" [ref=f1e0]
```

## Playwright and Puppeteer

The `ladybird-bidi` launcher looks like Firefox to both libraries. Your script runs on Node.js, the launcher on
Babashka, so `bb` has to be in `PATH`.

```sh
npm install ampersanda/ladybird-mcp playwright-core
```

```js
import { firefox } from 'playwright-core';
import { executablePath } from 'ladybird-mcp';

const browser = await firefox.launch({ channel: 'moz-firefox', executablePath, headless: true });
const page = await browser.newPage();
await page.goto('https://ladybird.org');
await page.screenshot({ path: 'ladybird.png' });
await browser.close();
```

Playwright needs the `moz-firefox` channel. With Puppeteer:

```js
const browser = await puppeteer.launch({ browser: 'firefox', executablePath, headless: true });
```

Tested with playwright-core 1.66 and puppeteer-core 26.3. Locators, input, dialogs, frames, uploads,
cookies, request interception and screenshots work.

## Limits

Ladybird does not support these yet:

- **More than one browser context.** A second `browser.newContext()` fails. Launch another browser instead.
- **PDF export**, and locale, timezone, user agent or geolocation emulation. `colorScheme` and other media
  emulation is ignored with a warning.
- **Saving cookies** while it is automated. With `--profile-path` the MCP server keeps them itself; without it,
  and with Playwright and Puppeteer, logins are lost on restart.
- **Cookies of pages that are not open.** Open a page on the domain first.
- **Isolated worlds.** Playwright and Puppeteer helper scripts share the page's JavaScript globals.
- **Dialog types.** Every dialog is reported as an `alert`. Accepting, dismissing and answering work.

Playwright's `response.text()` can fail because the response body is missing.

## Security

- Pages can contain text written to mislead the agent. Check what it does on sites that matter.
- Without `--allow-files`, `file:` URLs and uploads from outside the working directory are refused.
  This guards against accidents. It is not a sandbox.
- `--profile-path` holds your logins in `ladybird-mcp-cookies.json`, unencrypted and readable only by you. Do not share
  or commit that directory.
- `ladybird-bidi` listens on 127.0.0.1 only, on a random path, and refuses connections from web pages.

## Development

```sh
npm install   # Playwright and Puppeteer, for the tests only
bb test
```

The tests run a real headless Ladybird against a local page: the MCP server over stdio, then
Playwright and Puppeteer, which need Node.js 22 or newer.

| File | |
|---|---|
| `ladybird-mcp`, `ladybird-bidi` | The two programs |
| `src/ladybird_mcp/session.clj` | Starts Ladybird, speaks WebDriver BiDi, and fills gaps with WebDriver Classic |
| `src/ladybird_mcp/browser.clj` | Tabs, refs and actions behind the MCP tools |
| `src/ladybird_mcp/snapshot.js` | Page outline, runs inside the page |
| `src/ladybird_mcp/cookie_jar.clj` | Logins kept with `--profile-path` |
| `src/ladybird_mcp/mcp.clj` | Command line, MCP protocol and tools |
| `src/ladybird_mcp/bidi_launcher.clj`, `src/ladybird_mcp/translate.clj` | The launcher for Playwright and Puppeteer |
| `index.js` | Tells Node.js scripts where the launcher is |

## License

MIT
