const { after, before, test } = require("node:test");
const assert = require("node:assert/strict");
const { pathToFileURL } = require("node:url");
const { resolve } = require("node:path");
const playwright = require("playwright-core");

const controls = pathToFileURL(resolve(__dirname, "../../desktopMain/resources/player-ui/controls.html")).href;
let browser;

before(async () => {
  browser = await playwright[process.env.PLAYER_BROWSER || "chromium"].launch({
    executablePath: process.env.PLAYER_EXECUTABLE,
  });
});

after(() => browser?.close());

async function player(t, options) {
  const page = await browser.newPage(options);
  t.after(() => page.close());
  page.setDefaultTimeout(3000);
  await page.clock.install();
  await page.addInitScript(() => {
    window.events = [];
    window.chrome ??= {};
    window.chrome.webview = { postMessage: message => window.events.push(message) };
  });
  await page.goto(controls);
  await page.evaluate(() => {
    window.playerControls({ controlsVisible: true, holdToSpeedEnabled: true });
    window.playerUpdate({ duration: 100, position: 30, paused: false, volumeLevel: 0.5 });
    window.events.length = 0;
  });
  return page;
}

const hidden = page => page.locator("#playerRoot").evaluate(el => el.classList.contains("chrome-hidden"));
const commands = page => page.evaluate(() => window.events.splice(0).map(e => e.type)
  .filter(type => type !== "keepChromeVisible" && type !== "cursorActivity"));
const controlEvents = page => page.evaluate(() => window.events.splice(0)
  .filter(event => event.type !== "keepChromeVisible" && event.type !== "cursorActivity"));

test("the wheel adjusts volume off the timeline and seeks over it or with shift", async t => {
  const page = await player(t);
  for (const selector of ["#volumeSlider", "#volumeButton", "#playerRoot"]) {
    await page.dispatchEvent(selector, "wheel", { deltaY: 100 });
    assert.deepEqual(await commands(page), ["volumeChange"]);
  }
  await page.dispatchEvent("#seek", "wheel", { deltaY: 100 });
  await page.dispatchEvent("#playerRoot", "wheel", { deltaY: 100, shiftKey: true });
  assert.deepEqual(await commands(page), ["scrubFinish", "scrubFinish"]);
  await page.dispatchEvent("#playerRoot", "wheel", { deltaX: 4, deltaY: 0.5 });
  await page.dispatchEvent("#playerRoot", "wheel", { deltaY: 3, ctrlKey: true });
  assert.deepEqual(await commands(page), []);
});

test("motion reveals idle controls immediately and restarts the timer over video", async t => {
  const page = await player(t);
  await page.clock.runFor(3600);
  assert.equal(await hidden(page), true);
  await page.mouse.move(600, 320);
  assert.equal(await hidden(page), false);
  await page.clock.runFor(3000);
  await page.mouse.move(650, 330);
  await page.clock.runFor(900);
  assert.equal(await hidden(page), false);
  await page.clock.runFor(2800);
  assert.equal(await hidden(page), true);
});

test("pointer hover holds controls until the pointer leaves the button", async t => {
  const page = await player(t);
  await page.click("#volumeButton");
  await page.clock.runFor(3600);
  assert.equal(await hidden(page), false);
  await page.mouse.move(500, 300);
  await page.clock.runFor(3600);
  assert.equal(await hidden(page), true);
});

test("arrow keys adjust a focused volume slider without seeking", async t => {
  const page = await player(t);
  await page.focus("#volumeSlider");
  await page.keyboard.press("ArrowRight");
  assert.deepEqual(await commands(page), ["volumeChange"]);
  await page.focus("#playerRoot");
  await page.keyboard.press("ArrowRight");
  assert.deepEqual(await commands(page), ["keyboardSeekForward"]);
});

test("external player handoff is available only on supported streams", async t => {
  const page = await player(t);
  const external = page.locator("#externalPlayerButton");
  assert.equal(await external.isVisible(), false);
  await page.evaluate(() => window.playerControls({ showExternalPlayer: true, externalPlayerLabel: "Open in VLC" }));
  assert.equal(await external.getAttribute("aria-label"), "Open in VLC");
  assert.equal(await external.getAttribute("title"), "Open in VLC");
  await external.click();
  assert.deepEqual(await commands(page), ["external"]);
  await page.evaluate(() => window.playerControls({ showExternalPlayer: false }));
  assert.equal(await external.isVisible(), false);
});

test("space activates a focused button and only toggles playback on the video", async t => {
  const page = await player(t);
  await page.focus("#volumeButton");
  await page.keyboard.press("Space");
  assert.deepEqual(await commands(page), ["volumeChangeTemporary"]);
  await page.focus("#playerRoot");
  await page.keyboard.press("Space");
  assert.deepEqual(await commands(page), ["setPlaybackStateQuiet"]);
});

