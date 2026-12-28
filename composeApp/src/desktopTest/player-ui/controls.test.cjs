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

const audioPanelState = {
  title: "FilmC",
  audioLabel: "Ses",
  audioTracksPanelTitle: "Ses Parçaları",
  audioSourceTitle: "Ses kaynağı",
  audioSourceDefaultLabel: "Videonun kendi sesi",
  sourceItems: [
    {
      index: 0,
      label: "FilmC 1080p",
      subtitle: "",
      addonName: "Torrentio",
      isAudioSource: true,
      canBeAudioSource: true,
      audioLabel: "Türkçe Dublaj · FilmC",
      audioLanguage: "Türkçe",
      formattedSize: "4.2 GB",
    },
  ],
  audioLanguageLocale: "tr-TR",
  audioExternalLanguage: "tur",
  audioExternalLabel: "Türkçe Dublaj",
  audioSourceUntitledLabel: "Ses dosyası",
  audioSourceUnknownLanguageLabel: "Bilinmeyen dil",
  audioTracks: [
    {
      index: 0,
      id: "1",
      label: "eng (5.1, E-AC-3-JOC)",
      language: "eng",
      codec: "eac3",
      codecName: "E-AC-3 JOC",
      channelLayout: "5.1",
      channelCount: 6,
      sampleRate: 48000,
      selected: false,
      external: false,
    },
    {
      index: 1,
      id: "2",
      label: "Türkçe Dublaj · FilmC (Stereo, AAC)",
      language: "tur",
      codec: "aac",
      codecName: "AAC",
      channelLayout: "Stereo",
      channelCount: 2,
      sampleRate: 32000,
      selected: true,
      external: true,
    },
  ],
  showDubControls: true,
  audioDubSearchLabel: "Türkçe dublaj ara",
  audioDubSearchEnabled: false,
  audioDubAutoSyncLabel: "Dublajı otomatik senkronla",
  audioDubAutoSyncEnabled: false,
  showAudioDelay: true,
  audioDelayLabel: "Ses Gecikmesi",
  audioDelayRangeHint: "-60.0s - +60.0s",
  audioDelayMs: 0,
  showAudioAmplification: true,
  audioAmplificationLabel: "Yükseltme (PCM)",
  audioAmplificationRangeHint: "0 dB - 10 dB",
  audioAmplificationDb: 0,
  audioKeepBetweenSessions: false,
  audioKeepBetweenSessionsLabel: "Oturumlar arası koru (Kapalı)",
  showCenterMix: true,
  centerMixAvailable: true,
  audioCenterMixLabel: "Downmix",
  audioCenterMixHint: "-10 dB - +30 dB",
  centerMixLevelDb: 0,
  showNightMode: true,
  audioNightModeLabel: "Gece modu (Kapalı)",
  onLabel: "Açık",
  offLabel: "Kapalı",
  resetLabel: "Sıfırla",
};

test("audio panel shows localized embedded track details and names the external dub without the addon", async t => {
  const page = await player(t);
  await page.evaluate(state => window.playerControls(state), audioPanelState);
  await page.click('.action[data-command="audio"]');
  assert.equal(await page.locator("#audioModal").evaluate(el => el.hidden), false);
  await controlEvents(page);

  assert.equal(await page.locator("#audioModal .audio-group-title").count(), 2);

  const sources = page.locator("#audioSourceList .audio-track-row");
  assert.equal(await sources.count(), 2);
  const defaultSource = sources.nth(0);
  assert.equal(await defaultSource.locator(".audio-track-name").textContent(), "Videonun kendi sesi");
  assert.equal(await defaultSource.evaluate(el => el.classList.contains("selected")), false);
  const dubSource = sources.nth(1);
  assert.equal(await dubSource.locator(".audio-track-name").textContent(), "Türkçe Dublaj · FilmC · Torrentio");
  assert.equal(await dubSource.locator(".audio-track-language").textContent(), "Türkçe");
  assert.equal(await dubSource.locator(".audio-track-details").textContent(), "FilmC 1080p | 4.2 GB");
  assert.equal(await dubSource.evaluate(el => el.classList.contains("selected")), true);
  assert.equal(await dubSource.evaluate(el => el.classList.contains("disabled")), false);

  const rows = page.locator("#audioTrackList .audio-track-row");
  assert.equal(await rows.count(), 2);

  const embedded = rows.nth(0);
  assert.equal(await embedded.locator(".audio-track-name").textContent(), "İngilizce (E-AC-3-JOC 5.1)");
  assert.equal(await embedded.locator(".audio-track-language").textContent(), "İngilizce");
  assert.equal(await embedded.locator(".audio-track-details").textContent(), "E-AC-3-JOC | 6 ch | 48 kHz");
  assert.equal(await embedded.evaluate(el => el.classList.contains("external")), false);

  const external = rows.nth(1);
  assert.equal(await external.locator(".audio-track-name").textContent(), "Türkçe Dublaj · FilmC (AAC Stereo)");
  assert.equal(await external.locator(".audio-track-language").textContent(), "Türkçe");
  assert.equal(await external.locator(".audio-track-details").textContent(), "AAC | 2 ch | 32 kHz");
  assert.equal(await external.evaluate(el => el.classList.contains("external")), true);
  assert.equal(await external.evaluate(el => el.classList.contains("selected")), true);
  assert.equal((await external.textContent()).includes("Torrentio"), false);

  await defaultSource.click();
  assert.deepEqual(await controlEvents(page), [
    { type: "selectAudioSource", value: -1 },
  ]);
  await page.evaluate(state => window.playerControls(state), audioPanelState);
  await page.click('.action[data-command="audio"]');
  await controlEvents(page);

  await embedded.click();
  assert.deepEqual(await controlEvents(page), [
    { type: "selectAudioTrack", value: 1 },
  ]);
});

