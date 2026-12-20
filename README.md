# ladybird-mcp

Control the [Ladybird](https://ladybird.org) browser, headless or with a window, from:

- **an AI agent**, through an MCP server with tools for navigating, clicking, typing, screenshots and more
- **your own Playwright or Puppeteer scripts**, unmodified, through a small launcher

It uses `ladybird-driver`, the WebDriver server that ships inside Ladybird, so there is no patched
browser and no extension. This is an unofficial project, not affiliated with the Ladybird Browser Initiative.

## Requirements

- Ladybird with `ladybird-driver` inside it. Tested with 2026.51.1 on macOS (Apple silicon).
- Node.js 22 or newer.

The driver is looked up in `/Applications/Ladybird.app`, `~/Applications/Ladybird.app` and `PATH`.
For any other location, such as your own build, set `LADYBIRD_DRIVER` or pass `--driver`.

## Install

```sh
git clone https://github.com/ampersanda/ladybird-mcp.git
cd ladybird-mcp && npm install
```

## MCP server

**Claude Code**

```sh
claude mcp add ladybird -- node /absolute/path/to/ladybird-mcp/src/mcp.js
```

**Other MCP clients**

```json
{
  "mcpServers": {
    "ladybird": {
      "command": "node",
      "args": ["/absolute/path/to/ladybird-mcp/src/mcp.js"]
    }
  }
}
```

Ladybird starts on the first tool call, with a fresh temporary profile. It is headless unless you pass `--headed`.

| Option | |
|---|---|
| `--headless` | No window (the default) |
| `--headed` | Show the browser window |
| `--driver <path>` | Path to `ladybird-driver` |
| `--profile <name>` | Use a named Ladybird profile |
| `--profile-path <path>` | Keep localStorage and caches in this directory (not cookies, see below) |
| `--viewport <WxH>` | Page size, `1280x720` by default |
| `--timeout <ms>` | Limit for one action, `30000` by default |
| `--output-dir <path>` | Where screenshots go when a filename is given |
| `--allow-files` | Allow `file:` URLs, and uploads from outside the working directory |

### Tools

| Tool | |
|---|---|
| `browser_navigate`, `browser_history` | Open a URL; back, forward, reload |
| `browser_snapshot` | Outline of the page, with a ref for each element that can be acted on |
| `browser_click`, `browser_hover`, `browser_type`, `browser_press_key` | Real, trusted input events |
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

`ladybird-bidi` behaves like a Firefox executable, which both libraries can already drive over WebDriver BiDi.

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

The `moz-firefox` channel is what makes Playwright use BiDi, and it is required. With Puppeteer:

```js
const browser = await puppeteer.launch({ browser: 'firefox', executablePath, headless: true });
```

Tested with playwright-core 1.66 and puppeteer-core 26.3. Locators, input, dialogs, frames, uploads,
cookies, request interception and screenshots work.

## Limits

These come from what Ladybird implements today:

- **One browser context per browser.** A second `browser.newContext()` fails. Launch another browser for an isolated one.
- **No PDF export**, and no locale, timezone, user agent or geolocation emulation. Media emulation
  (`colorScheme` and the like) is ignored with a warning.
- **Cookies are not saved to a profile** while Ladybird is being automated, so logins do not survive a restart.
- **Cookies are read from and set for open pages only.** Open a page on the domain first.
- **Response bodies** may be unavailable in Playwright's `response.text()`.
- **No isolated worlds.** Playwright's and Puppeteer's helper scripts share the page's JavaScript globals.
- **Every dialog is reported as an `alert`**, whatever its type. Accepting, dismissing and answering work.

## Security

- The agent gets a real browser. Pages can contain text written to mislead it, so review what it does on sites that matter.
- `file:` URLs and uploads from outside the working directory are refused without `--allow-files`.
  This is a guard against accidents, not a sandbox.
- `ladybird-bidi` listens on 127.0.0.1 only, on a random path, and refuses connections from web pages.

## Development

```sh
npm test
```

The tests run a real headless Ladybird against a local page: the MCP server through an MCP client, then
Playwright and Puppeteer.

| File | |
|---|---|
| `src/session.js` | Starts Ladybird, speaks WebDriver BiDi, and fills gaps with WebDriver Classic |
| `src/browser.js` | Tabs, refs and actions behind the MCP tools |
| `src/snapshot.js` | Page outline, runs inside the page |
| `src/mcp.js` | Command line and MCP tools |
| `src/bidi-launcher.js`, `src/translate.js` | The launcher for Playwright and Puppeteer |

## License

MIT