test("the first touch reveals hidden controls without pausing playback", async t => {
  const page = await player(t, { hasTouch: true });
  await page.clock.runFor(3600);
  assert.equal(await hidden(page), true);
  await commands(page);
  await page.touchscreen.tap(540, 300);
  await page.clock.runFor(300);
  assert.equal(await hidden(page), false);
  assert.deepEqual(await commands(page), []);
  await page.touchscreen.tap(700, 300);
  await page.clock.runFor(300);
  assert.deepEqual(await commands(page), ["setPlaybackStateQuiet"]);
});

test("Tab reveals video controls and holds them while keyboard focus is inside", async t => {
  const page = await player(t);
  await page.clock.runFor(3600);
  await page.keyboard.press("Tab");
  assert.equal(await hidden(page), false);
  await page.focus("#volumeSlider");
  await page.clock.runFor(3600);
  assert.equal(await hidden(page), false);
  await page.focus("#playerRoot");
  await page.clock.runFor(3600);
  assert.equal(await hidden(page), true);
});

test("Space restores the original speed on release or focus loss", async t => {
  const page = await player(t);
  for (const blur of [false, true]) {
    await page.keyboard.down("Space");
    await page.clock.runFor(300);
    if (blur) await page.evaluate(() => window.dispatchEvent(new Event("blur")));
    await page.keyboard.up("Space");
    assert.deepEqual(await page.evaluate(() => window.events.splice(0)
      .filter(event => event.type === "setPlaybackSpeed" || event.type === "setPlaybackStateQuiet")
      .map(event => [event.type, event.value])), [["setPlaybackSpeed", 2], ["setPlaybackSpeed", 1]]);
  }
});

test("the wheel leaves scrolling inside player menus alone", async t => {
  const page = await player(t);
  await page.keyboard.press("a");
  await commands(page);
  await page.dispatchEvent("#audioTrackList", "wheel", { deltaY: 100 });
  assert.deepEqual(await commands(page), []);
});

const subtitlePanelState = {
  subtitlesLabel: "Subs",
  onLabel: "On",
  offLabel: "Off",
  hasSelectedAddonSubtitle: true,
  hasSelectedSubtitle: true,
  autoTranslateSubtitlesEnabled: true,
  subtitleTranslateLabel: "Translate subtitles",
  subtitleTranslationLanguageCode: "tr",
  subtitleTranslationLanguageLabel: "Turkish",
  subtitleTranslationLanguageTitle: "Translation language",
  subtitleTranslationLanguageOptions: [
    { code: "tr", label: "Turkish", isSelected: true },
    { code: "de", label: "German", isSelected: false },
  ],
  subtitleLanguageItems: [
    { key: "__off__", label: "None", count: 0, isSelected: false },
    { key: "__translated__", label: "Translated (Turkish)", count: 1, isSelected: true },
  ],
  subtitleOptionItems: [
    {
      id: "addon:Addon:item-1:https://example.com/en.srt",
      kind: "addon",
      languageKey: "__translated__",
      sourceLabel: "Addon",
      title: "English",
      isSelected: true,
      index: 2,
      fromTranslatedCategory: true,
    },
  ],
  selectedSubtitleLanguageKey: "__translated__",
  selectedSubtitleOptionId: "addon:Addon:item-1:https://example.com/en.srt",
  subtitleTranslationActive: true,
  subtitleTranslationProgressPercent: 64,
  subtitleTranslationCompleted: false,
  subtitleTranslatingLabel: "Translating...",
  subtitleTranslatedCategoryLabel: "Translated (Turkish)",
};

test("CC button shows subtitle translation progress and completion", async t => {
  const page = await player(t);
  const button = page.locator("#subtitlesButton");
  const progress = page.locator("#subtitlesProgress");
  assert.equal(await progress.isVisible(), false);

  await page.evaluate(() => window.playerControls({
    subtitlesLabel: "Subs",
    subtitleTranslatingLabel: "Translating...",
    subtitleTranslatedCategoryLabel: "Translated",
    subtitleTranslationActive: true,
    subtitleTranslationProgressPercent: 42.6,
    subtitleTranslationCompleted: false,
  }));

  assert.equal(await progress.isVisible(), true);
  assert.equal(await progress.textContent(), "43%");
  assert.equal(await button.evaluate(el => el.classList.contains("translating")), true);
  assert.equal(await button.getAttribute("aria-busy"), "true");
  assert.match(await button.getAttribute("aria-label"), /Translating\.\.\. 43%/);
  assert.match(await button.getAttribute("title"), /Translating\.\.\. 43%/);

  await page.evaluate(() => window.playerControls({
    subtitleTranslationActive: false,
    subtitleTranslationProgressPercent: 100,
    subtitleTranslationCompleted: true,
  }));

  assert.equal(await progress.isVisible(), true);
  assert.equal(await progress.textContent(), "✓");
  assert.equal(await button.evaluate(el => el.classList.contains("translating")), false);
  assert.equal(await button.evaluate(el => el.classList.contains("translated")), true);
  assert.equal(await button.getAttribute("aria-busy"), "false");
  assert.match(await button.getAttribute("aria-label"), /Translated/);

  await page.evaluate(() => window.playerControls({
    subtitleTranslationCompleted: false,
    subtitleTranslationProgressPercent: 0,
  }));

  assert.equal(await progress.isVisible(), false);
  assert.equal(await button.evaluate(el => el.classList.contains("translated")), false);
  assert.equal(await button.getAttribute("aria-label"), "Subs");
});

