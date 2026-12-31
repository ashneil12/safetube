// Priority fast-lane and feed scheduling tests: active watch videos never queue behind
// feed/look-ahead batches, on-screen cards flush before offscreen prefetch, and cached
// watch videos reveal synchronously on SPA navigation.
module.exports = async function priorityTests({ browser, base, filter, check }) {
  const page = await browser.newPage({ viewport: { width: 412, height: 915 } });
  await page.addInitScript(() => {
    window.__priorityBatches = [];
    window.__feedBatches = [];
    window.SafeTubeAndroid = {
      config: () => JSON.stringify({ hideShorts: true }),
      submit: (json) => window.__feedBatches.push({ t: performance.now(), items: JSON.parse(json) }),
      submitPriority: (json) => window.__priorityBatches.push({ t: performance.now(), items: JSON.parse(json) }),
    };
  });
  await page.addInitScript(filter);
  await page.goto(base + '/demand');
  await page.waitForTimeout(220);

  const feedBatches = await page.evaluate(() => window.__feedBatches);
  check('on-screen cards flush in an earlier batch than look-ahead prefetch cards',
    feedBatches.length >= 2 &&
    feedBatches[0].items.some((v) => v.id === 'WHEELSBUS01') &&
    !feedBatches[0].items.some((v) => v.id === 'RESIZE00001') &&
    feedBatches.slice(1).some((b) => b.items.some((v) => v.id === 'RESIZE00001')));

  // Navigating to a watch video that is ALREADY in-flight in a feed batch must still submit
  // immediately on the priority lane so watch start never stalls behind feed prefetch.
  await page.evaluate(() => {
    window.__priorityBatches = [];
    history.pushState({}, '', '/watch?v=RESIZE00001');
  });
  await page.waitForTimeout(40);
  const pBatches = await page.evaluate(() => window.__priorityBatches);
  check('active watch video uses submitPriority alone without waiting on feed in-flight',
    pBatches.length === 1 && pBatches[0].items.length === 1 && pBatches[0].items[0].id === 'RESIZE00001');

  // Approving it reveals the player; navigating to another already-allowed video reveals
  // synchronously (0ms) on pushState without waiting for rAF.
  await page.evaluate(() => window.__safetube.apply({ RESIZE00001: 'allow', WHEELSBUS01: 'allow' }));
  const syncState = await page.evaluate(() => {
    history.pushState({}, '', '/watch?v=WHEELSBUS01');
    return {
      attr: document.documentElement.getAttribute('data-st-watch'),
      overlay: !!document.getElementById('st-overlay'),
    };
  });
  check('already-allowed watch video reveals synchronously on SPA pushState',
    syncState.attr === 'allow' && !syncState.overlay);

  // Navigating to an unapproved video pauses and marks pending synchronously on pushState.
  const pendingState = await page.evaluate(() => {
    window.__priorityBatches = [];
    history.pushState({}, '', '/watch?v=UNCHECKED99');
    return document.documentElement.getAttribute('data-st-watch');
  });
  await page.waitForTimeout(40);
  const unch = await page.evaluate(() => window.__priorityBatches);
  check('unchecked SPA watch video hides synchronously and fires on submitPriority',
    pendingState === 'pending' && unch.length === 1 && unch[0].items[0].id === 'UNCHECKED99');

  await page.close();

  // Offscreen look-ahead cards route to submitPrefetch when available so they never starve
  // on-screen visible cards on the primary submit lane.
  const pfPage = await browser.newPage({ viewport: { width: 412, height: 915 } });
  await pfPage.addInitScript(() => {
    window.__visibleBatches = [];
    window.__prefetchBatches = [];
    window.SafeTubeAndroid = {
      config: () => JSON.stringify({ hideShorts: true }),
      submit: (json) => window.__visibleBatches.push(JSON.parse(json)),
      submitPrefetch: (json) => window.__prefetchBatches.push(JSON.parse(json)),
      submitPriority: () => {},
    };
  });
  await pfPage.addInitScript(filter);
  await pfPage.goto(base + '/demand');
  await pfPage.waitForTimeout(220);
  const split = await pfPage.evaluate(() => ({
    visible: window.__visibleBatches.flat().map((v) => v.id),
    prefetch: window.__prefetchBatches.flat().map((v) => v.id),
  }));
  check('offscreen look-ahead cards isolate onto submitPrefetch without crowding visible submit',
    split.visible.includes('WHEELSBUS01') &&
    !split.visible.includes('RESIZE00001') &&
    split.prefetch.includes('RESIZE00001'));

  const idChecks = await pfPage.evaluate(() => {
    const f = window.__safetube.idFromUrl;
    return [
      f('/watch?v=WHEELSBUS01') === 'WHEELSBUS01',
      f('/watch?list=PL123&v=WHEELSBUS01&t=5') === 'WHEELSBUS01',
      f('/watch?v=FIRSTVIDEO1&v=SECONDVID02') === 'FIRSTVIDEO1',
      f('/watch?v=bad&v=ALLOWED0002') === null,
      f('https://evil.com?x=youtube.com/watch?v=ALLOWED0002') === null,
      f('https://m.youtube.com/watch?v=WHEELSBUS01#frag') === 'WHEELSBUS01',
      f('/shorts/SHORTVID001') === 'SHORTVID001',
      f('/embed/EMBEDVID001?autoplay=1') === 'EMBEDVID001',
      f('https://youtu.be/YOUTUBEV001') === 'YOUTUBEV001',
      f('/watch?v=TOO_LONG_12345') === null,
      f('/channel/UC1234567890') === null,
    ].every(Boolean);
  });
  check('fast-path idFromUrl preserves exact YouTube URL parsing across formats', idChecks);

  await pfPage.close();
};