test("external audio track heading follows the track's own language", async t => {
  const page = await player(t);
  const mixedState = {
    ...audioPanelState,
    audioExternalLanguage: "eng",
    audioExternalLabel: "İngilizce Dublaj",
  };
  await page.evaluate(state => window.playerControls(state), mixedState);
  await page.click('.action[data-command="audio"]');
  await controlEvents(page);

  const rows = page.locator("#audioTrackList .audio-track-row");
  assert.equal(await rows.nth(1).locator(".audio-track-name").textContent(), "Türkçe Dublaj · FilmC (AAC Stereo)");
  assert.equal(await rows.nth(1).locator(".audio-track-language").textContent(), "Türkçe");
});

test("audio source list groups the sources by audio language", async t => {
  const page = await player(t);
  const groupedState = {
    ...audioPanelState,
    sourceItems: [
      {
        index: 0,
        label: "FilmC 1080p",
        subtitle: "",
        addonName: "Torrentio",
        isAudioSource: false,
        canBeAudioSource: true,
        audioLabel: "İngilizce Dublaj · FilmC",
        audioLanguage: "İngilizce",
      },
      {
        index: 1,
        label: "FilmC 1080p",
        subtitle: "",
        addonName: "Torrentio",
        isAudioSource: true,
        canBeAudioSource: true,
        audioLabel: "Türkçe Dublaj · FilmC",
        audioLanguage: "Türkçe",
      },
      {
        index: 2,
        label: "FilmD 720p",
        subtitle: "",
        addonName: "4Movie",
        isAudioSource: false,
        canBeAudioSource: true,
        audioLabel: "FilmD 720p",
        audioLanguage: "",
      },
      {
        index: 3,
        label: "FilmE 1080p",
        subtitle: "",
        addonName: "4Movie",
        isAudioSource: false,
        canBeAudioSource: true,
        audioLabel: "İngilizce Dublaj · FilmE",
        audioLanguage: "İngilizce",
      },
    ],
  };
  await page.evaluate(state => window.playerControls(state), groupedState);
  await page.click('.action[data-command="audio"]');
  await controlEvents(page);

  const headings = await page.locator("#audioSourceList .audio-source-language-title").allTextContents();
  assert.deepEqual(headings, ["İngilizce", "Türkçe", "Bilinmeyen dil"]);

  const rows = page.locator("#audioSourceList .audio-track-row");
  assert.equal(await rows.count(), 5);
  assert.equal(await rows.nth(0).locator(".audio-track-name").textContent(), "Videonun kendi sesi");
  assert.equal(await rows.nth(1).locator(".audio-track-name").textContent(), "İngilizce Dublaj · FilmC · Torrentio");
  assert.equal(await rows.nth(2).locator(".audio-track-name").textContent(), "İngilizce Dublaj · FilmE · 4Movie");
  assert.equal(await rows.nth(3).locator(".audio-track-name").textContent(), "Türkçe Dublaj · FilmC · Torrentio");
  assert.equal(await rows.nth(3).evaluate(el => el.classList.contains("selected")), true);
  assert.equal(await rows.nth(4).locator(".audio-track-name").textContent(), "FilmD 720p · 4Movie");

  await rows.nth(2).click();
  assert.deepEqual(await controlEvents(page), [
    { type: "selectAudioSource", value: 3 },
  ]);
});