test("subtitles panel shows translation controls, progress and language picker", async t => {
  const page = await player(t);
  await page.evaluate(state => window.playerControls(state), subtitlePanelState);
  await page.click("#subtitlesButton");
  await commands(page);

  assert.equal(await page.locator("#subtitleModal").getAttribute("data-modal-state"), "open");
  assert.equal(await page.locator("#subtitleTranslateLabel").textContent(), "Translate subtitles");
  assert.equal(await page.locator("#subtitleTranslateToggle").textContent(), "On");
  assert.equal(await page.locator("#subtitleTranslateToggle").getAttribute("aria-pressed"), "true");
  assert.equal(await page.locator("#subtitleTranslationLanguageLabel").textContent(), "Translation language");
  assert.equal(await page.locator("#subtitleTranslationLanguageValue").textContent(), "Turkish");

  const status = page.locator("#subtitleTranslationStatus");
  assert.equal(await status.evaluate(el => el.hidden), false);
  assert.equal(await page.locator("#subtitleTranslationStatusText").textContent(), "Translating...");
  assert.equal(await page.locator("#subtitleTranslationStatusPercent").textContent(), "64%");
  assert.equal(
    await page.locator("#subtitleTranslationProgressBar").evaluate(el => el.style.width),
    "64%",
  );

  await page.click("#subtitleTranslateToggle");
  assert.deepEqual(await controlEvents(page), [
    { type: "subtitleTranslateToggle", value: 0 },
  ]);

  await page.click("#subtitleTranslationLanguageButton");
  const picker = page.locator("#subtitleTranslationLanguageModal");
  assert.equal(await picker.getAttribute("data-modal-state"), "open");
  assert.equal(await picker.evaluate(el => el.hidden), false);
  const languageRows = page.locator("#subtitleTranslationLanguageList .translation-language-option");
  assert.equal(await languageRows.count(), 2);
  assert.equal(await languageRows.nth(0).getAttribute("data-language-code"), "tr");
  assert.equal(await languageRows.nth(0).evaluate(el => el.classList.contains("selected")), true);
  assert.equal(await languageRows.nth(1).getAttribute("data-language-code"), "de");
  assert.equal(await languageRows.nth(1).textContent(), "German");

  await languageRows.nth(1).click();
  assert.deepEqual(await controlEvents(page), [
    { type: "subtitleTranslationLanguage", value: 1 },
  ]);
  assert.equal(await picker.getAttribute("data-modal-state"), "closed");
  assert.equal(await page.locator("#subtitleModal").getAttribute("data-modal-state"), "open");

  await page.click("#subtitleTranslationLanguageButton");
  assert.equal(await picker.getAttribute("data-modal-state"), "open");
  await page.keyboard.press("Escape");
  assert.equal(await picker.getAttribute("data-modal-state"), "closed");
  assert.equal(await page.locator("#subtitleModal").getAttribute("data-modal-state"), "open");
});

test("translated category lists addon subtitles and selects them as translated", async t => {
  const page = await player(t);
  await page.evaluate(state => window.playerControls(state), subtitlePanelState);
  await page.click("#subtitlesButton");
  await commands(page);

  const languageRows = page.locator("#subtitleTrackList .subtitle-language-row");
  assert.equal(await languageRows.count(), 2);
  const translatedRow = languageRows.nth(1);
  assert.equal(await translatedRow.locator(".track-label").textContent(), "Translated (Turkish)");
  assert.equal(await translatedRow.evaluate(el => el.classList.contains("selected")), true);

  const options = page.locator("#addonSubtitleList .subtitle-option-row");
  assert.equal(await options.count(), 1);
  assert.equal(await options.nth(0).evaluate(el => el.classList.contains("translated-option")), true);
  assert.equal(await options.nth(0).evaluate(el => el.classList.contains("selected")), true);
  assert.equal(await options.nth(0).locator(".subtitle-option-title").textContent(), "English");

  await options.nth(0).click();
  assert.deepEqual(await controlEvents(page), [
    { type: "selectTranslatedAddonSubtitle", value: 2 },
  ]);
});
