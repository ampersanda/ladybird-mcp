import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, statSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { Client } from '@modelcontextprotocol/client';
import { StdioClientTransport } from '@modelcontextprotocol/client/stdio';
import { startFixture } from './fixture.js';

const root = fileURLToPath(new URL('..', import.meta.url));
let fixture, client, serverPid;

before(async () => {
  fixture = await startFixture();
  client = new Client({ name: 'test', version: '0' });
  const transport = new StdioClientTransport({ command: process.execPath, args: ['src/mcp.js', '--timeout', '5000'], cwd: root, env: process.env });
  await client.connect(transport);
  serverPid = transport.pid;
});
after(async () => {
  const { stdout: driver } = spawnSync('pgrep', ['-P', serverPid], { encoding: 'utf8' });
  await client.close();
  fixture.close();
  assert.ok(Number(driver) > 0);
  assert.throws(() => process.kill(Number(driver), 0), 'the browser outlived the server');
});

const raw = (name, args = {}) => client.callTool({ name: `browser_${name}`, arguments: args });
async function call(name, args) {
  const { content, isError } = await raw(name, args);
  assert.ok(!isError, content[0].text);
  return content[0].text;
}
async function fails(name, args, pattern) {
  const { content, isError } = await raw(name, args);
  assert.ok(isError, 'expected an error');
  assert.match(content[0].text, pattern);
}
const home = () => call('navigate', { url: fixture.url });
const refOf = (snapshot, label) => {
  const line = snapshot.split('\n').find(candidate => candidate.includes(label));
  assert.ok(line, `${label} is not in:\n${snapshot}`);
  return line.match(/\[ref=(\w+)\]/)[1];
};

test('snapshot outlines the page, its shadow roots and its frames', async () => {
  const page = await home();
  assert.match(page, /Page: Home/);
  assert.match(page, /heading "Fixture" \[level=1\]/);
  assert.match(page, /textbox "Name"/);
  assert.match(page, /combobox "Size".*: Small/);
  assert.match(page, /button "In shadow"/);
  assert.match(page, /button "In frame" \[ref=f1e0\]/);
  assert.match(page, /text: but not this/);
  assert.doesNotMatch(page, /clickable/);
  assert.doesNotMatch(page, /hidden text|hunter2/);
});

test('types, clicks and reports console messages', async () => {
  const page = await home();
  await call('type', { ref: refOf(page, '"Name"'), text: 'first' });
  await call('type', { ref: refOf(await call('snapshot'), '"Name"'), text: 'héllo' });
  assert.match(await call('click', { ref: refOf(await call('snapshot'), '"Go"') }), /Page: héllo/);
  assert.match(await call('console_messages'), /clicked héllo/);
});

test('clicks inside shadow roots and frames', async () => {
  assert.match(await call('click', { ref: refOf(await home(), 'In shadow') }), /Page: shadow/);
  assert.match(await call('click', { ref: refOf(await home(), 'In frame') }), /button "Pressed"/);
});

test('refuses to click a covered element or an unknown ref', async () => {
  await fails('click', { ref: refOf(await home(), 'Covered') }, /covered by <div id="cover">/);
  await fails('click', { ref: 'e999' }, /No element e999/);
});

test('selects options and uploads files', async () => {
  const page = await home();
  assert.match(await call('select_option', { ref: refOf(page, '"Size"'), values: ['Large'] }), /combobox "Size".*: Large/);
  const file = refOf(await call('snapshot'), 'Attachment');
  await call('file_upload', { ref: file, paths: ['package.json'] });
  assert.equal(await call('evaluate', { code: "document.querySelector('#file').files[0].name" }), '"package.json"');
  await fails('file_upload', { ref: refOf(await call('snapshot'), 'Attachment'), paths: ['/etc/hosts'] }, /--allow-files/);
});

test('survives a dialog and answers it', async () => {
  assert.match(await call('click', { ref: refOf(await home(), '"Ask"') }), /Your name\?/);
  await fails('evaluate', { code: '1' }, /dialog is open/);
  assert.match(await call('handle_dialog', { accept: true, text: 'Ada' }), /Page: Ada/);
});

