// Unmodified Playwright and Puppeteer, controlling Ladybird through the launcher.
import assert from 'node:assert/strict';
import { after, before, test } from 'node:test';
import { firefox } from 'playwright-core';
import puppeteer from 'puppeteer-core';
import { executablePath } from 'ladybird-mcp';
import { startFixture } from './fixture.js';

let fixture;
before(async () => (fixture = await startFixture()));
after(() => fixture.close());

test('Playwright', async () => {
  const browser = await firefox.launch({ channel: 'moz-firefox', executablePath, headless: true });
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(5000);
    page.on('dialog', dialog => dialog.accept('Ada'));
    await page.goto(fixture.url);
    await page.getByLabel('Name').fill('hello');
    await page.getByRole('button', { name: 'Go' }).click();
    assert.equal(await page.title(), 'hello');
    await page.getByRole('button', { name: 'Ask' }).click();
    assert.equal(await page.title(), 'Ada');
    assert.equal(await page.frameLocator('iframe').getByRole('button').textContent(), 'In frame');
    await page.setInputFiles('#file', 'package.json');
    assert.equal((await page.context().cookies())[0].name, 'from');
    assert.ok((await page.screenshot()).length > 1000);
    await page.route('**/two', route => route.fulfill({ body: '<title>Mocked</title>', contentType: 'text/html' }));
    await page.getByRole('link', { name: 'Second page' }).click();
    await page.waitForURL('**/two');
    assert.equal(await page.title(), 'Mocked');
    await assert.rejects(browser.newContext(), /one browser context per browser/);
  } finally {
    await browser.close();
  }
});

test('Puppeteer', async () => {
  const browser = await puppeteer.launch({ browser: 'firefox', executablePath, headless: true });
  try {
    const page = await browser.newPage();
    page.on('dialog', dialog => dialog.accept('Ada'));
    await page.goto(fixture.url);
    await page.locator('#name').fill('hello');
    await page.click('button');
    assert.equal(await page.title(), 'hello');
    await page.locator('::-p-text(Ask)').click();
    assert.equal(await page.title(), 'Ada');
    await Promise.all([page.waitForNavigation(), page.click('a')]);
    await page.goBack();
    assert.equal(page.url(), fixture.url);
  } finally {
    await browser.close();
  }
});