test("audio panel keeps the requested dub switches and audio adjustments", async t => {
  const page = await player(t);
  await page.evaluate(state => window.playerControls(state), audioPanelState);
  await page.click('.action[data-command="audio"]');
  await controlEvents(page);

  assert.equal(await page.locator("#audioDubControls").evaluate(el => el.hidden), false);
  assert.equal(await page.locator("#audioDubSearchLabel").textContent(), "Türkçe dublaj ara");
  assert.equal(await page.locator("#audioDubAutoSyncLabel").textContent(), "Dublajı otomatik senkronla");
  assert.equal(await page.locator("#audioDelayLabel").textContent(), "Ses Gecikmesi");
  assert.equal(await page.locator("#audioAmplificationLabel").textContent(), "Yükseltme (PCM)");
  assert.equal(await page.locator("#audioCenterMixLabel").textContent(), "Downmix");
  assert.equal(await page.locator("#audioNightModeButton").textContent(), "Gece modu (Kapalı)");
  assert.equal(await page.locator("#audioKeepButton").textContent(), "Oturumlar arası koru (Kapalı)");

  const searchToggle = page.locator("#audioDubSearchToggle");
  const autoSyncToggle = page.locator("#audioDubAutoSyncToggle");
  assert.equal(await searchToggle.getAttribute("role"), "switch");
  assert.equal(await searchToggle.getAttribute("aria-checked"), "false");
  assert.equal(await searchToggle.evaluate(el => el.classList.contains("is-on")), false);
  assert.equal(await searchToggle.locator(".audio-switch").count(), 1);
  assert.equal(await searchToggle.locator("#audioDubSearchLabel").count(), 1);
  assert.equal(await page.locator("#audioDubSearchState").textContent(), "Kapalı");
  assert.equal(await autoSyncToggle.getAttribute("role"), "switch");
  assert.equal(await autoSyncToggle.getAttribute("aria-checked"), "false");
  assert.equal(await autoSyncToggle.evaluate(el => el.classList.contains("is-on")), false);
  assert.equal(await autoSyncToggle.locator(".audio-switch").count(), 1);
  assert.equal(await page.locator("#audioDubAutoSyncState").textContent(), "Kapalı");
  assert.equal(await page.locator("#audioDelayValue").textContent(), "0.000s");

  await page.evaluate(() => window.playerControls({
    audioDubSearchEnabled: true,
    audioDubAutoSyncEnabled: true,
    audioAmplificationDb: 1,
  }));
  assert.equal(await searchToggle.getAttribute("aria-checked"), "true");
  assert.equal(await searchToggle.evaluate(el => el.classList.contains("is-on")), true);
  assert.equal(await searchToggle.locator(".audio-switch").count(), 1);
  assert.equal(await page.locator("#audioDubSearchState").textContent(), "Açık");
  assert.equal(await autoSyncToggle.getAttribute("aria-checked"), "true");
  assert.equal(await autoSyncToggle.evaluate(el => el.classList.contains("is-on")), true);
  assert.equal(await page.locator("#audioDubAutoSyncState").textContent(), "Açık");

  await searchToggle.click();
  await autoSyncToggle.click();
  await page.click("#audioDelayPlus");
  await page.click("#audioDelayMinus");
  await page.click("#audioAmplificationPlus");
  await page.click("#audioAmplificationMinus");
  await page.click("#audioCenterMixPlus");
  await page.click("#audioCenterMixMinus");
  await page.click("#audioNightModeButton");
  await page.click("#audioKeepButton");

  assert.deepEqual(await controlEvents(page), [
    { type: "audioDubSearchToggle", value: 0 },
    { type: "audioDubAutoSyncToggle", value: 0 },
    { type: "audioDelayDelta", value: 25 },
    { type: "audioDelayDelta", value: -25 },
    { type: "audioAmplificationDelta", value: 1 },
    { type: "audioAmplificationDelta", value: -1 },
    { type: "audioCenterMixDelta", value: 1 },
    { type: "audioCenterMixDelta", value: -1 },
    { type: "audioNightModeCycle", value: 0 },
    { type: "audioKeepBetweenSessionsToggle", value: 0 },
  ]);
});