test('waits for text', async () => {
  await call('click', { ref: refOf(await home(), '"Later"') });
  assert.match(await call('wait_for', { text: 'finally here' }), /finally here/);
});

test('follows links, history and new tabs', async () => {
  assert.match(await call('click', { ref: refOf(await home(), 'Second page') }), /Page: Two/);
  assert.match(await call('history', { action: 'back' }), /Page: Home/);
  assert.match(await call('click', { ref: refOf(await home(), 'New tab') }), /Tabs: 2 open/);
  await call('tabs', { action: 'select', index: 1 });
  assert.match(await call('snapshot'), /Page: Two/);
  assert.equal(JSON.parse(await call('tabs', { action: 'close' })).length, 1);
});

test('evaluates code, with elements and errors', async () => {
  const page = await home();
  assert.equal(await call('evaluate', { code: 'el => el.id', ref: refOf(page, '"Name"') }), '"name"');
  assert.deepEqual(JSON.parse(await call('evaluate', { code: 'async () => ({ a: [1] })' })), { a: [1] });
  await fails('evaluate', { code: '() => { throw new Error("boom") }' }, /boom/);
});

test('presses key combinations', async () => {
  await call('type', { ref: refOf(await home(), '"Name"'), text: 'ab' });
  await call('press_key', { key: 'Shift+ArrowLeft' });
  await call('press_key', { key: 'c' });
  assert.equal(await call('evaluate', { code: "document.querySelector('#name').value" }), '"ac"');
  await fails('press_key', { key: 'Nope' }, /Unknown key/);
});

test('takes screenshots of the page and of an element', async () => {
  const page = await home();
  const size = ({ content }) => {
    const png = Buffer.from(content[0].data, 'base64');
    return [png.readUInt32BE(16), png.readUInt32BE(20)];
  };
  assert.deepEqual(size(await raw('take_screenshot')), [1280, 720]);
  assert.ok(size(await raw('take_screenshot', { ref: refOf(page, '"Go"') }))[0] < 200);
  await call('resize', { width: 400, height: 300 });
  assert.deepEqual(size(await raw('take_screenshot')), [400, 300]);
  await call('resize', { width: 1280, height: 720 });
});

test('lists requests and manages cookies', async () => {
  await home();
  assert.match(await call('network_requests', { filter: '/frame' }), /GET .*\/frame => 200/);
  const cookies = JSON.parse(await call('cookies', { action: 'set', name: 'mine', value: '1' }));
  assert.deepEqual(cookies.map(({ name }) => name).sort(), ['from', 'mine']);
  assert.deepEqual(JSON.parse(await call('cookies', { action: 'clear' })), []);
});

test('refuses file: URLs and reports failed navigations', async () => {
  await fails('navigate', { url: 'file:///etc/hosts' }, /--allow-files/);
  await fails('navigate', { url: 'http://127.0.0.1:1/' }, /./);
});

test('starts again after being closed', async () => {
  await call('close');
  assert.match(await home(), /Page: Home/);
});

test('keeps cookies in the profile directory, and forgets cleared ones', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'ladybird-mcp-'));
  /** Runs tool calls in a server of its own, on the same profile. */
  const run = async (...calls) => {
    const own = new Client({ name: 'test', version: '0' });
    await own.connect(new StdioClientTransport({
      command: process.execPath, args: ['src/mcp.js', '--profile-path', dir], cwd: root, env: process.env,
    }));
    for (const [name, args] of calls) {
      const { content, isError } = await own.callTool({ name: `browser_${name}`, arguments: args });
      assert.ok(!isError, content[0].text);
    }
    await own.close();
  };
  const two = ['navigate', { url: `${fixture.url}two` }];
  try {
    await run(two, ['cookies', { action: 'set', name: 'login', value: 'me', httpOnly: true }]);
    assert.equal(statSync(join(dir, 'ladybird-mcp-cookies.json')).mode & 0o777, 0o600);
    await run(two);
    assert.match(fixture.seen.cookie, /login=me/);
    await run(two, ['cookies', { action: 'clear' }]);
    await run(two);
    assert.doesNotMatch(fixture.seen.cookie ?? '', /login=/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