test("dub search status and reject action stay in sync with the audio panel", async t => {
  const page = await player(t);

  assert.equal(await page.locator("#dubSearchStatus").count(), 0);

  await page.evaluate(state => window.playerControls(state), {
    ...audioPanelState,
    audioDubSearching: true,
    audioDubSearchingLabel: "Dublaj aranıyor…",
    canRejectDub: true,
    audioDubRejectLabel: "Bu Türkçe değil",
  });
  await page.click('.action[data-command="audio"]');
  await controlEvents(page);

  const modal = page.locator("#audioModal");
  assert.equal(await modal.evaluate(el => getComputedStyle(el).backgroundColor), "rgba(0, 0, 0, 0.46)");
  const panel = page.locator("#audioModal .track-panel");
  assert.equal(await panel.evaluate(el => getComputedStyle(el).backgroundColor), "rgba(0, 0, 0, 0)");
  assert.equal(await panel.evaluate(el => getComputedStyle(el).borderTopWidth), "0px");
  assert.equal(await panel.evaluate(el => getComputedStyle(el).boxShadow), "none");

  const status = page.locator("#audioDubStatus");
  const reject = page.locator("#audioDubRejectButton");
  assert.equal(await status.isVisible(), true);
  assert.equal(await page.locator("#audioDubStatusText").textContent(), "Dublaj aranıyor…");
  assert.equal(await reject.isVisible(), true);
  assert.equal(await reject.textContent(), "Bu Türkçe değil");
  await reject.click();
  assert.deepEqual(await controlEvents(page), [
    { type: "audioDubReject", value: 0 },
  ]);

  await page.evaluate(() => window.playerControls({
    audioDubSearching: false,
    audioDubSearchingLabel: "",
    canRejectDub: false,
    audioDubRejectLabel: "",
  }));
  assert.equal(await status.isVisible(), false);
  assert.equal(await reject.isVisible(), false);
  assert.equal(await page.locator("#audioDubStatusText").textContent(), "");
  assert.equal(await reject.textContent(), "");
});

test("audio adjustment buttons disable at their limits and while center mix is unavailable", async t => {
  const page = await player(t);
  await page.evaluate(state => window.playerControls({
    ...state,
    audioAmplificationDb: 10,
    centerMixLevelDb: 30,
    centerMixAvailable: true,
    audioDelayMs: 25,
  }), audioPanelState);
  await page.click('.action[data-command="audio"]');
  await controlEvents(page);

  const ampMinus = page.locator("#audioAmplificationMinus");
  const ampPlus = page.locator("#audioAmplificationPlus");
  assert.equal(await ampPlus.isDisabled(), true);
  assert.equal(await ampMinus.isDisabled(), false);
  assert.equal(await page.locator("#audioCenterMixPlus").isDisabled(), true);
  assert.equal(await page.locator("#audioCenterMixMinus").isDisabled(), false);
  assert.equal(await page.locator("#audioDelayValue").textContent(), "+0.025s");
  assert.equal(await page.locator("#audioDelayReset").isVisible(), true);
  assert.equal(await page.locator("#audioAmplificationReset").isVisible(), true);

  await ampMinus.click();
  await page.locator("#audioCenterMixMinus").click();
  await page.click("#audioDelayReset");
  assert.deepEqual(await controlEvents(page), [
    { type: "audioAmplificationDelta", value: -1 },
    { type: "audioCenterMixDelta", value: -1 },
    { type: "audioDelayReset", value: 0 },
  ]);

  await page.evaluate(() => window.playerControls({
    audioAmplificationDb: 0,
    centerMixLevelDb: 5,
    centerMixAvailable: false,
    audioDelayMs: 0,
  }));
  assert.equal(await page.locator("#audioAmplificationMinus").isDisabled(), true);
  assert.equal(await page.locator("#audioAmplificationPlus").isDisabled(), false);
  assert.equal(await page.locator("#audioAmplificationReset").isVisible(), false);
  assert.equal(await page.locator("#audioDelayReset").isVisible(), false);
  assert.equal(await page.locator("#audioCenterMixSection").evaluate(el => el.classList.contains("disabled")), true);
  assert.equal(await page.locator("#audioCenterMixMinus").isDisabled(), true);
  assert.equal(await page.locator("#audioCenterMixPlus").isDisabled(), true);
  assert.equal(await page.locator("#audioCenterMixReset").isDisabled(), true);
  assert.equal(await page.locator("#audioCenterMixReset").isVisible(), false);

  await page.locator("#audioCenterMixMinus").evaluate(el => el.click());
  await page.locator("#audioCenterMixPlus").evaluate(el => el.click());
  await ampMinus.evaluate(el => el.click());
  assert.deepEqual(await controlEvents(page), []);
});
